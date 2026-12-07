# SPDX-License-Identifier: MIT
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest import mock

spec = importlib.util.spec_from_file_location(
    "publish_release", Path(__file__).parents[1] / "publish-release.py"
)
publish = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publish)


class PublishReleaseTest(unittest.TestCase):
    def test_normalize_tag_accepts_version_or_v_prefix(self):
        self.assertEqual(publish.normalize_tag("1.8.43"), ("v1.8.43", "1.8.43"))
        self.assertEqual(publish.normalize_tag("v1.8.43"), ("v1.8.43", "1.8.43"))
        for bad in ("", "1.8", "v1.8.43-rc1", "release-1.0.0"):
            with self.assertRaises(ValueError):
                publish.normalize_tag(bad)

    def test_parse_github_repo_supports_ssh_and_https(self):
        self.assertEqual(publish.parse_github_repo("git@github.com:farlume/termish.git"), "farlume/termish")
        self.assertEqual(publish.parse_github_repo("https://github.com/farlume/termish.git"), "farlume/termish")
        self.assertEqual(publish.parse_github_repo("ssh://git@github.com/farlume/termish"), "farlume/termish")
        with self.assertRaises(ValueError):
            publish.parse_github_repo("git@gitlab.com:farlume/termish.git")

    def test_verify_versions_match_checks_android_and_ios(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "composeApp").mkdir(parents=True)
            (root / "iosApp/iosApp.xcodeproj").mkdir(parents=True)
            (root / "composeApp/build.gradle.kts").write_text('    versionName = "1.8.43"\n')
            (root / "iosApp/iosApp.xcodeproj/project.pbxproj").write_text(
                "    MARKETING_VERSION = 1.8.43;\n    MARKETING_VERSION = 1.8.43;\n"
            )
            publish.verify_versions_match(root, "1.8.43")
            with self.assertRaisesRegex(ValueError, "Version mismatch"):
                publish.verify_versions_match(root, "1.8.44")

    def test_stage_draft_release_refuses_published_release(self):
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / "Termish-1.8.43-remote-services.tar.gz"
            archive.write_bytes(b"tarball")
            with mock.patch.object(
                publish,
                "github_api",
                return_value=(200, [{"id": 99, "tag_name": "v1.8.43", "draft": False}]),
            ):
                with self.assertRaisesRegex(RuntimeError, "already published"):
                    publish.stage_draft_release_asset("farlume/termish", "v1.8.43", "a" * 40, archive, "tok")

    def test_stage_draft_release_creates_draft_and_uploads_asset(self):
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / "Termish-1.8.43-remote-services.tar.gz"
            archive.write_bytes(b"tarball-bytes")
            calls = []

            def fake_api(method, url, token, data=None, content_type="application/json", retries=3):
                calls.append((method, url))
                if method == "GET":
                    return 200, []
                if method == "POST" and url.endswith("/releases"):
                    return 201, {"id": 1234, "tag_name": "v1.8.43", "draft": True, "assets": []}
                if method == "POST" and "/releases/1234/assets" in url:
                    return 201, {"id": 5678, "name": archive.name, "size": len(b"tarball-bytes"), "state": "uploaded"}
                raise AssertionError(f"Unexpected call: {method} {url}")

            with mock.patch.object(publish, "github_api", side_effect=fake_api):
                rel_id = publish.stage_draft_release_asset(
                    "farlume/termish", "v1.8.43", "a" * 40, archive, "tok"
                )
            self.assertEqual(rel_id, 1234)
            self.assertEqual(len(calls), 3)

    def test_stage_draft_release_replaces_existing_draft_asset(self):
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / "Termish-1.8.43-remote-services.tar.gz"
            archive.write_bytes(b"new-bytes")
            calls = []

            def fake_api(method, url, token, data=None, content_type="application/json", retries=3):
                calls.append((method, url))
                if method == "GET":
                    return 200, [
                        {
                            "id": 77,
                            "tag_name": "v1.8.43",
                            "draft": True,
                            "assets": [{"id": 88, "name": archive.name}],
                        }
                    ]
                if method == "DELETE":
                    return 204, None
                if method == "POST" and "/releases/77/assets" in url:
                    return 201, {"id": 89, "name": archive.name, "size": len(b"new-bytes"), "state": "uploaded"}
                raise AssertionError(f"Unexpected call: {method} {url}")

            with mock.patch.object(publish, "github_api", side_effect=fake_api):
                rel_id = publish.stage_draft_release_asset(
                    "farlume/termish", "v1.8.43", "a" * 40, archive, "tok"
                )
            self.assertEqual(rel_id, 77)
            self.assertEqual(calls[1][0], "DELETE")


if __name__ == "__main__":
    unittest.main()

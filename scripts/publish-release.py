#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Stage signed remote-service payloads into a GitHub Draft Release, then push the release tag.

Eliminates CI failures on ``Import signed release service payloads`` by enforcing:
1. Clean working tree and version consistency (tag == Android versionName == iOS MARKETING_VERSION).
2. Local signed build + strict macOS certificate verification (against .github/macos-signing-certificate.sha1).
3. Push commit -> create/update Draft Release -> upload & verify Termish-X.Y.Z-remote-services.tar.gz.
4. Push tag vX.Y.Z last, so CI finds the signed archive immediately with zero race window.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

SEMVER_RE = re.compile(r"^v?(\d+\.\d+\.\d+)$")
SHA1_RE = re.compile(r"^[A-Fa-f0-9]{40}$")
SHA256_RE = re.compile(r"^[a-f0-9]{40}$")


def normalize_tag(value):
    match = SEMVER_RE.fullmatch(value.strip())
    if not match:
        raise ValueError(f"Invalid version/tag '{value}'; expected X.Y.Z or vX.Y.Z")
    version = match.group(1)
    return f"v{version}", version


def parse_github_repo(remote_url):
    url = remote_url.strip()
    patterns = (
        r"^git@github\.com:([^/]+/[^/]+?)(?:\.git)?$",
        r"^ssh://git@github\.com/([^/]+/[^/]+?)(?:\.git)?$",
        r"^https?://github\.com/([^/]+/[^/]+?)(?:\.git)?$",
    )
    for pattern in patterns:
        match = re.fullmatch(pattern, url)
        if match:
            return match.group(1)
    raise ValueError(f"Cannot parse GitHub owner/repo from remote URL: {remote_url}")


def read_android_version(root):
    text = (root / "composeApp/build.gradle.kts").read_text(encoding="utf-8")
    match = re.search(r'^\s*versionName\s*=\s*"([^"]+)"', text, re.MULTILINE)
    if not match:
        raise ValueError("Could not find versionName in composeApp/build.gradle.kts")
    return match.group(1)


def read_ios_versions(root):
    text = (root / "iosApp/iosApp.xcodeproj/project.pbxproj").read_text(encoding="utf-8")
    versions = sorted(set(re.findall(r"^\s*MARKETING_VERSION\s*=\s*([^;]+);", text, re.MULTILINE)))
    if not versions:
        raise ValueError("Could not find MARKETING_VERSION in iosApp.xcodeproj/project.pbxproj")
    return versions


def verify_versions_match(root, version):
    android = read_android_version(root)
    ios = read_ios_versions(root)
    if android != version or ios != [version]:
        raise ValueError(
            f"Version mismatch for {version}: Android versionName={android}, iOS MARKETING_VERSION={ios}. "
            f"Run 'make bump V={version}' and commit first."
        )


def read_signing_certificate(root):
    cert = (root / ".github/macos-signing-certificate.sha1").read_text(encoding="utf-8").strip()
    if not SHA1_RE.fullmatch(cert):
        raise ValueError("Invalid SHA-1 fingerprint in .github/macos-signing-certificate.sha1")
    return cert.upper()


def run_cmd(cmd, cwd=None, env=None, capture=False):
    result = subprocess.run(
        cmd,
        cwd=str(cwd) if cwd else None,
        env=env,
        text=True,
        capture_output=capture,
        check=False,
    )
    if result.returncode != 0:
        detail = (result.stderr or result.stdout or "").strip() if capture else f"exit code {result.returncode}"
        raise RuntimeError(f"Command failed ({' '.join(cmd)}): {detail}")
    return result.stdout.strip() if capture else ""


def ensure_clean_worktree(root):
    status = run_cmd(["git", "status", "--porcelain"], cwd=root, capture=True)
    if status:
        raise RuntimeError(f"Working tree is not clean; commit or stash changes before publishing:\n{status}")


def resolve_tag_and_head(root, tag):
    head = run_cmd(["git", "rev-parse", "HEAD"], cwd=root, capture=True)
    try:
        tag_commit = run_cmd(["git", "rev-parse", f"{tag}^{{commit}}"], cwd=root, capture=True)
    except RuntimeError:
        raise RuntimeError(f"Local tag '{tag}' does not exist. Create it first with: git tag {tag}") from None
    if tag_commit != head:
        raise RuntimeError(
            f"Tag '{tag}' points to {tag_commit[:10]}, but HEAD is {head[:10]}. "
            f"Check out {tag} or update the tag before publishing."
        )
    branch = run_cmd(["git", "rev-parse", "--abbrev-ref", "HEAD"], cwd=root, capture=True)
    return head, branch


def verify_keychain_identity(cert_sha1):
    if sys.platform != "darwin":
        raise RuntimeError("Signed release payloads must be built on the macOS signing machine")
    output = run_cmd(["security", "find-identity", "-v", "-p", "codesigning"], capture=True)
    if cert_sha1.upper() not in output.upper():
        raise RuntimeError(
            f"Pinned signing certificate {cert_sha1} not found in macOS codesigning keychain"
        )


def build_and_pack_payloads(root, cert_sha1, commit, archive_path):
    env = os.environ.copy()
    env["TERMISH_SCREEN_MACOS_SIGN_IDENTITY"] = cert_sha1
    env["COPYFILE_DISABLE"] = "1"
    print(f"==> Building signed remote services (cert {cert_sha1[:8]}...)")
    run_cmd(["sh", "scripts/service-build.sh", "build-screen", "--all"], cwd=root, env=env)
    print("==> Verifying macOS Helper signatures")
    run_cmd([sys.executable, "scripts/remote-payloads.py", "verify-macos"], cwd=root, env=env)
    print("==> Validating packed screen service manifest")
    run_cmd(["sh", "scripts/service-build.sh", "pack-screen"], cwd=root, env=env)
    print(f"==> Packing {archive_path.name} for commit {commit[:10]}")
    run_cmd(
        [sys.executable, "scripts/remote-payloads.py", "pack", str(archive_path), commit],
        cwd=root,
        env=env,
    )
    digest = hashlib.sha256(archive_path.read_bytes()).hexdigest()
    size = archive_path.stat().st_size
    print(f"    archive size={size} bytes sha256={digest}")
    return size, digest


def get_github_token():
    for key in ("GITHUB_TOKEN", "GH_TOKEN"):
        value = os.environ.get(key, "").strip()
        if value:
            return value
    token = run_cmd(["gh", "auth", "token"], capture=True)
    if not token:
        raise RuntimeError("Could not obtain GitHub token from GITHUB_TOKEN, GH_TOKEN, or 'gh auth token'")
    return token


def github_api(method, url, token, data=None, content_type="application/json", retries=3):
    headers = {
        "Authorization": f"Bearer {token}",
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "termish-publish-release",
    }
    if data is not None:
        headers["Content-Type"] = content_type
    for attempt in range(1, retries + 1):
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=120) as resp:
                raw = resp.read()
                return resp.status, (json.loads(raw.decode("utf-8")) if raw else None)
        except urllib.error.HTTPError as err:
            body = err.read().decode("utf-8", errors="replace")
            if err.code >= 500 and attempt < retries:
                time.sleep(2 * attempt)
                continue
            raise RuntimeError(f"GitHub API HTTP {err.code} on {method} {url}: {body}") from None
        except urllib.error.URLError as err:
            if attempt < retries:
                time.sleep(2 * attempt)
                continue
            raise RuntimeError(f"GitHub API network error on {method} {url}: {err.reason}") from None


def stage_draft_release_asset(repo, tag, commit, archive_path, token):
    api_base = f"https://api.github.com/repos/{repo}"
    _, releases = github_api("GET", f"{api_base}/releases?per_page=50", token)
    matching = [rel for rel in releases if rel.get("tag_name") == tag]

    if matching:
        release = matching[0]
        if not release.get("draft"):
            raise RuntimeError(
                f"Release '{tag}' is already published (id={release['id']}); refusing to overwrite."
            )
        print(f"==> Reusing existing draft release id={release['id']} for {tag}")
    else:
        payload = json.dumps(
            {
                "tag_name": tag,
                "target_commitish": commit,
                "name": tag,
                "draft": True,
                "prerelease": False,
                "generate_release_notes": True,
            }
        ).encode("utf-8")
        _, release = github_api("POST", f"{api_base}/releases", token, data=payload)
        print(f"==> Created draft release id={release['id']} for {tag}")

    release_id = release["id"]
    asset_name = archive_path.name
    for asset in release.get("assets", []):
        if asset.get("name") == asset_name:
            github_api("DELETE", f"{api_base}/releases/assets/{asset['id']}", token)
            print(f"    removed previous draft asset id={asset['id']}")

    blob = archive_path.read_bytes()
    upload_url = (
        f"https://uploads.github.com/repos/{repo}/releases/{release_id}/assets"
        f"?name={urllib.parse.quote(asset_name)}"
    )
    _, uploaded = github_api(
        "POST", upload_url, token, data=blob, content_type="application/gzip"
    )
    if uploaded.get("state") != "uploaded" or uploaded.get("size") != len(blob):
        raise RuntimeError(
            f"Asset upload verification failed: state={uploaded.get('state')} "
            f"size={uploaded.get('size')} expected={len(blob)}"
        )
    print(f"==> Uploaded {asset_name} ({len(blob)} bytes) to draft release id={release_id}")
    return release_id


def push_commit_and_tag(root, remote, branch, tag, push_tag=True):
    if branch and branch != "HEAD":
        print(f"==> Pushing branch {branch} to {remote}")
        run_cmd(["git", "push", remote, branch], cwd=root)
    if push_tag:
        print(f"==> Pushing tag {tag} to {remote} (triggers GitHub Actions release pipeline)")
        run_cmd(["git", "push", remote, f"refs/tags/{tag}"], cwd=root)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version", help="Release version or tag (e.g. 1.8.43 or v1.8.43)")
    parser.add_argument("--remote", default="origin", help="Git remote name (default: origin)")
    parser.add_argument("--repo", default="", help="GitHub owner/repo override (default: parsed from remote)")
    parser.add_argument(
        "--skip-push",
        action="store_true",
        help="Upload signed payloads to Draft Release without running git push",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Run all local checks, build, signature verification, and pack without uploading or pushing",
    )
    args = parser.parse_args(argv)

    root = Path(__file__).resolve().parents[1]
    tag, version = normalize_tag(args.version)

    ensure_clean_worktree(root)
    verify_versions_match(root, version)
    commit, branch = resolve_tag_and_head(root, tag)
    cert_sha1 = read_signing_certificate(root)
    verify_keychain_identity(cert_sha1)

    remote_url = run_cmd(["git", "remote", "get-url", args.remote], cwd=root, capture=True)
    repo = args.repo.strip() or parse_github_repo(remote_url)

    archive_name = f"Termish-{version}-remote-services.tar.gz"
    with tempfile.TemporaryDirectory(prefix="termish-publish-") as tmp_dir:
        archive_path = Path(tmp_dir) / archive_name
        build_and_pack_payloads(root, cert_sha1, commit, archive_path)

        if args.dry_run:
            print(
                f"==> Dry run OK: would push {branch} -> stage {archive_name} into draft release "
                f"{repo}@{tag} (commit {commit[:10]}) -> push tag {tag}"
            )
            return 0

        token = get_github_token()
        if not args.skip_push:
            # Push branch first (does not trigger CI) so target_commitish exists on GitHub
            # when generating draft release notes.
            push_commit_and_tag(root, args.remote, branch, tag, push_tag=False)

        stage_draft_release_asset(repo, tag, commit, archive_path, token)

        if not args.skip_push:
            push_commit_and_tag(root, args.remote, "", tag, push_tag=True)
            print(f"==> Release pipeline triggered for {tag}: https://github.com/{repo}/actions")
        else:
            print(f"==> Draft release staged for {tag} (--skip-push set; tag not pushed)")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)

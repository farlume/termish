package dev.termish.ui

import kotlin.random.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 与桌面端 `Herdr.app` 共用的 `herdr-core` 布局文档（`doc.get` / `doc.set`, name = `"herdr-app"`）
 * 纯 Kotlin 同步引擎。
 *
 * 桌面端 `Herdr.app` 只渲染 `herdr-app` 文档中登记的 `spaces -> tabs -> root(panes)`；
 * 仅靠 `hc run --label where=...` 创建的终端不会出现在桌面端 Tab 栏中。
 * 本模块保留文档中所有未知字段（与 `herdr-app/src/mirror.rs` 的 `rest` 语义一致），
 * 支持：
 * 1. 读取 `doc.get` + `terminal.list` 合并生成与桌面端一致的 Space/Tab 列表；
 * 2. 将手机端新建的 Workspace / Tab 写入 `herdr-app` 文档（CAS version 重试）；
 * 3. 将历史遗留的未入档 `where` 标签终端（非子 agent）自动补录进 `herdr-app` 文档；
 * 4. 关闭终端时同步从 `herdr-app` 文档摘除对应 pane/空 tab/空 space。
 */
internal object HerdrAppDocument {
    const val DOC_NAME = "herdr-app"

    private val json = Json { ignoreUnknownKeys = true }

    internal data class DocSnapshot(
        val version: Long,
        val value: JsonObject,
    )

    internal data class RawTerminalRecord(
        val address: String,
        val agent: String,
        val cwd: String,
        val liveCwd: String,
        val state: String,
        val status: String,
        val where: String,
        val parent: String?,
        val labels: Map<String, String>,
        val cols: Int = 0,
        val rows: Int = 0,
    ) {
        val folderName: String
            get() =
                liveCwd
                    .ifBlank { cwd }
                    .trimEnd('/')
                    .substringAfterLast('/')
                    .ifEmpty { "~" }
    }

    internal data class LabelPatch(
        val address: String,
        val labels: Map<String, String>,
    )

    internal data class ReconcileResult(
        val updatedDoc: JsonObject,
        val labelPatches: List<LabelPatch>,
    )

    private data class PlacedTerminal(
        val spaceId: String,
        val spaceName: String,
        val spaceFolder: String,
        val tabId: String,
        val tabName: String,
        val paneIndexInTab: Int,
        val paneCountInTab: Int,
        val address: String,
    )

    /** 生成与 `herdr-app/src/model.rs` 同格式的 32 位十六进制随机 ID（sp / tb / p）。 */
    fun freshId(prefix: String): String {
        val hi =
            Random
                .nextLong()
                .toULong()
                .toString(16)
                .padStart(16, '0')
        val lo =
            Random
                .nextLong()
                .toULong()
                .toString(16)
                .padStart(16, '0')
        return "$prefix$hi$lo"
    }

    fun emptyDocument(): JsonObject = buildJsonObject { put("spaces", buildJsonArray {}) }

    /** 构造发往 `hc connect` 的单条 JSON-RPC 请求行（不含换行）。 */
    fun rpcRequestLine(
        id: Int,
        method: String,
        params: JsonObject,
    ): String =
        json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", params)
            },
        )

    fun docGetRequest(id: Int = 1): String =
        rpcRequestLine(
            id = id,
            method = "doc.get",
            params = buildJsonObject { put("name", DOC_NAME) },
        )

    fun docSetRequest(
        id: Int = 1,
        version: Long,
        value: JsonObject,
    ): String =
        rpcRequestLine(
            id = id,
            method = "doc.set",
            params =
                buildJsonObject {
                    put("name", DOC_NAME)
                    put("version", version)
                    put("value", value)
                },
        )

    fun terminalListRequest(id: Int = 2): String =
        rpcRequestLine(
            id = id,
            method = "terminal.list",
            params = buildJsonObject {},
        )

    fun terminalLabelRequest(
        id: Int,
        address: String,
        labels: Map<String, String>,
    ): String =
        rpcRequestLine(
            id = id,
            method = "terminal.label",
            params =
                buildJsonObject {
                    put("terminal", address)
                    put(
                        "labels",
                        buildJsonObject {
                            labels.forEach { (k, v) -> put(k, v) }
                        },
                    )
                },
        )

    /** 按行解析 `hc connect` 输出的 JSON-RPC 响应映射（id -> 响应对象），容忍前后杂输出。 */
    fun parseRpcResponses(raw: String): Map<Int, JsonObject> {
        val result = LinkedHashMap<Int, JsonObject>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) continue
            val obj = runCatching { json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: continue
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: continue
            result[id] = obj
        }
        return result
    }

    fun isConflictError(response: JsonObject?): Boolean {
        val err = response?.get("error") as? JsonObject ?: return false
        val data = err["data"] as? JsonObject ?: return false
        return (data["kind"] as? JsonPrimitive)?.contentOrNull == "conflict"
    }

    fun parseDocSnapshot(response: JsonObject?): DocSnapshot? {
        val result = response?.get("result") as? JsonObject ?: return null
        val version = (result["version"] as? JsonPrimitive)?.longOrNull ?: return null
        val rawValue = result["value"]
        val value =
            when (rawValue) {
                is JsonObject -> rawValue
                null, is JsonNull -> emptyDocument()
                else -> return null
            }
        return DocSnapshot(version = version, value = value)
    }

    fun parseTerminalListResponse(response: JsonObject?): List<RawTerminalRecord>? {
        val result = response?.get("result") as? JsonObject ?: return null
        val arr = result["terminals"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val address = obj.str("address")
            if (address.isBlank()) return@mapNotNull null
            val state = obj.str("state")
            val cwd = obj.str("cwd")
            val fg = obj["foreground"] as? JsonObject
            val liveCwd = fg?.str("cwd").orEmpty().ifBlank { cwd }
            val fgName = fg?.str("name").orEmpty()
            val statusEl = obj["status"]
            val statusWord = extractStatusWord(statusEl)
            val statusApp =
                (statusEl as? JsonObject)?.str("app").orEmpty()
            val argvFirst =
                (obj["argv"] as? JsonArray)
                    ?.firstOrNull()
                    ?.let { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                    .substringAfterLast('/')
            val agent =
                statusApp
                    .ifBlank { fgName }
                    .ifBlank { argvFirst }
            val labels =
                (obj["labels"] as? JsonObject)
                    ?.entries
                    ?.mapNotNull { (k, v) ->
                        (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
                    }?.toMap()
                    .orEmpty()
            val where = labels["where"].orEmpty()
            val parent = (obj["parent"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val cols = (obj["cols"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 0
            val rows = (obj["rows"] as? JsonPrimitive)?.longOrNull?.toInt() ?: 0
            RawTerminalRecord(
                address = address,
                agent = agent,
                cwd = cwd,
                liveCwd = liveCwd,
                state = state,
                status = statusWord,
                where = where,
                parent = parent,
                labels = labels,
                cols = cols,
                rows = rows,
            )
        }
    }

    /** 解析 `hc run --json` 单条输出中的 `(address, cwd)`。 */
    fun parseRunResult(raw: String): Pair<String, String>? {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start < 0 || end < start) return null
        val obj = runCatching { json.parseToJsonElement(trimmed.substring(start, end + 1)).jsonObject }.getOrNull() ?: return null
        val address = obj.str("address")
        if (address.isBlank()) return null
        val cwd = obj.str("cwd")
        return address to cwd
    }

    /** 从 `hc` 失败输出（stderr/stdout 的 JSON error 或纯文本）提取可读错误摘要。 */
    fun parseErrorMessage(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val start = trimmed.indexOf('{')
        val end = trimmed.lastIndexOf('}')
        if (start >= 0 && end > start) {
            val obj = runCatching { json.parseToJsonElement(trimmed.substring(start, end + 1)).jsonObject }.getOrNull()
            val errEl = obj?.get("error")
            when (errEl) {
                is JsonObject -> {
                    val msg = errEl.str("message").trim()
                    val hint = errEl.str("hint").trim()
                    if (msg.isNotEmpty()) {
                        return if (hint.isNotEmpty()) "$msg ($hint)" else msg
                    }
                }
                is JsonPrimitive -> {
                    val msg = errEl.contentOrNull.orEmpty().trim()
                    if (msg.isNotEmpty()) return msg
                }
                else -> Unit
            }
        }
        return trimmed
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(200)
    }

    /** 递归提取布局节点树中所有绑定的 terminal 地址（含 children 与 floating）。 */
    fun collectTerminalsInNode(
        node: JsonObject?,
        out: MutableList<String>,
    ) {
        if (node == null) return
        val content = node["content"] as? JsonObject
        val addr = content?.str("terminal").orEmpty()
        if (addr.isNotBlank()) out += addr
        val floating = node["floating"] as? JsonArray
        floating?.forEach { f ->
            val fContent = (f as? JsonObject)?.get("content") as? JsonObject
            val fAddr = fContent?.str("terminal").orEmpty()
            if (fAddr.isNotBlank()) out += fAddr
        }
        val children = node["children"] as? JsonArray
        children?.forEach { child ->
            collectTerminalsInNode(child as? JsonObject, out)
        }
    }

    fun findSpaceIdOfTerminal(
        doc: JsonObject,
        address: String,
    ): String? {
        val spaces = doc["spaces"] as? JsonArray ?: return null
        for (s in spaces) {
            val spaceObj = s as? JsonObject ?: continue
            val tabs = spaceObj["tabs"] as? JsonArray ?: continue
            for (t in tabs) {
                val root = (t as? JsonObject)?.get("root") as? JsonObject
                val addrs = ArrayList<String>()
                collectTerminalsInNode(root, addrs)
                if (address in addrs) {
                    return spaceObj.str("id")
                }
            }
        }
        return null
    }

    fun collectAllDocumentAddresses(doc: JsonObject): Set<String> {
        val set = LinkedHashSet<String>()
        val spaces = doc["spaces"] as? JsonArray ?: return set
        for (s in spaces) {
            val tabs = (s as? JsonObject)?.get("tabs") as? JsonArray ?: continue
            for (t in tabs) {
                val root = (t as? JsonObject)?.get("root") as? JsonObject
                val addrs = ArrayList<String>()
                collectTerminalsInNode(root, addrs)
                set.addAll(addrs)
            }
        }
        return set
    }

    private fun resolveSpaceDisplayName(
        spaceObj: JsonObject,
        terminalsByAddress: Map<String, RawTerminalRecord>,
    ): String {
        val explicit = spaceObj.str("name").trim()
        if (explicit.isNotEmpty()) return explicit
        val tabs = spaceObj["tabs"] as? JsonArray
        if (tabs != null) {
            for (t in tabs) {
                val addrs = ArrayList<String>()
                collectTerminalsInNode((t as? JsonObject)?.get("root") as? JsonObject, addrs)
                for (addr in addrs) {
                    val rec = terminalsByAddress[addr] ?: continue
                    val fromWhere = rec.where.substringBefore(" / ").trim()
                    if (fromWhere.isNotEmpty()) return fromWhere
                    if (rec.folderName.isNotEmpty()) return rec.folderName
                }
            }
        }
        return spaceObj
            .str("folder")
            .trimEnd('/')
            .substringAfterLast('/')
            .ifEmpty { "~" }
    }

    /** 合并 `herdr-app` 布局文档与 `terminal.list`，按桌面端空间与 Tab 顺序产出列表。 */
    fun mergeTerminals(
        doc: JsonObject,
        records: List<RawTerminalRecord>,
    ): List<HerdrTerminalItem> {
        val liveRecords = records.filter { it.state.equals("live", ignoreCase = true) || it.state.isBlank() }
        val byAddr = liveRecords.associateBy { it.address }
        val placed = ArrayList<PlacedTerminal>()
        val placedAddrs = LinkedHashSet<String>()

        val spaces = doc["spaces"] as? JsonArray ?: JsonArray(emptyList())
        for (sEl in spaces) {
            val spaceObj = sEl as? JsonObject ?: continue
            val spaceId = spaceObj.str("id")
            val spaceName = resolveSpaceDisplayName(spaceObj, byAddr)
            val spaceFolder = spaceObj.str("folder")
            val tabs = spaceObj["tabs"] as? JsonArray ?: continue
            tabs.forEachIndexed { tabIdx, tEl ->
                val tabObj = tEl as? JsonObject ?: return@forEachIndexed
                val tabId = tabObj.str("id")
                val rawTabName = tabObj.str("name").trim()
                val baseTabName = rawTabName.ifEmpty { "${tabIdx + 1}" }
                val addrs = ArrayList<String>()
                collectTerminalsInNode(tabObj["root"] as? JsonObject, addrs)
                val liveAddrs = addrs.distinct().filter { it in byAddr && it !in placedAddrs }
                liveAddrs.forEachIndexed { paneIdx, addr ->
                    placedAddrs += addr
                    placed +=
                        PlacedTerminal(
                            spaceId = spaceId,
                            spaceName = spaceName,
                            spaceFolder = spaceFolder,
                            tabId = tabId,
                            tabName = if (liveAddrs.size > 1) "$baseTabName · ${paneIdx + 1}" else baseTabName,
                            paneIndexInTab = paneIdx,
                            paneCountInTab = liveAddrs.size,
                            address = addr,
                        )
                }
            }
        }

        val items = ArrayList<HerdrTerminalItem>(liveRecords.size)
        for (p in placed) {
            val rec = byAddr[p.address] ?: continue
            items +=
                HerdrTerminalItem(
                    address = rec.address,
                    agent = rec.agent,
                    cwd = rec.liveCwd.ifBlank { p.spaceFolder },
                    state = rec.state,
                    where = "${p.spaceName} / ${p.tabName}",
                    status = rec.status,
                    spaceId = p.spaceId,
                    tabId = p.tabId,
                    cols = rec.cols,
                    rows = rec.rows,
                )
        }
        // 未登记在文档中的活跃终端仍保留展示（避免遗漏 CLI 或旧版手机端启动的终端）
        for (rec in liveRecords) {
            if (rec.address in placedAddrs) continue
            items +=
                HerdrTerminalItem(
                    address = rec.address,
                    agent = rec.agent,
                    cwd = rec.liveCwd,
                    state = rec.state,
                    where = rec.where,
                    status = rec.status,
                    cols = rec.cols,
                    rows = rec.rows,
                )
        }
        return items
    }

    private fun buildTabJson(
        tabId: String,
        tabName: String,
        paneId: String,
        address: String,
    ): JsonObject =
        buildJsonObject {
            put("id", tabId)
            put("name", tabName)
            put(
                "root",
                buildJsonObject {
                    put("id", tabId)
                    put("type", "row")
                    put(
                        "children",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("id", paneId)
                                    put("type", "block")
                                    put(
                                        "content",
                                        buildJsonObject {
                                            put("terminal", address)
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            )
        }

    private fun buildSpaceJson(
        spaceId: String,
        spaceName: String,
        folder: String,
        initialTab: JsonObject,
    ): JsonObject =
        buildJsonObject {
            put("id", spaceId)
            put("name", spaceName)
            put("folder", folder)
            put("tabs", buildJsonArray { add(initialTab) })
        }

    /**
     * 向 `herdr-app` 文档中新增一个 Tab（命中已有空间）或新建一个 Space + Tab。
     * 若 [address] 已登记在文档中，直接保持原文档不变避免重复生成 pane/Tab。
     * 完整保留文档里所有其他空间、Tab 及未知字段。
     */
    fun addTabToDocument(
        doc: JsonObject,
        targetSpaceId: String?,
        spaceName: String,
        folder: String,
        newSpaceId: String,
        tabId: String,
        tabName: String,
        paneId: String,
        address: String,
        recordsByAddress: Map<String, RawTerminalRecord> = emptyMap(),
    ): Pair<JsonObject, String> {
        val existingSpaceId = findSpaceIdOfTerminal(doc, address)
        if (existingSpaceId != null) {
            return doc to existingSpaceId.ifBlank { targetSpaceId?.takeIf { it.isNotBlank() } ?: newSpaceId }
        }
        val newTab = buildTabJson(tabId = tabId, tabName = tabName, paneId = paneId, address = address)
        val spaces = (doc["spaces"] as? JsonArray)?.toMutableList() ?: mutableListOf()

        val matchIndex =
            when {
                !targetSpaceId.isNullOrBlank() ->
                    spaces.indexOfFirst { (it as? JsonObject)?.str("id") == targetSpaceId }
                else -> -1
            }.let { byId ->
                if (byId >= 0) {
                    byId
                } else if (!targetSpaceId.isNullOrBlank() && spaceName.isNotBlank()) {
                    // 按 ID 未找到时，按展示名兜底匹配同一空间
                    spaces.indexOfFirst { el ->
                        val sObj = el as? JsonObject ?: return@indexOfFirst false
                        resolveSpaceDisplayName(sObj, recordsByAddress) == spaceName
                    }
                } else {
                    -1
                }
            }

        val resolvedSpaceId: String
        if (matchIndex >= 0) {
            val existing = spaces[matchIndex].jsonObject
            resolvedSpaceId = existing.str("id").ifBlank { newSpaceId }
            val updatedTabs = ((existing["tabs"] as? JsonArray)?.toMutableList() ?: mutableListOf()).apply { add(newTab) }
            val updatedSpace =
                JsonObject(
                    existing.toMutableMap().apply {
                        put("tabs", JsonArray(updatedTabs))
                    },
                )
            spaces[matchIndex] = updatedSpace
        } else {
            resolvedSpaceId = newSpaceId
            spaces +=
                buildSpaceJson(
                    spaceId = newSpaceId,
                    spaceName = spaceName,
                    folder = folder,
                    initialTab = newTab,
                )
        }

        val updatedDoc =
            JsonObject(
                doc.toMutableMap().apply {
                    put("spaces", JsonArray(spaces))
                },
            )
        return updatedDoc to resolvedSpaceId
    }

    /**
     * 将已存在但未写入 `herdr-app` 文档的用户终端（`state=live`、`parent=null` 且带 `where="<space> / <tab>"`）
     * 自动补录到对应空间（若无同名空间则新建），使桌面端 `Herdr.app` 立刻显示这些 Tab。
     */
    fun reconcileUnplacedTerminals(
        doc: JsonObject,
        records: List<RawTerminalRecord>,
        idGenerator: (String) -> String = ::freshId,
    ): ReconcileResult? {
        val placed = collectAllDocumentAddresses(doc)
        val candidates =
            records.filter { rec ->
                rec.state.equals("live", ignoreCase = true) &&
                    rec.parent == null &&
                    rec.address !in placed &&
                    rec.where.contains(" / ") &&
                    rec.labels["herdr.space"].isNullOrBlank()
            }
        if (candidates.isEmpty()) return null

        val byAddr = records.associateBy { it.address }
        var currentDoc = doc
        val patches = ArrayList<LabelPatch>(candidates.size)

        for (rec in candidates) {
            val wantSpace = rec.where.substringBefore(" / ").trim()
            val wantTab = rec.where.substringAfter(" / ").trim()
            val spaces = currentDoc["spaces"] as? JsonArray ?: JsonArray(emptyList())
            val existingSpaceId =
                spaces
                    .mapNotNull { it as? JsonObject }
                    .firstOrNull { sObj ->
                        val disp = resolveSpaceDisplayName(sObj, byAddr)
                        wantSpace.isNotEmpty() && disp == wantSpace
                    }?.str("id")
                    ?.takeIf { it.isNotBlank() }

            val newSpaceId = existingSpaceId ?: idGenerator("sp")
            val tabId = idGenerator("tb")
            val paneId = idGenerator("p")
            val (nextDoc, resolvedSpaceId) =
                addTabToDocument(
                    doc = currentDoc,
                    targetSpaceId = existingSpaceId,
                    spaceName = wantSpace,
                    folder = rec.cwd.ifBlank { rec.liveCwd },
                    newSpaceId = newSpaceId,
                    tabId = tabId,
                    tabName = wantTab,
                    paneId = paneId,
                    address = rec.address,
                    recordsByAddress = byAddr,
                )
            currentDoc = nextDoc
            patches +=
                LabelPatch(
                    address = rec.address,
                    labels =
                        mapOf(
                            "herdr.space" to resolvedSpaceId,
                            "herdr.tab" to tabId,
                            "herdr.seen" to (rec.labels["herdr.seen"] ?: "0"),
                        ),
                )
        }
        return ReconcileResult(updatedDoc = currentDoc, labelPatches = patches)
    }

    /** 从 `herdr-app` 文档中移除指定 terminal 对应的 pane（若 Tab 为空则删 Tab，Space 为空则删 Space）。 */
    fun removeTerminalFromDocument(
        doc: JsonObject,
        address: String,
    ): JsonObject? {
        val spaces = doc["spaces"] as? JsonArray ?: return null
        var changed = false
        val keptSpaces = ArrayList<JsonElement>(spaces.size)
        for (sEl in spaces) {
            val spaceObj = sEl as? JsonObject
            if (spaceObj == null) {
                keptSpaces += sEl
                continue
            }
            val tabs = spaceObj["tabs"] as? JsonArray
            if (tabs == null) {
                keptSpaces += spaceObj
                continue
            }
            val keptTabs = ArrayList<JsonElement>(tabs.size)
            for (tEl in tabs) {
                val tabObj = tEl as? JsonObject
                if (tabObj == null) {
                    keptTabs += tEl
                    continue
                }
                val root = tabObj["root"] as? JsonObject
                val (prunedRoot, nodeChanged) = pruneNode(root, address)
                if (nodeChanged) changed = true
                if (prunedRoot != null && hasAnyBlock(prunedRoot)) {
                    keptTabs +=
                        if (nodeChanged) {
                            JsonObject(tabObj.toMutableMap().apply { put("root", prunedRoot) })
                        } else {
                            tabObj
                        }
                } else if (nodeChanged) {
                    // 该 Tab 中唯一 pane 被移除，顺带移除空 Tab
                } else {
                    keptTabs += tabObj
                }
            }
            if (keptTabs.isNotEmpty()) {
                keptSpaces +=
                    if (keptTabs.size != tabs.size || changed) {
                        JsonObject(spaceObj.toMutableMap().apply { put("tabs", JsonArray(keptTabs)) })
                    } else {
                        spaceObj
                    }
            }
        }
        if (!changed) return null
        return JsonObject(doc.toMutableMap().apply { put("spaces", JsonArray(keptSpaces)) })
    }

    private fun pruneNode(
        node: JsonObject?,
        address: String,
    ): Pair<JsonObject?, Boolean> {
        if (node == null) return null to false
        val content = node["content"] as? JsonObject
        if (content?.str("terminal") == address) {
            return null to true
        }
        var changed = false
        val map = node.toMutableMap()

        val floating = node["floating"] as? JsonArray
        if (floating != null) {
            val keptFloating =
                floating.filter { f ->
                    val fAddr = ((f as? JsonObject)?.get("content") as? JsonObject)?.str("terminal")
                    val remove = fAddr == address
                    if (remove) changed = true
                    !remove
                }
            if (changed) map["floating"] = JsonArray(keptFloating)
        }

        val children = node["children"] as? JsonArray
        if (children != null) {
            val keptChildren = ArrayList<JsonElement>(children.size)
            for (child in children) {
                val (pruned, cChanged) = pruneNode(child as? JsonObject, address)
                if (cChanged) changed = true
                if (pruned != null) keptChildren += pruned
            }
            if (changed) map["children"] = JsonArray(keptChildren)
        }
        return (if (changed) JsonObject(map) else node) to changed
    }

    private fun hasAnyBlock(node: JsonObject?): Boolean {
        if (node == null) return false
        if (node["content"] is JsonObject) return true
        val floating = node["floating"] as? JsonArray
        if (floating != null && floating.isNotEmpty()) return true
        val children = node["children"] as? JsonArray ?: return false
        return children.any { hasAnyBlock(it as? JsonObject) }
    }

    private fun extractStatusWord(el: JsonElement?): String =
        when (el) {
            is JsonPrimitive -> el.contentOrNull.orEmpty()
            is JsonObject -> (el["state"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            else -> ""
        }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
}

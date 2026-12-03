package me.rerere.rikkahub.data.sync.importer

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.uuid.Uuid
import kotlin.time.Instant as KotlinInstant

/**
 * Imports the data export package produced by DeepSeek's official website (export format v3).
 *
 * 包结构：
 * ```
 * manifest.json               {"export_format_version":3}
 * chat_session_index.json     [{id, title, pinned, message_count, inserted_at, updated_at}]
 * chat_sessions/<uuid>.json   单个会话，见下
 * chat_sessions/<uuid>_files/ 附件本体（文件名形如 <fileId>_image.png）
 * ```
 *
 * 会话文件：
 * ```
 * session = { id, title, pinned, current_message_id, inserted_at, updated_at, messages[] }
 * message = { id:int, parent_id:int|null, role, status, inserted_at, fragments[] }
 * ```
 *
 * 与旧的 `conversations.json`（`mapping` + `children` 自顶向下）不同，新版只有扁平的
 * `messages[]` 和 `parent_id`：主链从 `current_message_id` 沿 `parent_id` 上溯到根即可还原；
 * 同一 `parent_id` 下若有多个兄弟，就是「重新生成 / 重新提问」留下的分支。
 *
 * fragment 映射：
 *
 * | fragment | 归属 | 转换结果 |
 * |---|---|---|
 * | `REQUEST` | 用户 | `UIMessagePart.Text` |
 * | `FILE` | 用户 | `Image` / `Document`（附件本体在 `_files` 里，条目缺失才降级为文字提示） |
 * | `RESPONSE` / `TEMPLATE_RESPONSE` | 助手 | `UIMessagePart.Text` |
 * | `THINK` | 助手 | `UIMessagePart.Reasoning`（App 内渲染为「思考」块） |
 * | `TOOL_SEARCH` / `TOOL_IMAGE_SEARCH` / `READ_LINK` | 助手 | `UIMessagePart.ServerTool`，带结果列表 |
 * | `TOOL_OPEN` | 助手 | `UIMessagePart.ServerTool("open")` |
 * | `TOOL_FIND` | 助手 | `UIMessagePart.ServerTool("find")` |
 * | `CONTENT_RISK` | 助手 | `UIMessagePart.Notice`（内容提示） |
 */
object DeepSeekImporter {
    private const val SESSIONS_DIR = "chat_sessions"
    private const val SESSION_INDEX_PATH = "chat_session_index.json"
    private const val MAX_JSON_ENTRY_SIZE = 256L * 1024 * 1024
    private const val MAX_ATTACHMENT_ENTRY_SIZE = 64L * 1024 * 1024

    private const val FRAGMENT_REQUEST = "REQUEST"
    private const val FRAGMENT_RESPONSE = "RESPONSE"
    private const val FRAGMENT_TEMPLATE_RESPONSE = "TEMPLATE_RESPONSE"
    private const val FRAGMENT_THINK = "THINK"
    private const val FRAGMENT_FILE = "FILE"
    private const val FRAGMENT_TOOL_SEARCH = "TOOL_SEARCH"
    private const val FRAGMENT_TOOL_OPEN = "TOOL_OPEN"
    private const val FRAGMENT_TOOL_FIND = "TOOL_FIND"
    private const val FRAGMENT_TOOL_IMAGE_SEARCH = "TOOL_IMAGE_SEARCH"
    private const val FRAGMENT_READ_LINK = "READ_LINK"
    private const val FRAGMENT_CONTENT_RISK = "CONTENT_RISK"

    private const val TOOL_SEARCH = "search_web"
    private const val TOOL_OPEN = "open"
    private const val TOOL_FIND = "find"
    private const val TOOL_IMAGE_SEARCH = "image_search"
    private const val TOOL_READ_LINK = "read_link"

    private val USER_FRAGMENT_TYPES = setOf(FRAGMENT_REQUEST, FRAGMENT_FILE)
    private val ASSISTANT_FRAGMENT_TYPES = setOf(
        FRAGMENT_RESPONSE,
        FRAGMENT_TEMPLATE_RESPONSE,
        FRAGMENT_THINK,
        FRAGMENT_TOOL_SEARCH,
        FRAGMENT_TOOL_OPEN,
        FRAGMENT_TOOL_FIND,
        FRAGMENT_TOOL_IMAGE_SEARCH,
        FRAGMENT_READ_LINK,
        FRAGMENT_CONTENT_RISK,
    )

    /**
     * @param shouldImportConversation 返回 false 时跳过该会话（用于避免重复导入已存在的记录）
     * @param saveAttachment 附件落盘回调，返回可用的 url（如 `content://` / `file://`）；返回 null 时该附件降级为文字提示
     * @param onConversation 每解析出一个会话就回调一次，便于边解析边落库
     */
    suspend fun importStreaming(
        file: File,
        assistantId: Uuid,
        shouldImportConversation: suspend (Uuid) -> Boolean = { true },
        saveAttachment: suspend (DeepSeekAttachmentResource) -> String? = { null },
        onConversation: suspend (Conversation) -> Unit,
    ): DeepSeekStreamingImportResult {
        var parsedConversations = 0
        val stats = ImportStats()

        ZipFile(file).use { zip ->
            val sessionPaths = zip.sessionEntryPaths()
            if (sessionPaths.isEmpty()) {
                error("Invalid DeepSeek export: $SESSIONS_DIR not found")
            }

            zip.orderedSessionPaths(sessionPaths).forEach { path ->
                val entry = zip.getEntry(path) ?: return@forEach
                if (entry.isDirectory || !entry.hasAllowedSize(MAX_JSON_ENTRY_SIZE)) return@forEach
                val session = runCatching {
                    zip.readEntryBytes(entry, MAX_JSON_ENTRY_SIZE)
                        .toString(StandardCharsets.UTF_8)
                        .let(JsonInstant::parseToJsonElement) as? JsonObject
                }.getOrNull() ?: return@forEach

                val rawId = session["id"].ownString()?.takeIf { it.isNotBlank() }
                    ?: path.substringAfterLast('/').removeSuffix(".json")
                val conversationId = stableUuid("deepseek:session:$rawId")
                if (!shouldImportConversation(conversationId)) return@forEach

                val parsed = parseSession(
                    session = session,
                    rawId = rawId,
                    conversationId = conversationId,
                    assistantId = assistantId,
                    zip = zip,
                    saveAttachment = saveAttachment,
                )
                if (parsed == null) {
                    stats.skippedConversations++
                    return@forEach
                }
                stats.merge(parsed.stats)
                parsedConversations++
                onConversation(parsed.conversation)
            }
        }

        return DeepSeekStreamingImportResult(
            parsedConversations = parsedConversations,
            importedReasoningParts = stats.reasoningParts,
            importedSearchParts = stats.searchParts,
            importedAttachmentParts = stats.importedAttachments,
            skippedAttachmentParts = stats.skippedAttachments,
            skippedEmptyMessages = stats.emptyMessages,
            branchMessages = stats.branchMessages,
            skippedConversations = stats.skippedConversations,
        )
    }

    private suspend fun parseSession(
        session: JsonObject,
        rawId: String,
        conversationId: Uuid,
        assistantId: Uuid,
        zip: ZipFile,
        saveAttachment: suspend (DeepSeekAttachmentResource) -> String?,
    ): ParsedConversation? {
        val rawMessages = (session["messages"] as? JsonArray)
            .orEmpty()
            .mapNotNull { it as? JsonObject }
            .mapNotNull { it.toRawMessage() }
        if (rawMessages.isEmpty()) return null

        val byId = rawMessages.associateBy { it.id }
        val order = rawMessages.withIndex().associate { (index, message) -> message.id to index }
        val children = rawMessages.groupBy { it.parentId }
        val mainlineIds = buildMainline(session["current_message_id"].ownString(), byId, children, order)
        if (mainlineIds.isEmpty()) return null
        val mainlineSet = mainlineIds.toHashSet()

        // 「重新生成」：主链某条助手消息的同父兄弟也都是助手回复，合并成一个节点的候选项，
        // 默认选中导出时真正保留的那条（`current_message_id` 所在分支）。
        val candidateGroups = mutableMapOf<String, List<RawMessage>>()
        val consumedKeys = mutableSetOf<String>()
        mainlineIds.forEach { id ->
            val message = byId[id] ?: return@forEach
            if (message.role != MessageRole.ASSISTANT) return@forEach
            val siblings = children[message.parentId].orEmpty().filter { it.role == MessageRole.ASSISTANT }
            if (siblings.size > 1) {
                candidateGroups[id] = siblings
                siblings.forEach { consumedKeys += it.id }
            }
        }

        val fallbackMillis = session["inserted_at"].asInstant()
            ?: rawMessages.mapNotNull { it.insertedAt }.minOrNull()
            ?: System.currentTimeMillis()

        val stats = ImportStats()
        val messageCache = HashMap<String, UIMessage?>()

        suspend fun messageOf(id: String): UIMessage? {
            if (messageCache.containsKey(id)) return messageCache[id]
            val parsed = byId[id]?.let {
                parseMessage(
                    raw = it,
                    conversationId = rawId,
                    fallbackMillis = fallbackMillis,
                    zip = zip,
                    saveAttachment = saveAttachment,
                    stats = stats,
                )
            }
            messageCache[id] = parsed
            return parsed
        }

        val messageNodes = arrayListOf<MessageNode>()
        mainlineIds.forEach { id ->
            val candidates = candidateGroups[id]
            if (candidates != null) {
                val parsedCandidates = candidates.mapNotNull { raw -> messageOf(raw.id)?.let { raw.id to it } }
                if (parsedCandidates.isNotEmpty()) {
                    messageNodes += MessageNode(
                        id = stableUuid("deepseek:node:$rawId:$id"),
                        messages = parsedCandidates.map { it.second },
                        selectIndex = parsedCandidates.indexOfFirst { it.first == id }.coerceAtLeast(0),
                    )
                }
            } else {
                messageOf(id)?.let { message ->
                    messageNodes += MessageNode(
                        id = stableUuid("deepseek:node:$rawId:$id"),
                        messages = listOf(message),
                        selectIndex = 0,
                    )
                }
            }
        }

        // 非主链的兄弟 / 子树（重新提问、旧版本回复的后续）：按文件顺序逐个成节点追加到末尾，
        // 保证不丢消息。被合并进候选项的助手回复本身不再单独成节点，但它的子树照常保留。
        branchMessageIds(rawMessages, byId, children, order, mainlineSet, consumedKeys).forEach { id ->
            messageOf(id)?.let { message ->
                messageNodes += MessageNode(
                    id = stableUuid("deepseek:node:$rawId:$id"),
                    messages = listOf(message),
                    selectIndex = 0,
                )
                stats.branchMessages++
            }
        }

        val allNodes = messageNodes.filter { it.messages.isNotEmpty() }
        if (allNodes.isEmpty()) return null

        val timestamps = rawMessages.mapNotNull { it.insertedAt }
        val createMillis = session["inserted_at"].asInstant() ?: timestamps.minOrNull() ?: fallbackMillis
        val updateMillis = session["updated_at"].asInstant() ?: timestamps.maxOrNull() ?: createMillis

        val title = session["title"].ownString()?.takeIf { it.isNotBlank() } ?: rawId
        return ParsedConversation(
            conversation = Conversation(
                id = conversationId,
                assistantId = assistantId,
                title = title,
                messageNodes = allNodes,
                createAt = java.time.Instant.ofEpochMilli(createMillis),
                updateAt = java.time.Instant.ofEpochMilli(updateMillis),
            ),
            stats = stats,
        )
    }

    /** 主链：从 `current_message_id` 沿 `parent_id` 上溯到根，再反转成根→叶的顺序。 */
    private fun buildMainline(
        currentId: String?,
        byId: Map<String, RawMessage>,
        children: Map<String?, List<RawMessage>>,
        order: Map<String, Int>,
    ): List<String> {
        val start = currentId?.takeIf(byId::containsKey) ?: leafId(byId, children, order)
        val chain = ArrayDeque<String>()
        val seen = mutableSetOf<String>()
        var cursor = start
        while (cursor != null && seen.add(cursor)) {
            chain.addFirst(cursor)
            cursor = byId[cursor]?.parentId?.takeIf(byId::containsKey)
        }
        return chain.toList()
    }

    /** `current_message_id` 缺失时的兜底：取文件顺序里最后一条没有子节点的消息。 */
    private fun leafId(
        byId: Map<String, RawMessage>,
        children: Map<String?, List<RawMessage>>,
        order: Map<String, Int>,
    ): String? = byId.values
        .filter { children[it.id].isNullOrEmpty() }
        .maxByOrNull { order[it.id] ?: -1 }
        ?.id

    /**
     * 非主链消息的落库顺序（DFS，兄弟按文件顺序）。起点是「父节点落在主链上、或父节点缺失」
     * 的消息；被合并进候选项的助手回复不单独落库，但会继续往下遍历它的子树。
     */
    private fun branchMessageIds(
        rawMessages: List<RawMessage>,
        byId: Map<String, RawMessage>,
        children: Map<String?, List<RawMessage>>,
        order: Map<String, Int>,
        mainlineIds: Set<String>,
        consumedKeys: Set<String>,
    ): List<String> {
        val result = arrayListOf<String>()
        val visited = mutableSetOf<String>()

        fun walk(id: String) {
            if (!visited.add(id)) return
            if (id !in mainlineIds && id !in consumedKeys) result += id
            children[id].orEmpty()
                .sortedBy { order[it.id] ?: Int.MAX_VALUE }
                .forEach { walk(it.id) }
        }

        rawMessages
            .filter { it.id !in mainlineIds }
            .filter { it.parentId == null || !byId.containsKey(it.parentId) || it.parentId in mainlineIds }
            .sortedBy { order[it.id] ?: Int.MAX_VALUE }
            .forEach { walk(it.id) }
        return result
    }

    private suspend fun parseMessage(
        raw: RawMessage,
        conversationId: String,
        fallbackMillis: Long,
        zip: ZipFile,
        saveAttachment: suspend (DeepSeekAttachmentResource) -> String?,
        stats: ImportStats,
    ): UIMessage? {
        if (raw.fragments.isEmpty()) return null

        // 思考片段统一排在正文之前，与 App 的「思考过程」渲染顺序一致
        val reasoning = arrayListOf<UIMessagePart>()
        val userParts = arrayListOf<UIMessagePart>()
        val body = arrayListOf<UIMessagePart>()

        raw.fragments.forEach { fragment ->
            when (fragment.type) {
                FRAGMENT_REQUEST -> fragment.content
                    ?.takeIf { it.isNotBlank() }
                    ?.let { userParts += UIMessagePart.Text(it) }

                FRAGMENT_FILE -> fragment.files.forEach { file ->
                    userParts += resolveAttachment(file, zip, saveAttachment, stats)
                }

                FRAGMENT_THINK -> fragment.content
                    ?.takeIf { it.isNotBlank() }
                    ?.let { content ->
                        reasoning += UIMessagePart.Reasoning(reasoning = content)
                        stats.reasoningParts++
                    }

                FRAGMENT_RESPONSE, FRAGMENT_TEMPLATE_RESPONSE -> fragment.content
                    ?.takeIf { it.isNotBlank() }
                    ?.let { body += UIMessagePart.Text(it) }

                FRAGMENT_CONTENT_RISK -> fragment.content
                    ?.takeIf { it.isNotBlank() }
                    ?.let { body += UIMessagePart.Notice(title = "内容提示", text = it) }

                FRAGMENT_TOOL_SEARCH -> {
                    val hasResults = fragment.results.isNotEmpty()
                    if (hasResults || fragment.queries.isNotEmpty()) {
                        body += UIMessagePart.ServerTool(
                            toolCallId = "",
                            toolName = TOOL_SEARCH,
                            input = buildJsonObject {
                                put("query", fragment.queries.joinToString(" / "))
                                put("queries", buildJsonArray { fragment.queries.forEach { add(JsonPrimitive(it)) } })
                            },
                            output = searchOutput(fragment.results),
                            status = fragment.status.toServerToolStatus(),
                        )
                        if (hasResults) stats.searchParts++
                    }
                }

                FRAGMENT_TOOL_IMAGE_SEARCH -> body += UIMessagePart.ServerTool(
                    toolCallId = "",
                    toolName = TOOL_IMAGE_SEARCH,
                    input = null,
                    output = searchOutput(fragment.results),
                    status = fragment.status.toServerToolStatus(),
                )

                FRAGMENT_READ_LINK -> body += UIMessagePart.ServerTool(
                    toolCallId = "",
                    toolName = TOOL_READ_LINK,
                    input = null,
                    output = searchOutput(fragment.results),
                    status = fragment.status.toServerToolStatus(),
                )

                FRAGMENT_TOOL_OPEN -> {
                    val url = fragment.url?.takeIf { it.isNotBlank() }
                    body += UIMessagePart.ServerTool(
                        toolCallId = "",
                        toolName = TOOL_OPEN,
                        input = url?.let { buildJsonObject { put("url", it) } },
                        output = if (url != null) {
                            searchOutput(
                                listOf(
                                    ExportSearchResult(
                                        url = url,
                                        title = fragment.title.orEmpty(),
                                        snippet = fragment.snippet.orEmpty()
                                    )
                                )
                            )
                        } else {
                            null
                        },
                        status = fragment.status.toServerToolStatus(),
                    )
                }

                FRAGMENT_TOOL_FIND -> body += UIMessagePart.ServerTool(
                    toolCallId = "",
                    toolName = TOOL_FIND,
                    input = fragment.pattern?.takeIf { it.isNotBlank() }
                        ?.let { buildJsonObject { put("pattern", it) } },
                    output = null,
                    status = fragment.status.toServerToolStatus(),
                )
            }
        }

        val orderedParts = buildList {
            addAll(reasoning)
            addAll(userParts)
            addAll(body)
        }
        if (orderedParts.isEmpty()) {
            stats.emptyMessages++
            return null
        }

        val createdAt = KotlinInstant.fromEpochMilliseconds(raw.insertedAt ?: fallbackMillis)
            .toLocalDateTime(TimeZone.currentSystemDefault())
        return UIMessage(
            id = stableUuid("deepseek:message:$conversationId:${raw.id}"),
            role = raw.role ?: MessageRole.ASSISTANT,
            parts = orderedParts,
            createdAt = createdAt,
        )
    }

    /** 搜索结果统一写成 `{items:[{title,url,snippet}]}`，与 App 内搜索结果卡片使用同一份结构。 */
    private fun searchOutput(results: List<ExportSearchResult>): JsonElement = buildJsonObject {
        put(
            "items",
            buildJsonArray {
                results.forEach { result ->
                    add(
                        buildJsonObject {
                            put("title", result.title)
                            put("url", result.url)
                            if (result.snippet.isNotBlank()) put("snippet", result.snippet)
                        }
                    )
                }
            },
        )
    }

    private suspend fun resolveAttachment(
        file: ExportAttachment,
        zip: ZipFile,
        saveAttachment: suspend (DeepSeekAttachmentResource) -> String?,
        stats: ImportStats,
    ): UIMessagePart {
        val path = file.exportPath?.takeIf { it.isNotBlank() }
        val entry = path?.let(zip::getEntry)
        if (entry != null && !entry.isDirectory && entry.hasAllowedSize(MAX_ATTACHMENT_ENTRY_SIZE)) {
            val bytes = runCatching { zip.readEntryBytes(entry, MAX_ATTACHMENT_ENTRY_SIZE) }.getOrNull()
            if (bytes != null) {
                val fileName = file.fileName?.takeIf { it.isNotBlank() } ?: path.substringAfterLast('/')
                val mime = mimeTypeOf(fileName)
                val url = saveAttachment(
                    DeepSeekAttachmentResource(
                        fileName = fileName,
                        bytes = bytes,
                        mimeType = mime,
                        isImage = file.isImage,
                    )
                )
                if (!url.isNullOrBlank()) {
                    stats.importedAttachments++
                    return if (file.isImage) {
                        UIMessagePart.Image(url)
                    } else {
                        UIMessagePart.Document(url = url, fileName = fileName, mime = mime)
                    }
                }
            }
        }
        stats.skippedAttachments++
        return UIMessagePart.Text(attachmentNotice(file))
    }

    private fun attachmentNotice(attachment: ExportAttachment): String {
        val name = attachment.fileName?.takeIf { it.isNotBlank() }
            ?: attachment.exportPath?.substringAfterLast('/')
            ?: "未命名文件"
        val size = attachment.size
            ?.takeIf { it > 0 }
            ?.let { "，%.1f KB".format(it / 1024.0) }
            .orEmpty()
        return "[附件] $name$size（DeepSeek 导出包未包含该附件本体，仅保留记录）"
    }

    private fun mimeTypeOf(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "heic", "heif" -> "image/heic"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain"
        "md" -> "text/markdown"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "ppt" -> "application/vnd.ms-powerpoint"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

    private fun JsonObject.toRawMessage(): RawMessage? {
        val id = this["id"].ownString()?.takeIf { it.isNotBlank() } ?: return null
        val fragments = this["fragments"].asArray().mapNotNull { (it as? JsonObject)?.toRawFragment() }
        return RawMessage(
            id = id,
            parentId = this["parent_id"].ownString()?.takeIf { it.isNotBlank() },
            role = roleOf(this["role"].ownString(), fragments),
            fragments = fragments,
            insertedAt = this["inserted_at"].asInstant(),
        )
    }

    private fun JsonObject.toRawFragment(): RawFragment? {
        val type = this["type"].ownString()?.takeIf { it.isNotBlank() } ?: return null
        val results = this["results"].asArray().mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val url = item["url"].ownString() ?: return@mapNotNull null
            ExportSearchResult(
                url = url,
                title = item["title"].ownString().orEmpty(),
                snippet = item["snippet"].ownString().orEmpty(),
            )
        }
        val files = this["files"].asArray().mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            ExportAttachment(
                exportPath = item["export_path"].ownString(),
                fileName = item["file_name"].ownString(),
                size = item["file_size"].ownString()?.toLongOrNull(),
                isImage = item["is_image"].ownBoolean() == true,
            )
        }
        return RawFragment(
            type = type,
            content = this["content"].ownString(),
            queries = this["queries"].asArray().mapNotNull { it.ownString()?.takeIf(String::isNotBlank) },
            results = results,
            files = files,
            url = this["url"].ownString(),
            title = this["title"].ownString(),
            snippet = this["snippet"].ownString(),
            pattern = this["pattern"].ownString(),
            status = this["status"].ownString(),
        )
    }

    private fun roleOf(role: String?, fragments: List<RawFragment>): MessageRole? = when (role?.uppercase()) {
        "USER" -> MessageRole.USER
        "ASSISTANT" -> MessageRole.ASSISTANT
        "SYSTEM" -> MessageRole.SYSTEM
        "TOOL" -> MessageRole.TOOL
        else -> when {
            fragments.any { it.type in ASSISTANT_FRAGMENT_TYPES } -> MessageRole.ASSISTANT
            fragments.any { it.type in USER_FRAGMENT_TYPES } -> MessageRole.USER
            else -> null
        }
    }

    private fun String?.toServerToolStatus(): ServerToolStatus = when (this?.uppercase()) {
        "FINISHED" -> ServerToolStatus.COMPLETED
        "FAILED" -> ServerToolStatus.FAILED
        "IN_PROGRESS", "PENDING", "RUNNING" -> ServerToolStatus.IN_PROGRESS
        // 导入的是历史数据，缺状态时按已完成处理，避免在界面上一直转圈
        else -> ServerToolStatus.COMPLETED
    }

    private fun ZipFile.sessionEntryPaths(): List<String> =
        entries().asSequence()
            .filter { !it.isDirectory }
            .map { it.name }
            .filter { name ->
                name.startsWith("$SESSIONS_DIR/") &&
                    name.endsWith(".json") &&
                    !name.removePrefix("$SESSIONS_DIR/").contains('/')
            }
            .toList()

    /** 按 `chat_session_index.json` 的顺序排列会话文件，索引里没有的排在最后。 */
    private fun ZipFile.orderedSessionPaths(paths: List<String>): List<String> {
        val available = paths.toHashSet()
        val ordered = arrayListOf<String>()
        val seen = hashSetOf<String>()
        readSessionIndexIds().forEach { id ->
            val path = "$SESSIONS_DIR/$id.json"
            if (path in available && seen.add(path)) ordered += path
        }
        paths.sorted().forEach { if (seen.add(it)) ordered += it }
        return ordered
    }

    private fun ZipFile.readSessionIndexIds(): List<String> {
        val entry = getEntry(SESSION_INDEX_PATH) ?: return emptyList()
        if (entry.isDirectory || !entry.hasAllowedSize(MAX_JSON_ENTRY_SIZE)) return emptyList()
        val element = runCatching {
            readEntryBytes(entry, MAX_JSON_ENTRY_SIZE)
                .toString(StandardCharsets.UTF_8)
                .let(JsonInstant::parseToJsonElement)
        }.getOrNull()
        return (element as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonObject)?.get("id").ownString()?.takeIf(String::isNotBlank) }
    }

    private fun ZipFile.readEntryBytes(entry: ZipEntry, maxSize: Long): ByteArray {
        require(entry.hasAllowedSize(maxSize)) { "DeepSeek export entry is too large: ${entry.name}" }
        val initialSize = entry.size.coerceAtMost(8192).toInt()
        return getInputStream(entry).use { input ->
            ByteArrayOutputStream(initialSize).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var totalBytes = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    totalBytes += count
                    require(totalBytes <= maxSize) { "DeepSeek export entry is too large: ${entry.name}" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }
    }

    private fun ZipEntry.hasAllowedSize(maxSize: Long): Boolean = size in 0..maxSize

    private fun stableUuid(value: String): Uuid =
        Uuid.parse(UUID.nameUUIDFromBytes(value.toByteArray(StandardCharsets.UTF_8)).toString())

    // ---- JSON 取值小工具（对外层为空、类型不符的情况统一返回 null / 空集合）----
    //
    // 说明：这里统一写成 `JsonElement?` 的扩展，并且只用 `.ownString()` / `.asInstant()` 这类
    // 带自定义名字的取值器。原因是 `JsonElement.asString` 在本项目其他文件里已有同名扩展，
    // 若在这里再定义一个同名但接收者为 `JsonElement?` 的版本，可空接收者会让编译器优先选中
    // 本文件的版本、把可空的 `get(...)` 也吞掉，从而产生难以察觉的类型错乱。

    private fun JsonElement?.ownString(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement?.ownBoolean(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull

    private fun JsonElement?.asArray(): List<JsonElement> = (this as? JsonArray).orEmpty()

    /**
     * 导出里的时间是 ISO-8601 字符串（`...Z` 或带时区偏移）。这里直接折算成 epoch 毫秒，
     * 避免在 `java.time.Instant` 与 `kotlin.time.Instant` 之间来回转换。
     */
    private fun JsonElement?.asInstant(): Long? {
        val raw = ownString() ?: return null
        return runCatching { java.time.OffsetDateTime.parse(raw).toInstant() }
            .recoverCatching { java.time.Instant.parse(raw) }
            .getOrNull()
            ?.toEpochMilli()
    }
}

private data class RawMessage(
    val id: String,
    val parentId: String?,
    val role: MessageRole?,
    val fragments: List<RawFragment>,
    /** 消息时间，epoch 毫秒。统一用 Long 传，避免在 java.time / kotlin.time 两套 Instant 之间反复转换。 */
    val insertedAt: Long?,
)

private data class RawFragment(
    val type: String,
    val content: String?,
    val queries: List<String>,
    val results: List<ExportSearchResult>,
    val files: List<ExportAttachment>,
    val url: String?,
    val title: String?,
    val snippet: String?,
    val pattern: String?,
    val status: String?,
)

private data class ExportSearchResult(val url: String, val title: String, val snippet: String)

private data class ExportAttachment(
    val exportPath: String?,
    val fileName: String?,
    val size: Long?,
    val isImage: Boolean,
)

/** 附件本体，交由调用方落盘（见 `BackupVM.restoreFromDeepSeek`）。 */
data class DeepSeekAttachmentResource(
    val fileName: String,
    val bytes: ByteArray,
    val mimeType: String,
    val isImage: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeepSeekAttachmentResource) return false
        return fileName == other.fileName &&
            mimeType == other.mimeType &&
            isImage == other.isImage &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = fileName.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + isImage.hashCode()
        return result
    }
}

private class ImportStats {
    var reasoningParts = 0
    var searchParts = 0
    var importedAttachments = 0
    var skippedAttachments = 0
    var emptyMessages = 0
    var branchMessages = 0
    var skippedConversations = 0

    fun merge(other: ImportStats) {
        reasoningParts += other.reasoningParts
        searchParts += other.searchParts
        importedAttachments += other.importedAttachments
        skippedAttachments += other.skippedAttachments
        emptyMessages += other.emptyMessages
        branchMessages += other.branchMessages
        skippedConversations += other.skippedConversations
    }
}

private data class ParsedConversation(
    val conversation: Conversation,
    val stats: ImportStats,
)

data class DeepSeekStreamingImportResult(
    val parsedConversations: Int,
    val importedReasoningParts: Int,
    val importedSearchParts: Int,
    val importedAttachmentParts: Int,
    val skippedAttachmentParts: Int,
    val skippedEmptyMessages: Int,
    val branchMessages: Int,
    val skippedConversations: Int,
)

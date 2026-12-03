package me.rerere.rikkahub.data.sync.importer

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid

class DeepSeekImporterTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private var fileCounter = 0

    private fun zip(vararg entries: Pair<String, ByteArray>): File {
        val file = temporaryFolder.newFile("deepseek-${fileCounter++}.zip")
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun entry(name: String, content: String): Pair<String, ByteArray> =
        name to content.encodeToByteArray()

    private fun message(id: Int, parent: Int?, role: String, vararg fragments: String): String {
        val parentJson = parent?.toString() ?: "null"
        return """
            {"id": $id, "parent_id": $parentJson, "role": "$role", "status": "FINISHED",
             "inserted_at": "2026-01-01T00:00:00Z", "fragments": [${fragments.joinToString(", ")}]}
        """.trimIndent()
    }

    private fun session(
        id: String,
        title: String,
        currentId: Int?,
        vararg messages: String,
    ): String {
        val currentJson = currentId?.toString() ?: "null"
        return """
            {"id": "$id", "title": "$title", "pinned": false, "current_message_id": $currentJson,
             "inserted_at": "2026-01-01T00:00:00Z", "updated_at": "2026-01-02T00:00:00Z",
             "messages": [${messages.joinToString(", ")}]}
        """.trimIndent()
    }

    private fun sessionFile(session: String, vararg extra: Pair<String, ByteArray>): Array<Pair<String, ByteArray>> {
        val title = Regex("\"title\": \"([^\"]+)\"").find(session)?.groupValues?.get(1) ?: "session"
        val id = Regex("\"id\": \"([^\"]+)\"").find(session)?.groupValues?.get(1) ?: "session"
        return arrayOf(
            entry("manifest.json", """{"export_format_version":3}"""),
            entry("chat_session_index.json", """[{"id":"$id","title":"$title"}]"""),
            entry("chat_sessions/$id.json", session),
        ) + extra
    }

    private fun request(content: String) = """{"type": "REQUEST", "content": "$content"}"""

    private fun response(content: String) = """{"type": "RESPONSE", "content": "$content"}"""

    private fun textOf(conversation: Conversation): List<String> = conversation.messageNodes.flatMap { node ->
        node.messages.flatMap { message ->
            message.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }
        }
    }

    @Test
    fun `maps fragments onto roles and parts`() = runBlocking {
        val session = session(
            "conv-1",
            "Fragment mapping",
            2,
            message(
                1,
                null,
                "USER",
                """{"type": "REQUEST", "content": "帮我看下这个文件"}""",
                """{"type": "FILE", "files": [{"id": "f1", "file_name": "a.png", "file_size": 2048, "is_image": true, "export_path": "chat_sessions/conv-1_files/f1_image.png"}]}""",
            ),
            message(
                2,
                1,
                "ASSISTANT",
                """{"type": "THINK", "content": "先分析一下"}""",
                """{"type": "TOOL_SEARCH", "queries": ["deepseek 定价"], "results": [{"url": "https://a.com", "title": "A", "snippet": "s"}]}""",
                """{"type": "RESPONSE", "content": "这是回答"}""",
                """{"type": "CONTENT_RISK", "content": "AI generated", "style": "WARNING"}""",
                """{"type": "TEMPLATE_RESPONSE", "content": "搜索服务繁忙"}""",
            ),
        )
        val file = zip(
            *sessionFile(session, entry("chat_sessions/conv-1_files/f1_image.png", "PNG-BYTES")),
        )

        var imported: Conversation? = null
        var savedFileName: String? = null
        val result = DeepSeekImporter.importStreaming(
            file = file,
            assistantId = Uuid.random(),
            saveAttachment = { attachment ->
                savedFileName = attachment.fileName
                "file:///saved/${attachment.fileName}"
            },
            onConversation = { imported = it },
        )

        assertEquals(1, result.parsedConversations)
        assertEquals(1, result.importedReasoningParts)
        assertEquals(1, result.importedSearchParts)
        assertEquals(1, result.importedAttachmentParts)
        assertEquals(0, result.skippedAttachmentParts)

        val conversation = assertNotNull(imported).let { imported!! }
        assertEquals("Fragment mapping", conversation.title)
        assertEquals(2, conversation.messageNodes.size)

        val userMessage = conversation.messageNodes[0].currentMessage
        assertEquals(MessageRole.USER, userMessage.role)
        assertTrue(userMessage.parts.filterIsInstance<UIMessagePart.Text>().any { it.text == "帮我看下这个文件" })
        assertEquals("a.png", savedFileName)
        assertEquals("file:///saved/a.png", userMessage.parts.filterIsInstance<UIMessagePart.Image>().single().url)

        val assistantParts = conversation.messageNodes[1].currentMessage.parts
        assertEquals(MessageRole.ASSISTANT, conversation.messageNodes[1].currentMessage.role)
        // 思考片段排在正文之前
        assertTrue(assistantParts.first() is UIMessagePart.Reasoning)
        assertEquals("先分析一下", (assistantParts.first() as UIMessagePart.Reasoning).reasoning)
        assertTrue(assistantParts.filterIsInstance<UIMessagePart.Text>().any { it.text == "这是回答" })
        assertTrue(assistantParts.filterIsInstance<UIMessagePart.Text>().any { it.text == "搜索服务繁忙" })
        assertTrue(assistantParts.filterIsInstance<UIMessagePart.Notice>().any { it.text == "AI generated" })

        val search = assistantParts.filterIsInstance<UIMessagePart.ServerTool>()
            .first { it.toolName == "search_web" }
        assertEquals(ServerToolStatus.COMPLETED, search.status)
        assertTrue(search.output.toString().contains("https://a.com"))
    }

    @Test
    fun `keeps every turn of a multi turn conversation as its own node`() = runBlocking {
        val session = session(
            "conv-multi",
            "Multi turn",
            6,
            message(1, null, "USER", request("问题一")),
            message(2, 1, "ASSISTANT", response("回答一")),
            message(3, 2, "USER", request("问题二")),
            message(4, 3, "ASSISTANT", response("回答二")),
            message(5, 4, "USER", request("问题三")),
            message(6, 5, "ASSISTANT", response("回答三")),
        )
        val file = zip(*sessionFile(session))

        var imported: Conversation? = null
        DeepSeekImporter.importStreaming(
            file = file,
            assistantId = Uuid.random(),
            onConversation = { imported = it },
        )

        val conversation = assertNotNull(imported).let { imported!! }
        assertEquals(6, conversation.messageNodes.size)
        assertEquals(
            listOf(
                MessageRole.USER,
                MessageRole.ASSISTANT,
                MessageRole.USER,
                MessageRole.ASSISTANT,
                MessageRole.USER,
                MessageRole.ASSISTANT
            ),
            conversation.messageNodes.map { it.currentMessage.role },
        )
        assertEquals(
            listOf("问题一", "回答一", "问题二", "回答二", "问题三", "回答三"),
            conversation.messageNodes.map { (it.currentMessage.parts.single() as UIMessagePart.Text).text },
        )
    }

    @Test
    fun `merges sibling assistant replies as branch alternatives and keeps their subtrees`() = runBlocking {
        // 用户在浏览器里点过「重新生成」：msg4 与 msg5 是同父的两条助手回复，
        // current_message_id 指向 msg5，msg4 后面还接着一段追问（msg6/msg7）。
        val session = session(
            "conv-branch",
            "Branch",
            5,
            message(1, null, "USER", request("问题一")),
            message(2, 1, "ASSISTANT", response("回答一")),
            message(3, 2, "USER", request("追问")),
            message(4, 3, "ASSISTANT", response("旧回复")),
            message(5, 3, "ASSISTANT", response("新回复")),
            message(6, 4, "USER", request("基于旧回复的追问")),
            message(7, 6, "ASSISTANT", response("旧分支回复")),
        )
        val file = zip(*sessionFile(session))

        var imported: Conversation? = null
        val result = DeepSeekImporter.importStreaming(
            file = file,
            assistantId = Uuid.random(),
            onConversation = { imported = it },
        )

        val conversation = assertNotNull(imported).let { imported!! }
        // 问题一 / 回答一 / 追问 / 承载两条回复版本的节点 / 旧回复的后续两条
        assertEquals(6, conversation.messageNodes.size)
        assertEquals(2, result.branchMessages)

        val answer = conversation.messageNodes[3]
        assertEquals(MessageRole.ASSISTANT, answer.currentMessage.role)
        assertEquals(2, answer.messages.size)
        assertEquals("旧回复", (answer.messages[0].parts.single() as UIMessagePart.Text).text)
        assertEquals("新回复", (answer.messages[1].parts.single() as UIMessagePart.Text).text)
        // 默认选中 current_message_id 指向的那条
        assertEquals(1, answer.selectIndex)

        val allTexts = textOf(conversation)
        assertTrue(allTexts.contains("基于旧回复的追问"))
        assertTrue(allTexts.contains("旧分支回复"))
    }

    @Test
    fun `keeps reasked question branches as separate tail nodes`() = runBlocking {
        val session = session(
            "conv-user-branch",
            "User branch",
            2,
            message(1, null, "USER", request("keil的uproject")),
            message(2, 1, "ASSISTANT", response("回答1")),
            message(3, null, "USER", request("uproject.用户名文件干什么的")),
            message(4, 3, "ASSISTANT", response("回答2")),
        )
        val file = zip(*sessionFile(session))

        var imported: Conversation? = null
        DeepSeekImporter.importStreaming(
            file = file,
            assistantId = Uuid.random(),
            onConversation = { imported = it },
        )

        val allTexts = textOf(assertNotNull(imported).let { imported!! })
        assertTrue(allTexts.contains("keil的uproject"))
        assertTrue(allTexts.contains("回答1"))
        // 非主链的重新提问分支也保留下来
        assertTrue(allTexts.contains("uproject.用户名文件干什么的"))
        assertTrue(allTexts.contains("回答2"))
    }

    @Test
    fun `imports non image attachments as documents`() = runBlocking {
        val session = session(
            "conv-file",
            "File",
            1,
            message(
                1,
                null,
                "USER",
                """{"type": "REQUEST", "content": "看这个pdf"}""",
                """{"type": "FILE", "files": [{"file_name": "doc.pdf", "file_size": 1024, "is_image": false, "export_path": "chat_sessions/conv-file_files/f1_doc.pdf"}]}""",
            ),
        )
        val file = zip(*sessionFile(session, entry("chat_sessions/conv-file_files/f1_doc.pdf", "PDF")))

        var imported: Conversation? = null
        val result = DeepSeekImporter.importStreaming(
            file = file,
            assistantId = Uuid.random(),
            saveAttachment = { "file:///saved/${it.fileName}" },
            onConversation = { imported = it },
        )

        assertEquals(1, result.importedAttachmentParts)
        val document = assertNotNull(imported).let { imported!! }
            .messageNodes[0].currentMessage.parts.filterIsInstance<UIMessagePart.Document>().single()
        assertEquals("doc.pdf", document.fileName)
        assertEquals("application/pdf", document.mime)
    }

    @Test
    fun `degrades to a text notice when the attachment entry is missing`() = runBlocking {
        val session = session(
            "conv-missing-file",
            "Missing file",
            1,
            message(
                1,
                null,
                "USER",
                """{"type": "FILE", "files": [{"file_name": "gone.png", "is_image": true, "export_path": "chat_sessions/conv-missing-file_files/nope.png"}]}""",
            ),
        )
        val file = zip(*sessionFile(session))

        var imported: Conversation? = null
        val result = DeepSeekImporter.importStreaming(
            file = file,
            assistantId = Uuid.random(),
            saveAttachment = { "file:///unused" },
            onConversation = { imported = it },
        )

        assertEquals(1, result.skippedAttachmentParts)
        val text = assertNotNull(imported).let { imported!! }
            .messageNodes[0].currentMessage.parts.filterIsInstance<UIMessagePart.Text>().single()
        assertTrue(text.text.contains("[附件] gone.png"))
    }

    @Test
    fun `falls back to the last leaf when current message id is absent`() = runBlocking {
        val session = session(
            "conv-nocur",
            "No current",
            null,
            message(1, null, "USER", request("问题")),
            message(2, 1, "ASSISTANT", response("回答")),
        )
        val file = zip(*sessionFile(session))

        var imported: Conversation? = null
        DeepSeekImporter.importStreaming(
            file = file,
            assistantId = Uuid.random(),
            onConversation = { imported = it },
        )

        val conversation = assertNotNull(imported).let { imported!! }
        assertEquals(listOf("问题", "回答"), textOf(conversation))
    }

    @Test
    fun `skips conversations that already exist`() = runBlocking {
        val session = session("dup", "Dup", 1, message(1, null, "USER", request("hi")))
        val file = zip(*sessionFile(session))

        var importedAny = false
        val result = DeepSeekImporter.importStreaming(
            file = file,
            assistantId = Uuid.random(),
            shouldImportConversation = { false },
            onConversation = { importedAny = true },
        )

        assertEquals(false, importedAny)
        assertEquals(0, result.parsedConversations)
        // 被 shouldImportConversation 拦下的会话既不算导入也不算解析失败
        assertEquals(0, result.skippedConversations)
    }

    @Test
    fun `fails when the sessions directory is missing`() {
        val file = zip(
            entry("manifest.json", """{"export_format_version":3}"""),
            entry("conversations.json", "[]"),
        )
        val result = runCatching {
            runBlocking {
                DeepSeekImporter.importStreaming(
                    file = file,
                    assistantId = Uuid.random(),
                    onConversation = {},
                )
            }
        }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("chat_sessions") == true)
    }

    @Test
    fun `skips unusable sessions without failing the import`() = runBlocking {
        val file = zip(
            entry("manifest.json", """{"export_format_version":3}"""),
            entry("chat_session_index.json", """[{"id":"empty"}]"""),
            entry("chat_sessions/empty.json", """{"id": "empty", "title": "Empty", "messages": []}"""),
        )

        val result = DeepSeekImporter.importStreaming(
            file = file,
            assistantId = Uuid.random(),
            onConversation = { error("should not import") },
        )

        assertEquals(0, result.parsedConversations)
        assertEquals(1, result.skippedConversations)
    }
}

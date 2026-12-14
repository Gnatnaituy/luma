package app.luma.android.feature.transfer

import app.luma.android.core.json.JsonCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 系统分享解析纯逻辑测试（ACTION_SEND / ACTION_SEND_MULTIPLE）：
 * 文本/主题/文件 URI 解析与去重、ClipData 兜底、空内容拒绝、MIME 选择、
 * 文件名兜底、待发送状态序列化（Activity 重建恢复用）。
 */
class SharePayloadTest {

    private fun parseSend(
        text: String? = null,
        subject: String? = null,
        streams: List<String> = emptyList(),
        clipUris: List<String> = emptyList(),
        clipText: String? = null,
        mime: String? = null,
        action: String? = ShareIntentParser.ACTION_SEND,
    ): SharePayload? = ShareIntentParser.parse(
        action = action,
        mimeType = mime,
        text = text,
        subject = subject,
        streamUris = streams,
        clipUris = clipUris,
        clipText = clipText,
    )

    @Test
    fun textShareKeepsTextAndNormalizesGenericMime() {
        val payload = requireNotNull(parseSend(text = "你好\nLuma", mime = "*/*"))
        assertEquals("你好\nLuma", payload.text)
        assertNull(payload.subject)
        assertTrue(payload.streamUris.isEmpty())
        assertNull("通配 MIME 视为未指定", payload.mimeType)
        assertEquals("你好\nLuma", payload.composedText())
        assertEquals(1, payload.itemCount)
        assertFalse(payload.isEmpty)
    }

    @Test
    fun subjectIsRespectedAsHeadingAndAlsoWorksAlone() {
        val both = requireNotNull(parseSend(text = "https://example.com/a", subject = "  页面标题  "))
        assertEquals("页面标题", both.subject)
        assertEquals("页面标题\n\nhttps://example.com/a", both.composedText())
        assertEquals(1, both.itemCount)

        // 部分 App 只填 EXTRA_SUBJECT：仍应可发送，不丢内容。
        val subjectOnly = requireNotNull(parseSend(subject = "只有标题"))
        assertNull(subjectOnly.text)
        assertEquals("只有标题", subjectOnly.composedText())
        assertEquals(1, subjectOnly.itemCount)

        // 文本空白时主题优先；空白文本不保留。
        val blankText = requireNotNull(parseSend(text = "   ", subject = "标题"))
        assertNull(blankText.text)
        assertEquals("标题", blankText.composedText())
    }

    @Test
    fun sendMultipleFilesPreserveOrderAndDedupeWithClipData() {
        val payload = requireNotNull(
            parseSend(
                action = ShareIntentParser.ACTION_SEND_MULTIPLE,
                mime = "image/*",
                streams = listOf(
                    "content://media/external/images/media/1",
                    "content://media/external/images/media/2",
                    "content://media/external/images/media/1", // 重复
                    "   ",
                ),
                clipUris = listOf(
                    "content://media/external/images/media/2", // 与 EXTRA_STREAM 重复
                    "content://media/external/images/media/3",
                ),
            ),
        )
        assertEquals(
            listOf(
                "content://media/external/images/media/1",
                "content://media/external/images/media/2",
                "content://media/external/images/media/3",
            ),
            payload.streamUris,
        )
        assertEquals("image/*", payload.mimeType)
        assertEquals(3, payload.itemCount)
        assertNull(payload.composedText())
    }

    @Test
    fun clipDataTextIsFallbackWhenExtraTextMissingOrBlank() {
        val fromClip = requireNotNull(parseSend(text = null, clipText = "clip 文本"))
        assertEquals("clip 文本", fromClip.text)
        assertEquals("clip 文本", fromClip.composedText())

        val blankExtra = requireNotNull(parseSend(text = "  ", clipText = "clip 文本"))
        assertEquals("clip 文本", blankExtra.text)

        val extraWins = requireNotNull(parseSend(text = "extra 文本", clipText = "clip 文本"))
        assertEquals("extra 文本", extraWins.text)
    }

    @Test
    fun textAndFilesCombineIntoSingleShare() {
        val payload = requireNotNull(
            parseSend(
                action = ShareIntentParser.ACTION_SEND_MULTIPLE,
                text = "说明文字",
                subject = "主题",
                streams = listOf("content://provider/doc/1"),
                mime = "application/pdf",
            ),
        )
        assertEquals("主题\n\n说明文字", payload.composedText())
        assertEquals(listOf("content://provider/doc/1"), payload.streamUris)
        assertEquals(2, payload.itemCount)
        assertFalse(payload.isEmpty)
    }

    @Test
    fun emptyOrNonShareIntentsAreRejected() {
        assertNull("非分享 action", parseSend(text = "x", action = "android.intent.action.VIEW"))
        assertNull("VIEW 即使带内容也不接收", parseSend(text = "x", action = null))
        assertNull(parseSend())
        assertNull(parseSend(text = "   ", subject = "  ", streams = listOf(" "), clipUris = emptyList()))
        assertNull(parseSend(action = ShareIntentParser.ACTION_SEND_MULTIPLE))
    }

    @Test
    fun resolveMimePrefersConcreteTypesThenExtension() {
        // Resolver 的具体类型最可信，即使 Intent 只给 */*。
        assertEquals(
            "image/png",
            ShareIntentParser.resolveMime(shareMimeType = null, resolverMime = "image/png", name = "a.bin"),
        )
        // 分享 Intent 的具体类型作为次选。
        assertEquals(
            "application/pdf",
            ShareIntentParser.resolveMime(shareMimeType = "application/pdf", resolverMime = null, name = "a.bin"),
        )
        // 通配 MIME 被忽略，回退扩展名猜测。
        assertEquals(
            "image/jpeg",
            ShareIntentParser.resolveMime(shareMimeType = "*/*", resolverMime = "*/*", name = "photo.jpg"),
        )
        // 扩展名未知 → octet-stream。
        assertEquals(
            "application/octet-stream",
            ShareIntentParser.resolveMime(shareMimeType = " ", resolverMime = null, name = "data.unknown"),
        )
    }

    @Test
    fun fallbackNameUsesLastPathSegmentAndSanitizes() {
        assertEquals("photo.jpg", ShareIntentParser.fallbackName("content://provider/docs/photo.jpg"))
        assertEquals("file.txt", ShareIntentParser.fallbackName("content://provider/docs/file.txt?token=1#frag"))
        assertEquals("a-b", ShareIntentParser.fallbackName("content://provider/a:b"))
        assertEquals("shared-file", ShareIntentParser.fallbackName("content://provider/"))
        assertEquals("shared-file", ShareIntentParser.fallbackName(""))
    }

    @Test
    fun pendingShareRoundTripsThroughJsonForActivityStateRestore() {
        val pending = PendingShare(
            id = "share-1",
            payload = SharePayload(
                text = "第一行\n第二行",
                subject = "标题",
                streamUris = listOf("content://a/1", "content://a/2"),
                mimeType = "image/png",
            ),
        )
        val json = JsonCodec.json.encodeToString(PendingShare.serializer(), pending)
        val decoded = JsonCodec.json.decodeFromString(PendingShare.serializer(), json)
        assertEquals(pending, decoded)
        assertEquals(3, decoded.payload.itemCount)
    }
}

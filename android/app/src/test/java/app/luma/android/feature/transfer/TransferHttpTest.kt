package app.luma.android.feature.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手写 HTTP/1.1 子集解析测试（纯函数，不开网络端口）：
 * 请求行 + 头 + Content-Length body、查询串解码（%XX 与 +）、上限与残缺路径。
 */
class TransferHttpTest {

    private fun requestBytes(
        requestLine: String,
        headers: List<String> = listOf("Content-Length: 5"),
        body: String = "hello",
    ): ByteArray =
        (listOf(requestLine) + headers + listOf("", "")).joinToString("\r\n")
            .toByteArray(Charsets.UTF_8) + body.toByteArray(Charsets.UTF_8)

    @Test
    fun parsesRequestLineHeadersAndBody() {
        val data = requestBytes(
            "POST /v1/transfer/announce HTTP/1.1",
            listOf("Host: 192.168.1.5:45678", "Content-Length: 5", "Authorization: Luma tok-123"),
        )

        val outcome = TransferHttp.parse(data)
        assertTrue(outcome is TransferHttp.ParseOutcome.Parsed)
        val request = (outcome as TransferHttp.ParseOutcome.Parsed).request

        assertEquals("POST", request.method)
        assertEquals("/v1/transfer/announce", request.target)
        assertEquals("/v1/transfer/announce", request.path)
        assertEquals("hello", request.body.decodeToString())
        assertEquals("tok-123", request.authorizationToken)
        // 头名统一小写。
        assertEquals("5", request.headers["content-length"])
        assertEquals("192.168.1.5:45678", request.headers["host"])
    }

    @Test
    fun parsesTargetWithQueryAndDecodesIt() {
        val data = requestBytes(
            "POST /v1/transfer/chunk?sid=abc%20def&seq=3&note=a+b&empty=&flag HTTP/1.1",
            body = "{}",
            headers = listOf("Content-Length: 2"),
        )

        val request = (TransferHttp.parse(data) as TransferHttp.ParseOutcome.Parsed).request
        assertEquals("/v1/transfer/chunk", request.path)
        assertEquals("/v1/transfer/chunk?sid=abc%20def&seq=3&note=a+b&empty=&flag", request.target)
        assertEquals("abc def", request.query["sid"])
        assertEquals("3", request.query["seq"])
        assertEquals("a b", request.query["note"])
        assertEquals("", request.query["empty"])
        assertEquals("", request.query["flag"])
    }

    @Test
    fun duplicateQueryKeysKeepTheFirstValue() {
        val data = requestBytes("POST /v1/transfer/chunk?sid=one&sid=two HTTP/1.1", body = "{}", headers = listOf("Content-Length: 2"))
        val request = (TransferHttp.parse(data) as TransferHttp.ParseOutcome.Parsed).request
        assertEquals("one", request.query["sid"])
    }

    @Test
    fun authorizationTokenRequiresLumaScheme() {
        fun token(header: String): String? {
            val data = requestBytes("POST /v1/transfer/announce HTTP/1.1", listOf(header, "Content-Length: 5"))
            return (TransferHttp.parse(data) as TransferHttp.ParseOutcome.Parsed).request.authorizationToken
        }

        assertEquals("tok", token("Authorization: Luma tok"))
        assertEquals("tok", token("authorization: luma tok"))
        assertEquals("tok  spaced", token("Authorization: Luma   tok  spaced  "))
        assertNull(token("Authorization: Bearer tok"))
        assertNull(token("Authorization: Lumatok"))
        assertNull(token("X-Other: Luma tok"))
    }

    @Test
    fun incompleteWhenHeaderOrBodyHasNotArrived() {
        assertTrue(
            TransferHttp.parse("POST /v1/transfer/announce HTTP/1.1\r\nContent-Length: 5".toByteArray())
                is TransferHttp.ParseOutcome.Incomplete
        )
        val partial = requestBytes("POST /v1/transfer/announce HTTP/1.1", body = "hel")
        assertTrue(TransferHttp.parse(partial) is TransferHttp.ParseOutcome.Incomplete)
        assertTrue(TransferHttp.parse(ByteArray(0)) is TransferHttp.ParseOutcome.Incomplete)
    }

    @Test
    fun bytesBeyondContentLengthAreIgnored() {
        val data = requestBytes("POST /v1/transfer/announce HTTP/1.1", body = "helloZZZZ-extra-bytes")
        val request = (TransferHttp.parse(data) as TransferHttp.ParseOutcome.Parsed).request
        assertEquals("hello", request.body.decodeToString())
    }

    @Test
    fun lengthSliceLimitsParsing() {
        val full = requestBytes("POST /v1/transfer/announce HTTP/1.1")
        // 只看前一半：按 Incomplete 处理（socket 分帧到达）。
        val half = TransferHttp.parse(full, full.size / 2)
        assertTrue(half is TransferHttp.ParseOutcome.Incomplete)
    }

    @Test
    fun tooLargeWhenContentLengthExceedsLimit() {
        val data = requestBytes(
            "POST /v1/transfer/chunk?sid=s&seq=0 HTTP/1.1",
            listOf("Content-Length: ${TransferHttp.MAXIMUM_BODY_BYTES + 1}"),
            body = "x",
        )
        assertTrue(TransferHttp.parse(data) is TransferHttp.ParseOutcome.TooLarge)
    }

    @Test
    fun tooLargeWhenHeaderNeverEnds() {
        val data = ByteArray(TransferHttp.MAXIMUM_HEADER_BYTES + 1) { 'a'.code.toByte() }
        assertTrue(TransferHttp.parse(data) is TransferHttp.ParseOutcome.TooLarge)
    }

    @Test
    fun malformedOnBrokenRequestLine() {
        for (line in listOf("GARBAGE", " ", "POST")) {
            val data = requestBytes(line)
            assertTrue("应拒绝请求行：$line", TransferHttp.parse(data) is TransferHttp.ParseOutcome.Malformed)
        }
    }

    @Test
    fun percentDecodeHandlesInvalidEscapes() {
        assertEquals("%zz", TransferHttp.percentDecode("%zz"))
        assertEquals("a b", TransferHttp.percentDecode("a%20b"))
        // UTF-8 多字节序列。
        assertEquals("照片", TransferHttp.percentDecode("%E7%85%A7%E7%89%87"))
        // 尾部残缺转义按字面保留。
        assertEquals("a%2", TransferHttp.percentDecode("a%2"))
    }

    @Test
    fun responseBytesHasWireFormat() {
        val body = """{"ok":true}""".toByteArray()
        val bytes = TransferHttp.responseBytes(200, body)
        val text = bytes.decodeToString()

        assertTrue(text.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(text.contains("Content-Type: application/json\r\n"))
        assertTrue(text.contains("Content-Length: ${body.size}\r\n"))
        assertTrue(text.contains("Connection: close\r\n"))
        assertTrue(text.endsWith("\r\n\r\n{\"ok\":true}"))
        assertEquals("Bad Request", TransferHttp.reasonPhrase(400))
        assertEquals("Gone", TransferHttp.reasonPhrase(410))
        assertEquals("Payload Too Large", TransferHttp.reasonPhrase(413))
    }
}

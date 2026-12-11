package app.luma.android.feature.transfer

import java.io.ByteArrayOutputStream

// MARK: - 请求形态

/**
 * 手写 HTTP/1.1 子集解析出的最小请求（语义同 Mac 端 `SyncHTTPRequest`）：
 * 请求行 + 头 + Content-Length 定长 body，`Connection: close`，不支持 keep-alive。
 */
class TransferHttpRequest(
    val method: String,
    /** 原始请求目标（路径含查询串）——AEAD 的 AAD（传输协议 §2）。 */
    val target: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
) {
    /** `Authorization: Luma <token>` → token；其它 scheme 返回 null。 */
    val authorizationToken: String?
        get() = headers["authorization"]
            ?.takeIf { it.lowercase().startsWith(AUTH_PREFIX) }
            ?.substring(AUTH_PREFIX.length)
            ?.trim()

    companion object {
        private const val AUTH_PREFIX = "luma "
    }
}

// MARK: - 解析器（纯函数，JVM 可测）

/**
 * HTTP/1.1 子集解析器：解析出 method/target/path/query/headers/body。
 *
 * - 头没到齐 / body 不足 Content-Length → [ParseOutcome.Incomplete]（继续收）；
 * - Content-Length 超上限或头超上限 → [ParseOutcome.TooLarge]（回 413）；
 * - 头非 UTF-8 / 请求行残缺 → [ParseOutcome.Malformed]（回 400）；
 * - 查询串解码：`%XX` 解码、`+` → 空格（仅值）、重复键首个生效（同 Mac `parseRequest`）。
 */
object TransferHttp {

    const val MAXIMUM_HEADER_BYTES = 64 * 1024
    const val MAXIMUM_BODY_BYTES = 8 * 1024 * 1024

    sealed interface ParseOutcome {
        data class Parsed(val request: TransferHttpRequest) : ParseOutcome
        data object Incomplete : ParseOutcome
        data object TooLarge : ParseOutcome
        data object Malformed : ParseOutcome
    }

    /** 解析 `data[0, length)` 内的一条请求。 */
    fun parse(
        data: ByteArray,
        length: Int = data.size,
        maxHeaderBytes: Int = MAXIMUM_HEADER_BYTES,
        maxBodyBytes: Int = MAXIMUM_BODY_BYTES,
    ): ParseOutcome {
        val headerEnd = indexOfHeaderEnd(data, length)
            ?: return if (length > maxHeaderBytes) ParseOutcome.TooLarge else ParseOutcome.Incomplete

        val headerText = runCatching { String(data, 0, headerEnd, Charsets.UTF_8) }
            .getOrElse { return ParseOutcome.Malformed }
        val lines = headerText.split("\r\n")
        val requestLine = lines.firstOrNull() ?: return ParseOutcome.Malformed
        val parts = requestLine.split(" ")
        if (parts.size < 2 || parts[0].isEmpty() || parts[1].isEmpty()) return ParseOutcome.Malformed
        val method = parts[0].uppercase()
        val target = parts[1]
        val path = target.substringBefore('?')

        val headers = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            headers[name] = value
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        if (contentLength < 0 || contentLength > maxBodyBytes) return ParseOutcome.TooLarge
        val bodyStart = headerEnd + 4
        if (length - bodyStart < contentLength) return ParseOutcome.Incomplete
        val body = data.copyOfRange(bodyStart, bodyStart + contentLength)
        return ParseOutcome.Parsed(
            TransferHttpRequest(method, target, path, parseQuery(target), headers, body)
        )
    }

    /** 查询串解析（传输协议的 sid/seq 在这里；重复键首个生效）。 */
    fun parseQuery(target: String): Map<String, String> {
        val question = target.indexOf('?')
        if (question < 0 || question == target.length - 1) return emptyMap()
        val query = LinkedHashMap<String, String>()
        for (pair in target.substring(question + 1).split('&')) {
            if (pair.isEmpty()) continue
            val equals = pair.indexOf('=')
            val rawKey = if (equals >= 0) pair.substring(0, equals) else pair
            val rawValue = if (equals >= 0) pair.substring(equals + 1) else ""
            val key = percentDecode(rawKey)
            val value = percentDecode(rawValue.replace('+', ' '))
            if (!query.containsKey(key)) query[key] = value
        }
        return query
    }

    /** 手工 %XX 解码（不引入 Android Uri，保持 JVM 可测）。 */
    fun percentDecode(raw: String): String {
        if (!raw.contains('%')) return raw
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val value = raw.substring(i + 1, i + 3).toIntOrNull(16)
                if (value != null) {
                    out.write(value)
                    i += 3
                    continue
                }
            }
            out.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return out.toString("UTF-8")
    }

    /** 响应字节（`Connection: close`，body 由调用方给出）。 */
    fun responseBytes(status: Int, body: ByteArray): ByteArray {
        val head = "HTTP/1.1 $status ${reasonPhrase(status)}\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        return head.toByteArray(Charsets.UTF_8) + body
    }

    fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        410 -> "Gone"
        413 -> "Payload Too Large"
        500 -> "Internal Server Error"
        else -> "Error"
    }

    /** `\r\n\r\n` 的字节偏移（头区末尾）；找不到返回 null。 */
    private fun indexOfHeaderEnd(data: ByteArray, length: Int): Int? {
        var i = 0
        while (i + 3 < length) {
            if (data[i] == CR && data[i + 1] == LF && data[i + 2] == CR && data[i + 3] == LF) return i
            i++
        }
        return null
    }

    private const val CR: Byte = 0x0d
    private const val LF: Byte = 0x0a
}

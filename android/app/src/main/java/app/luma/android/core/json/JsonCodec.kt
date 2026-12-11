package app.luma.android.core.json

import kotlinx.serialization.json.Json

/**
 * 全工程共享的 JSON 编解码器（契约 §3.2）。
 *
 * - ignoreUnknownKeys：协议 §4「不认识的字段保留忽略」；
 * - encodeDefaults：信封默认字段（protocol=1 等）始终写出；
 * - isLenient：宽松解析。
 */
object JsonCodec {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }
}

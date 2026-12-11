package app.luma.android.feature.twofactor

/**
 * Base32 编解码（RFC 4648），逐行移植 Mac 端 `Base32`：
 *
 * - [normalized]：大写并去掉空格、连字符与填充，便于比较与保存；
 * - [decode]：容忍小写、空格、连字符与填充，遇到字母表外字符返回 null。
 */
object Base32 {

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /** 归一化密钥：大写并去掉空白、连字符与填充。 */
    fun normalized(text: String): String = buildString {
        for (character in text.uppercase()) {
            if (!character.isWhitespace() && character != '-' && character != '=') {
                append(character)
            }
        }
    }

    /** 解码 Base32；空串与非法字符返回 null。 */
    fun decode(text: String): ByteArray? {
        var buffer = 0
        var bits = 0
        var outputIndex = 0
        var seenAny = false
        val normalizedText = normalized(text)
        val output = ByteArray(normalizedText.length * 5 / 8)

        for (character in normalizedText) {
            val value = ALPHABET.indexOf(character)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                output[outputIndex++] = ((buffer shr bits) and 0xFF).toByte()
                buffer = buffer and ((1 shl bits) - 1)
                seenAny = true
            }
        }
        return if (seenAny) output.copyOf(outputIndex) else null
    }
}

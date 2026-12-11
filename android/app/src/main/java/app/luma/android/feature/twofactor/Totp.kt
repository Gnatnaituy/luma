package app.luma.android.feature.twofactor

import kotlinx.serialization.Serializable
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max

/**
 * TOTP 算法（协议 §5：`sha1`/`sha256`/`sha512`）。
 *
 * 枚举名即同步 payload 与磁盘 JSON 里的取值；未知取值按规范默认 SHA-1 处理
 * （`SHA-1`、`sha_1` 同样识别），与 Mac 端 `TOTPAlgorithm.named` 一致。
 */
@Serializable
enum class TOTPAlgorithm {
    sha1,
    sha256,
    sha512;

    /** 展示名：`SHA1`/`SHA256`/`SHA512`（与 Mac `rawValue.uppercased()` 一致）。 */
    val title: String
        get() = name.uppercase()

    /** javax.crypto 的 HMAC 算法名。 */
    internal val hmacName: String
        get() = when (this) {
            sha1 -> "HmacSHA1"
            sha256 -> "HmacSHA256"
            sha512 -> "HmacSHA512"
        }

    companion object {
        /** otpauth 链接里的算法名；未知取值回落 SHA-1。 */
        fun named(raw: String?): TOTPAlgorithm {
            if (raw == null) return sha1
            val normalized = raw
                .lowercase()
                .replace("-", "")
                .replace("_", "")
            return entries.firstOrNull { it.name == normalized } ?: sha1
        }
    }
}

/**
 * RFC 4226 / RFC 6238 验证码生成，逐行移植 Mac 端 `TOTPGenerator`。
 *
 * - HMAC 用 `javax.crypto.Mac`（SHA-1/256/512）；
 * - 位数 4–10、周期 1–600 秒；
 * - HOTP 动态截断照抄 RFC 4226（offset/0x7F/modulus）。
 */
object TotpGenerator {

    /** 密钥长度下限（80 位）：再短的密钥几乎都是输入错误。 */
    const val MINIMUM_SECRET_BYTES = 10
    val ALLOWED_DIGITS = 4..10
    val ALLOWED_PERIODS = 1..600

    /** 当前时间落在第几个周期（RFC 6238 counter）。 */
    fun counter(atEpochSeconds: Double, period: Int): ULong {
        val interval = max(0.0, atEpochSeconds)
        return (interval / max(1, period).toDouble()).toULong()
    }

    /** RFC 4226 的 HMAC 截断。 */
    fun hotp(secret: ByteArray, counter: ULong, algorithm: TOTPAlgorithm, digits: Int): String {
        val value = counter.toLong()
        val message = ByteArray(8) { index -> (value shr ((7 - index) * 8)).toByte() }

        val mac = Mac.getInstance(algorithm.hmacName)
        mac.init(SecretKeySpec(secret, algorithm.hmacName))
        val digest = mac.doFinal(message)

        val bytes = digest
        val offset = (bytes[bytes.size - 1].toInt() and 0x0F)
        val truncated = ((bytes[offset].toInt() and 0x7F) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

        val count = digits.coerceIn(ALLOWED_DIGITS.first, ALLOWED_DIGITS.last)
        // Mac 端用 UInt32 做模数，10 位会溢出；这里用 Long，10 位验证码同样可用。
        var modulus = 1L
        repeat(count) { modulus *= 10 }
        return (truncated.toLong() % modulus).toString().padStart(count, '0')
    }

    /** RFC 6238 的 TOTP。 */
    fun code(
        secret: ByteArray,
        algorithm: TOTPAlgorithm,
        digits: Int,
        period: Int,
        atEpochSeconds: Double,
    ): String = hotp(secret, counter(atEpochSeconds, period), algorithm, digits)

    /** 当前周期还剩几秒。 */
    fun remainingSeconds(period: Int, atEpochSeconds: Double): Int {
        val length = max(1, period)
        val elapsed = max(0.0, atEpochSeconds).toLong()
        return length - ((elapsed % length).toInt())
    }

    /** 当前周期已经走完的比例，用于倒计时环。 */
    fun progress(period: Int, atEpochSeconds: Double): Double {
        val length = max(1, period)
        return (length - remainingSeconds(period, atEpochSeconds)) / length.toDouble()
    }

    /** 六位验证码按 `123 456` 分组，八位按 `1234 5678` 分组，便于核对。 */
    fun grouped(code: String): String {
        if (code.length <= 4) return code
        val middle = code.length / 2
        return code.substring(0, middle) + " " + code.substring(middle)
    }

    /** 隐藏状态下的占位符：保留分组空格，宽度与真实验证码一致，切换时不跳动。 */
    fun masked(code: String): String =
        grouped(code).map { if (it.isDigit()) '•' else it }.joinToString("")

    /** 按当前显示模式输出验证码。 */
    fun display(code: String, hidden: Boolean): String =
        if (hidden) masked(code) else grouped(code)
}

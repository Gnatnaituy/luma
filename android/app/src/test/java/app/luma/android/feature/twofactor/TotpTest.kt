package app.luma.android.feature.twofactor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RFC 4226 / RFC 6238 官方向量 + 展示辅助（照抄 Mac 端 TwoFactorTests 的分支）。
 */
class TotpTest {

    // ---- RFC 4226 / RFC 6238 ----

    @Test
    fun hotpMatchesRfc4226Vectors() {
        // RFC 4226 附录 D：密钥为 ASCII "12345678901234567890"，6 位验证码。
        val secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        val expected = listOf(
            "755224", "287082", "359152", "969429", "338314",
            "254676", "287922", "162583", "399871", "520489",
        )
        for ((counter, code) in expected.withIndex()) {
            assertEquals(
                "HOTP counter $counter is $code",
                code,
                TotpGenerator.hotp(secret, counter.toULong(), TOTPAlgorithm.sha1, digits = 6),
            )
        }
    }

    @Test
    fun totpMatchesRfc6238Vectors() {
        // RFC 6238 附录 B：同一时间点上三种算法的 8 位验证码。
        val sha1Secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        val sha256Secret = "12345678901234567890123456789012".toByteArray(Charsets.US_ASCII)
        val sha512Secret =
            "1234567890123456789012345678901234567890123456789012345678901234".toByteArray(Charsets.US_ASCII)

        val vectors = listOf(
            Vector(59.0, "94287082", "46119246", "90693936"),
            Vector(1_111_111_109.0, "07081804", "68084774", "25091201"),
            Vector(1_111_111_111.0, "14050471", "67062674", "99943326"),
            Vector(1_234_567_890.0, "89005924", "91819424", "93441116"),
            Vector(2_000_000_000.0, "69279037", "90698825", "38618901"),
            Vector(20_000_000_000.0, "65353130", "77737706", "47863826"),
        )

        for (vector in vectors) {
            assertEquals(
                "SHA-1 code at ${vector.time}",
                vector.sha1,
                TotpGenerator.code(sha1Secret, TOTPAlgorithm.sha1, digits = 8, period = 30, atEpochSeconds = vector.time),
            )
            assertEquals(
                "SHA-256 code at ${vector.time}",
                vector.sha256,
                TotpGenerator.code(sha256Secret, TOTPAlgorithm.sha256, digits = 8, period = 30, atEpochSeconds = vector.time),
            )
            assertEquals(
                "SHA-512 code at ${vector.time}",
                vector.sha512,
                TotpGenerator.code(sha512Secret, TOTPAlgorithm.sha512, digits = 8, period = 30, atEpochSeconds = vector.time),
            )
        }
    }

    @Test
    fun counterPeriodAndCountdown() {
        val secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        val start = 1_111_111_100.0

        assertEquals(37_037_036L, TotpGenerator.counter(start, period = 30).toLong())
        assertEquals(10, TotpGenerator.remainingSeconds(period = 30, atEpochSeconds = start))
        assertEquals(2.0 / 3.0, TotpGenerator.progress(period = 30, atEpochSeconds = start), 1e-9)

        // 同一个周期内验证码不变，跨周期后改变。
        val withinPeriod = start + 9
        assertEquals(
            TotpGenerator.code(secret, TOTPAlgorithm.sha1, 6, 30, start),
            TotpGenerator.code(secret, TOTPAlgorithm.sha1, 6, 30, withinPeriod),
        )
        assertNotEquals(
            TotpGenerator.code(secret, TOTPAlgorithm.sha1, 6, 30, start),
            TotpGenerator.code(secret, TOTPAlgorithm.sha1, 6, 30, start + 30),
        )
        assertEquals(30, TotpGenerator.remainingSeconds(period = 30, atEpochSeconds = start + 10))

        assertEquals("123 456", TotpGenerator.grouped("123456"))
        assertEquals("1234 5678", TotpGenerator.grouped("12345678"))
        assertEquals("1234", TotpGenerator.grouped("1234"))
        assertEquals("123 4567", TotpGenerator.grouped("1234567"))
    }

    @Test
    fun negativeTimeClampsToZero() {
        assertEquals(0UL, TotpGenerator.counter(atEpochSeconds = -5.0, period = 30))
        assertEquals(30, TotpGenerator.remainingSeconds(period = 30, atEpochSeconds = -5.0))
    }

    // ---- 位数钳制 ----

    @Test
    fun digitsAreClampedToAllowedRange() {
        val secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        assertEquals(4, TotpGenerator.hotp(secret, 0UL, TOTPAlgorithm.sha1, digits = 3).length)
        assertEquals(10, TotpGenerator.hotp(secret, 0UL, TOTPAlgorithm.sha1, digits = 99).length)
    }

    @Test
    fun tenDigitCodesDoNotOverflow() {
        // Mac 端用 UInt32 做模数会在 10 位时溢出；这里用 Long，直接可算。
        val secret = "12345678901234567890".toByteArray(Charsets.US_ASCII)
        val ten = TotpGenerator.hotp(secret, 0UL, TOTPAlgorithm.sha1, digits = 10)
        val six = TotpGenerator.hotp(secret, 0UL, TOTPAlgorithm.sha1, digits = 6)
        assertEquals(10, ten.length)
        assertTrue(ten.all { it.isDigit() })
        assertEquals(six.toLong(), ten.toLong() % 1_000_000L)
    }

    // ---- 算法名 ----

    @Test
    fun algorithmNamesTolerateSeparatorsAndFallback() {
        assertEquals(TOTPAlgorithm.sha256, TOTPAlgorithm.named("SHA-256"))
        assertEquals(TOTPAlgorithm.sha1, TOTPAlgorithm.named(null))
        assertEquals(TOTPAlgorithm.sha1, TOTPAlgorithm.named("SHA-1"))
        assertEquals(TOTPAlgorithm.sha512, TOTPAlgorithm.named("sha512"))
        assertEquals(TOTPAlgorithm.sha1, TOTPAlgorithm.named("sha_1"))
        assertEquals(TOTPAlgorithm.sha1, TOTPAlgorithm.named("md5"))
        assertEquals("SHA1", TOTPAlgorithm.sha1.title)
        assertEquals("SHA256", TOTPAlgorithm.sha256.title)
    }

    // ---- 验证码显示与隐藏 ----

    @Test
    fun codeMasking() {
        assertEquals("••• •••", TotpGenerator.masked("123456"))
        assertEquals("•••• ••••", TotpGenerator.masked("12345678"))
        assertEquals("••• ••••", TotpGenerator.masked("1234567"))
        assertEquals("", TotpGenerator.masked(""))
        assertEquals("123 456", TotpGenerator.display("123456", hidden = false))
        assertEquals("••• •••", TotpGenerator.display("123456", hidden = true))
        assertEquals(
            "the placeholder keeps the same width so rows do not jump",
            TotpGenerator.display("123456", hidden = false).length,
            TotpGenerator.display("123456", hidden = true).length,
        )
    }

    private data class Vector(val time: Double, val sha1: String, val sha256: String, val sha512: String)
}

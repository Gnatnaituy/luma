package app.luma.android.feature.twofactor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Base32（RFC 4648）测试向量与容错输入，照抄 Mac 端 TwoFactorTests.base32Decoding。
 */
class Base32Test {

    @Test
    fun rfc4648Vectors() {
        assertArrayEquals("f".toByteArray(Charsets.UTF_8), Base32.decode("MY======"))
        assertArrayEquals("foo".toByteArray(Charsets.UTF_8), Base32.decode("MZXW6==="))
        assertArrayEquals("foobar".toByteArray(Charsets.UTF_8), Base32.decode("MZXW6YTBOI======"))
    }

    @Test
    fun tolerantInputs() {
        // 小写、空格与连字符都能容忍。
        assertArrayEquals("foobar".toByteArray(Charsets.UTF_8), Base32.decode("mzxw 6ytb-oi"))
        // 缺失填充同样可解。
        assertArrayEquals("foobar".toByteArray(Charsets.UTF_8), Base32.decode("MZXW6YTBOI"))
        // 归一化：大写并去掉空格、连字符与填充。
        assertEquals("JBSWY3DPEHPK3PXP", Base32.normalized("jbsw-y3dp ehpk3pxp="))
        assertEquals("GEZDGNBVGY3TQOJQ", Base32.normalized("gezd gnbv-gy3tqojq"))
    }

    @Test
    fun invalidInputsAreRejected() {
        assertNull("字母表外的字符被拒绝", Base32.decode("0189!!"))
        assertNull("空密钥被拒绝", Base32.decode(""))
        assertNull("只有填充被拒绝", Base32.decode("===="))
    }
}

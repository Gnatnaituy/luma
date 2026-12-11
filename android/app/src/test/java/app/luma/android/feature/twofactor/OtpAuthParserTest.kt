package app.luma.android.feature.twofactor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * otpauth 链接解析测试，覆盖 Mac 端 TwoFactorTests 的全部分支：
 * 完整链接、默认值、issuer 优先级、迁移码、HOTP、短密钥、非法 digits/period、
 * Ente Auth 多行导出、query 容错与 [TwoFactorAccountDraft.validated] 的九种错误。
 */
class OtpAuthParserTest {

    private fun failureOf(raw: String): OTPAuthImportError? = OTPAuthURIParser.draft(raw).errorOrNull

    // ---- 正常解析 ----

    @Test
    fun parsesCompleteLink() {
        val link = "otpauth://totp/GitHub:alice%40example.com" +
            "?secret=JBSWY3DPEHPK3PXP&issuer=GitHub&algorithm=SHA256&digits=8&period=60"
        val draft = OTPAuthURIParser.draft(link).draftOrNull
        assertNotNull("a complete otpauth link must parse", draft)
        assertEquals("the issuer parameter wins", "GitHub", draft!!.issuer)
        assertEquals("the label is percent decoded", "alice@example.com", draft.name)
        assertEquals("the secret is normalized", "JBSWY3DPEHPK3PXP", draft.secret)
        assertEquals("the algorithm is read", TOTPAlgorithm.sha256, draft.algorithm)
        assertEquals("the digits are read", 8, draft.digits)
        assertEquals("the period is read", 60, draft.period)
    }

    @Test
    fun minimalLinkFallsBackToSpecificationDefaults() {
        val draft = OTPAuthURIParser.draft("otpauth://totp/ACME%20Co:bob?secret=JBSWY3DPEHPK3PXP").draftOrNull
        assertNotNull(draft)
        assertEquals("ACME Co", draft!!.issuer)
        assertEquals("bob", draft.name)
        assertEquals(TOTPAlgorithm.sha1, draft.algorithm)
        assertEquals(6, draft.digits)
        assertEquals(30, draft.period)
    }

    @Test
    fun queryIssuerUsedWhenLabelHasNoPrefix() {
        val draft = OTPAuthURIParser.draft("otpauth://totp/alice?secret=JBSWY3DPEHPK3PXP&issuer=GitLab").draftOrNull
        assertNotNull(draft)
        assertEquals("GitLab", draft!!.issuer)
        assertEquals("alice", draft.name)
    }

    @Test
    fun acceptsUppercaseScheme() {
        val draft = OTPAuthURIParser.draft("OTPAUTH://TOTP/alice?secret=JBSWY3DPEHPK3PXP").draftOrNull
        assertNotNull(draft)
        assertEquals("alice", draft!!.name)
    }

    @Test
    fun extractsLinksFromSurroundingText() {
        val link = "otpauth://totp/GitHub:alice?secret=JBSWY3DPEHPK3PXP&issuer=GitHub"
        val text = "扫描下面的二维码：\n$link\n谢谢"
        assertEquals(link, OTPAuthURIParser.firstLink(text))
        assertNull(OTPAuthURIParser.firstLink("没有任何链接"))
    }

    // ---- Ente Auth 多行导出 ----

    private val enteExport = listOf(
        "otpauth://totp/Aliyun%20%E5%A2%A8%E8%A5%BF%E5%93%A5:tiantangyu@5490201939098538" +
            "?algorithm=sha1&digits=6&issuer=Aliyun+%E5%A2%A8%E8%A5%BF%E5%93%A5&period=30" +
            "&secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&codeDisplay=%7B%22pinned%22%3Afalse%7D",
        "otpauth://totp/OpenAI:OpenAI?algorithm=sha1&digits=6&issuer=OpenAI&period=30" +
            "&secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA",
        "otpauth://totp/%E8%8F%B2%E5%BE%8B%E5%AE%BESendGird:tracy@massser.com" +
            "?algorithm=sha1&digits=6&issuer=%E8%8F%B2%E5%BE%8B%E5%AE%BESendGird&period=30" +
            "&secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP",
    ).joinToString("\n") + "\n\n这段说明文字里没有链接。"

    @Test
    fun enteAuthMultiLineExport() {
        val links = OTPAuthURIParser.links(enteExport)
        assertEquals("every otpauth link in the file is found", 3, links.size)
        assertTrue("only otpauth tokens are collected", links.all { it.startsWith("otpauth://") })

        val drafts = links.mapNotNull { OTPAuthURIParser.draft(it).draftOrNull }
        assertEquals("every line parses into a draft", 3, drafts.size)

        // 不认识的 codeDisplay 参数被保留忽略。
        val aliyun = drafts[0]
        assertEquals("plus signs decode as spaces in the issuer", "Aliyun 墨西哥", aliyun.issuer)
        assertEquals("the account name is decoded", "tiantangyu@5490201939098538", aliyun.name)
        assertTrue(
            "the subtitle stays localized",
            aliyun.displaySubtitle.startsWith("tiantangyu@5490201939098538 · SHA1"),
        )

        val openAI = drafts[1]
        assertEquals("OpenAI", openAI.issuer)
        assertEquals("OpenAI", openAI.name)
        assertTrue("the subtitle drops a duplicated account name", openAI.displaySubtitle.startsWith("SHA1"))
    }

    @Test
    fun brokenLineDoesNotBlockTheRest() {
        val mixed = enteExport + "\notpauth://totp/Broken:bob?secret=0189!!\n"
        val links = OTPAuthURIParser.links(mixed)
        assertEquals(4, links.size)
        assertEquals("a broken line does not block the rest", 3, links.count { OTPAuthURIParser.draft(it).draftOrNull != null })
        assertEquals("the broken line reports its own error", OTPAuthImportError.InvalidSecret, failureOf(links.last()))
    }

    // ---- 拒绝分支（九种错误）----

    @Test
    fun rejections() {
        assertEquals(OTPAuthImportError.MissingLink, failureOf("https://example.com"))
        assertEquals("非 totp/hotp 类型按无链接处理", OTPAuthImportError.MissingLink, failureOf("otpauth://steam/alice?secret=JBSWY3DPEHPK3PXP"))
        assertEquals(OTPAuthImportError.MissingSecret, failureOf("otpauth://totp/alice?issuer=GitHub"))
        assertEquals(OTPAuthImportError.InvalidSecret, failureOf("otpauth://totp/alice?secret=0189!!"))
        assertEquals(OTPAuthImportError.SecretTooShort, failureOf("otpauth://totp/alice?secret=MZXW6"))
        assertEquals(OTPAuthImportError.InvalidDigits, failureOf("otpauth://totp/alice?secret=JBSWY3DPEHPK3PXP&digits=3"))
        assertEquals(OTPAuthImportError.InvalidDigits, failureOf("otpauth://totp/alice?secret=JBSWY3DPEHPK3PXP&digits=abc"))
        assertEquals(OTPAuthImportError.InvalidPeriod, failureOf("otpauth://totp/alice?secret=JBSWY3DPEHPK3PXP&period=0"))
        assertEquals(OTPAuthImportError.InvalidPeriod, failureOf("otpauth://totp/alice?secret=JBSWY3DPEHPK3PXP&period=abc"))
        assertEquals(OTPAuthImportError.CounterBasedNotSupported, failureOf("otpauth://hotp/alice?secret=JBSWY3DPEHPK3PXP&counter=1"))
        assertEquals(OTPAuthImportError.MigrationNotSupported, failureOf("otpauth-migration://offline?data=AAAA"))
        assertEquals(OTPAuthImportError.MissingLabel, failureOf("otpauth://totp/?secret=JBSWY3DPEHPK3PXP"))
    }

    @Test
    fun migrationLinksAreStillCollectedAndReported() {
        val text = "otpauth-migration://offline?data=AAAA otpauth://totp/alice?secret=JBSWY3DPEHPK3PXP"
        val links = OTPAuthURIParser.links(text)
        assertEquals(2, links.size)
        assertEquals(OTPAuthImportError.MigrationNotSupported, failureOf(links[0]))
        assertNotNull(OTPAuthURIParser.draft(links[1]).draftOrNull)
    }

    // ---- query 容错 ----

    @Test
    fun emptyParameterValuesFallBackToDefaults() {
        val draft = OTPAuthURIParser.draft("otpauth://totp/alice?secret=JBSWY3DPEHPK3PXP&digits=&period=").draftOrNull
        assertNotNull(draft)
        assertEquals(6, draft!!.digits)
        assertEquals(30, draft.period)
    }

    @Test
    fun duplicateQueryKeysKeepFirstOccurrence() {
        val draft = OTPAuthURIParser.draft(
            "otpauth://totp/alice?secret=JBSWY3DPEHPK3PXP&issuer=First&issuer=Second",
        ).draftOrNull
        assertNotNull(draft)
        assertEquals("First", draft!!.issuer)
    }

    @Test
    fun decodeComponentHandlesPlusAndMalformedEscapes() {
        assertEquals("a b", OTPAuthURIParser.decodeComponent("a+b"))
        assertEquals("a b", OTPAuthURIParser.decodeComponent("a%20b"))
        assertEquals("墨", OTPAuthURIParser.decodeComponent("%E5%A2%A8"))
        // 畸变转义回落原文。
        assertEquals("100%", OTPAuthURIParser.decodeComponent("100%"))
        assertEquals("%zz", OTPAuthURIParser.decodeComponent("%zz"))
        assertEquals("1%", OTPAuthURIParser.decodeComponent("1%"))
    }

    // ---- validated()（手动表单共用校验）----

    @Test
    fun validatedChecksFields() {
        fun draft(issuer: String, name: String, secret: String, digits: Int = 6, period: Int = 30) =
            TwoFactorAccountDraft(issuer = issuer, name = name, secret = secret, digits = digits, period = period)

        assertEquals(OTPAuthImportError.MissingLabel, draft("", "", "JBSWY3DPEHPK3PXP").validated().errorOrNull)
        assertEquals(OTPAuthImportError.InvalidSecret, draft("a", "b", "!!").validated().errorOrNull)
        assertEquals(OTPAuthImportError.SecretTooShort, draft("a", "b", "MZXW6===").validated().errorOrNull)
        assertEquals(OTPAuthImportError.InvalidDigits, draft("a", "b", "JBSWY3DPEHPK3PXP", digits = 11).validated().errorOrNull)
        assertEquals(OTPAuthImportError.InvalidPeriod, draft("a", "b", "JBSWY3DPEHPK3PXP", period = 601).validated().errorOrNull)

        // 空账户名回填发行方；空白被裁剪；密钥归一化。
        val ok = draft("  GitHub ", "  ", " jbsw y3dp-ehpk 3pxp ").validated().draftOrNull
        assertNotNull(ok)
        assertEquals("GitHub", ok!!.name)
        assertEquals("GitHub", ok.issuer)
        assertEquals("JBSWY3DPEHPK3PXP", ok.secret)
    }

    @Test
    fun errorDescriptionsAreBilingualReady() {
        // 文案非空即可（具体语言跟随系统，断言与 locale 解耦）。
        for (error in OTPAuthImportError.entries) {
            assertTrue(error.description.isNotEmpty())
        }
    }
}

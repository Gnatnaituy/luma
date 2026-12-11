package app.luma.android.feature.twofactor

import app.luma.android.core.l10n.L10n
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * 待入库的账户草稿，与 Mac 端 `TwoFactorAccountDraft` 一致。
 */
data class TwoFactorAccountDraft(
    var issuer: String,
    var name: String,
    var secret: String,
    var algorithm: TOTPAlgorithm = TOTPAlgorithm.sha1,
    var digits: Int = 6,
    var period: Int = 30,
) {
    val normalizedSecret: String
        get() = Base32.normalized(secret)

    /** 与 `TwoFactorAccount` 一致的展示文案，用于导入结果与表单预览。 */
    val displayTitle: String
        get() = issuer.ifEmpty { name }

    val displaySubtitle: String
        get() = if (name == displayTitle) detailText else "$name · $detailText"

    val detailText: String
        get() = L10n.t(
            "${algorithm.title} · $digits 位 · $period 秒",
            "${algorithm.title} · $digits digits · ${period}s",
        )

    /**
     * 手动输入与链接导入共用的校验：密钥可解码、参数在允许范围内、标题非空。
     */
    fun validated(): OTPAuthParseResult {
        val trimmedIssuer = issuer.trim()
        val trimmedName = name.trim()
        if (trimmedIssuer.isEmpty() && trimmedName.isEmpty()) {
            return OTPAuthParseResult.Err(OTPAuthImportError.MissingLabel)
        }
        val secretData = Base32.decode(secret)
            ?: return OTPAuthParseResult.Err(OTPAuthImportError.InvalidSecret)
        if (secretData.size < TotpGenerator.MINIMUM_SECRET_BYTES) {
            return OTPAuthParseResult.Err(OTPAuthImportError.SecretTooShort)
        }
        if (digits !in TotpGenerator.ALLOWED_DIGITS) {
            return OTPAuthParseResult.Err(OTPAuthImportError.InvalidDigits)
        }
        if (period !in TotpGenerator.ALLOWED_PERIODS) {
            return OTPAuthParseResult.Err(OTPAuthImportError.InvalidPeriod)
        }
        return OTPAuthParseResult.Ok(
            copy(
                issuer = trimmedIssuer,
                name = trimmedName.ifEmpty { trimmedIssuer },
                secret = Base32.normalized(secret),
            ),
        )
    }
}

/**
 * 解析结果：成功携带归一化后的草稿，失败携带具体错误。
 */
sealed interface OTPAuthParseResult {
    data class Ok(val draft: TwoFactorAccountDraft) : OTPAuthParseResult
    data class Err(val error: OTPAuthImportError) : OTPAuthParseResult

    val draftOrNull: TwoFactorAccountDraft?
        get() = (this as? Ok)?.draft

    val errorOrNull: OTPAuthImportError?
        get() = (this as? Err)?.error
}

/**
 * otpauth 导入错误（九种），中英文案照抄 Mac 端 `OTPAuthImportError`。
 */
enum class OTPAuthImportError {
    MissingLink,
    MigrationNotSupported,
    CounterBasedNotSupported,
    MissingSecret,
    InvalidSecret,
    SecretTooShort,
    InvalidDigits,
    InvalidPeriod,
    MissingLabel,
    ;

    /** 展示文案（与 Mac 端逐句一致）。 */
    val description: String
        get() = when (this) {
            MissingLink -> L10n.t("没有识别到 otpauth:// 链接", "No otpauth:// link was found")
            MigrationNotSupported -> L10n.t(
                "这是 Google Authenticator 迁移二维码，暂不支持，请在原应用中逐个查看密钥",
                "This is a Google Authenticator migration code, which is not supported yet. Read each secret in the original app instead",
            )
            CounterBasedNotSupported -> L10n.t(
                "暂不支持基于计数器的 HOTP 账户",
                "Counter-based HOTP accounts are not supported yet",
            )
            MissingSecret -> L10n.t("链接缺少 secret 参数", "The link has no secret parameter")
            InvalidSecret -> L10n.t("密钥不是合法的 Base32 字符串", "The secret is not valid Base32")
            SecretTooShort -> L10n.t(
                "密钥太短，请检查是否复制完整",
                "The secret is too short. Check that it was copied completely",
            )
            InvalidDigits -> L10n.t("验证码位数需要在 4 到 10 之间", "Code length must be between 4 and 10 digits")
            InvalidPeriod -> L10n.t("刷新周期需要在 1 到 600 秒之间", "The refresh period must be between 1 and 600 seconds")
            MissingLabel -> L10n.t("请填写发行方或账户名", "Enter an issuer or account name")
        }
}

/**
 * otpauth:// 链接解析，逐行移植 Mac 端 `OTPAuthURIParser`。
 */
object OTPAuthURIParser {

    const val SCHEME = "otpauth://"
    const val MIGRATION_SCHEME = "otpauth-migration://"

    /** 从任意文本（粘贴内容、二维码载荷或导出文件）中取出第一条 otpauth 链接。 */
    fun firstLink(text: String): String? = links(text).firstOrNull()

    /**
     * 取出文本里的全部 otpauth 链接。
     *
     * Ente Auth 的明文导出是每行一条 `otpauth://` 链接，Aegis、2FAS 等导出里也常把链接
     * 作为字段值，所以按「以空白分隔的 token」逐个扫描，比按行切分更宽容。
     */
    fun links(text: String): List<String> {
        val found = mutableListOf<String>()
        var remainder = text
        while (true) {
            val hit = remainder.findAnyOf(listOf("otpauth"), ignoreCase = true) ?: break
            val candidate = remainder.substring(hit.first)
            val end = candidate.indexOfFirst { it.isWhitespace() }.let { index ->
                if (index < 0) candidate.length else index
            }
            val token = candidate.substring(0, end)
            val lowercased = token.lowercase()
            if (lowercased.startsWith(SCHEME) || lowercased.startsWith(MIGRATION_SCHEME)) {
                found.add(token)
            }
            remainder = if (end < candidate.length) candidate.substring(end) else ""
        }
        return found
    }

    /**
     * 解析一条 otpauth 链接（或含链接的整段文字）为账户草稿：
     *
     * - `otpauth-migration://` 明确报错（Google Authenticator 迁移码）；
     * - HOTP 明确报错；
     * - label 按冒号拆 issuer/name，query 的 issuer 优先；
     * - digits/period 解析并在 [TwoFactorAccountDraft.validated] 里做范围校验。
     */
    fun draft(raw: String): OTPAuthParseResult {
        val link = firstLink(raw) ?: return OTPAuthParseResult.Err(OTPAuthImportError.MissingLink)
        val lowercased = link.lowercase()
        if (lowercased.startsWith(MIGRATION_SCHEME)) {
            return OTPAuthParseResult.Err(OTPAuthImportError.MigrationNotSupported)
        }
        if (!lowercased.startsWith(SCHEME)) {
            return OTPAuthParseResult.Err(OTPAuthImportError.MissingLink)
        }

        val body = link.substring(SCHEME.length)
        val segments = body.split("?", limit = 2)
        val labelPath = segments[0]
        val query = segments.getOrNull(1) ?: ""

        val pathParts = labelPath.split("/", limit = 2)
        val type = pathParts.first().lowercase()
        if (type != "totp" && type != "hotp") {
            return OTPAuthParseResult.Err(OTPAuthImportError.MissingLink)
        }
        if (type != "totp") {
            return OTPAuthParseResult.Err(OTPAuthImportError.CounterBasedNotSupported)
        }

        val label = decodeComponent(pathParts.getOrNull(1) ?: "")
        val parameters = parameters(query)

        val rawSecret = parameters["secret"]
        if (rawSecret.isNullOrEmpty()) {
            return OTPAuthParseResult.Err(OTPAuthImportError.MissingSecret)
        }

        var digits = 6
        parameters["digits"]?.takeIf { it.isNotEmpty() }?.let { rawDigits ->
            digits = rawDigits.toIntOrNull()
                ?: return OTPAuthParseResult.Err(OTPAuthImportError.InvalidDigits)
        }

        var period = 30
        parameters["period"]?.takeIf { it.isNotEmpty() }?.let { rawPeriod ->
            period = rawPeriod.toIntOrNull()
                ?: return OTPAuthParseResult.Err(OTPAuthImportError.InvalidPeriod)
        }

        val labelIssuer: String
        val labelName: String
        val colon = label.indexOf(':')
        if (colon >= 0) {
            labelIssuer = label.substring(0, colon).trim()
            labelName = label.substring(colon + 1).trim()
        } else {
            labelIssuer = ""
            labelName = label.trim()
        }

        val queryIssuer = parameters["issuer"]?.trim() ?: ""
        val draft = TwoFactorAccountDraft(
            issuer = queryIssuer.ifEmpty { labelIssuer },
            name = labelName,
            secret = rawSecret,
            algorithm = TOTPAlgorithm.named(parameters["algorithm"]),
            digits = digits,
            period = period,
        )
        return draft.validated()
    }

    /** 解析 query：`+` 视作空格、百分号解码、键名统一小写、重复键取首个。 */
    fun parameters(query: String): Map<String, String> {
        val parameters = LinkedHashMap<String, String>()
        for (pair in query.split("&").filter { it.isNotEmpty() }) {
            val pieces = pair.split("=", limit = 2)
            val rawKey = pieces.firstOrNull() ?: continue
            val key = decodeComponent(rawKey).lowercase()
            val value = pieces.getOrNull(1)?.let { decodeComponent(it) } ?: ""
            if (!parameters.containsKey(key)) {
                parameters[key] = value
            }
        }
        return parameters
    }

    /**
     * URL 组件解码：`+` 换空格后做百分号解码；解码失败（畸变转义）时原样返回，
     * 与 Swift 的 `removingPercentEncoding ?? text` 语义一致。
     */
    fun decodeComponent(text: String): String {
        val plusToSpace = text.replace("+", " ")
        return percentDecode(plusToSpace) ?: text
    }

    private fun percentDecode(text: String): String? {
        if (!text.contains('%')) return text
        val bytes = ArrayList<Byte>()
        var plainStart = 0
        var index = 0
        while (index < text.length) {
            if (text[index] == '%') {
                if (index + 3 > text.length) return null
                val hex = text.substring(index + 1, index + 3)
                if (!hex[0].isHexDigit() || !hex[1].isHexDigit()) return null
                if (index > plainStart) {
                    bytes.addAll(text.substring(plainStart, index).toByteArray(Charsets.UTF_8).toList())
                }
                bytes.add(hex.toInt(16).toByte())
                plainStart = index + 3
                index += 3
            } else {
                index++
            }
        }
        if (text.length > plainStart) {
            bytes.addAll(text.substring(plainStart).toByteArray(Charsets.UTF_8).toList())
        }
        return decodeStrictUtf8(bytes.toByteArray())
    }

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /** 严格 UTF-8 解码：畸变序列返回 null（对应 Swift 的解码失败回落）。 */
    private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: Exception) {
        null
    }
}

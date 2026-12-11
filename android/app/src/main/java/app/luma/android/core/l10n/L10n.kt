package app.luma.android.core.l10n

import java.util.Locale

/**
 * 简单双语（契约 §3.1）。
 *
 * 语言跟随系统：locale 以 "zh" 开头 → ZH，否则 EN。
 * 风格与 Mac 端 `Sources/Luma/Localization.swift` 的 L10n 保持一致：
 * 调用方传入 (中文, 英文) 两条文案，按当前语言取其一。
 */
enum class Language { ZH, EN }

object L10n {

    val language: Language =
        if (Locale.getDefault().toLanguageTag().startsWith("zh", ignoreCase = true)) Language.ZH
        else Language.EN

    fun t(zh: String, en: String): String = if (language == Language.ZH) zh else en
}

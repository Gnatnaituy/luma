package app.luma.android.feature.transfer

import java.io.File

/**
 * 文件名净化与去重的纯函数（协议 §4），语义与 Mac 端 `TransferNaming` 完全一致：
 *
 * - 净化：`/`、`:` 替换为 `-`，去控制字符（含换行与 U+0085/U+2028/U+2029），
 *   保留 Unicode，trim 空白，空名回退 `unnamed`，按码点截断到 180；
 * - 去重：目标目录内 `name → name (2) → name (3)`…
 *   （带扩展名时 `stem (n).ext`，规则同 `NSString.pathExtension`）。
 */
object TransferNaming {

    /** 协议 §4 的文件名净化。 */
    fun sanitize(raw: String): String {
        val replaced = raw.replace('/', '-').replace(':', '-')
        val cleaned = StringBuilder(replaced.length)
        for (c in replaced) {
            // Swift：isNewline || (ASCII && < 0x20)；DEL(0x7F) 保留。
            if (c.code < 0x20 || c.code == 0x85 || c.code == 0x2028 || c.code == 0x2029) continue
            cleaned.append(c)
        }
        val trimmed = cleaned.toString().trim()
        val value = trimmed.ifEmpty { "unnamed" }
        return limitCodePoints(value, TransferProtocol.MAXIMUM_NAME_LENGTH)
    }

    /** 目标目录内去重（纯函数版）：`name → name (2) → name (3)…`。 */
    fun deduplicated(existing: Set<String>, fileName: String): String {
        if (fileName !in existing) return fileName
        val dot = fileName.lastIndexOf('.')
        val hasExtension = dot in 0 until fileName.length - 1
        val ext = if (hasExtension) fileName.substring(dot + 1) else ""
        // 同 NSString：无扩展名时 deletingPathExtension 只剥去末尾的「.」。
        val stem = when {
            hasExtension -> fileName.substring(0, dot)
            fileName.endsWith(".") -> fileName.dropLast(1)
            else -> fileName
        }
        var index = 2
        while (index <= existing.size + 1) {
            val candidate = if (ext.isEmpty()) "$stem ($index)" else "$stem ($index).$ext"
            if (candidate !in existing) return candidate
            index++
        }
        return fileName
    }

    /** 目标目录内去重（文件系统版）。 */
    fun uniqueDestination(directory: File, fileName: String): File {
        val base = File(directory, fileName)
        if (!base.exists()) return base
        val taken = directory.listFiles()?.mapTo(mutableSetOf()) { it.name } ?: mutableSetOf()
        return File(directory, deduplicated(taken, fileName))
    }

    /**
     * 落盘名（协议 §4）：text 落盘为 `.txt`——已有扩展名保留、缺省补 `txt`、
     * 空 stem 回退 `text`；file 直接用净化名。
     */
    fun destinationFileName(metadata: TransferMetadata): String {
        val sanitized = sanitize(metadata.name)
        if (metadata.kind != TransferProtocol.KIND_TEXT) return sanitized
        val dot = sanitized.lastIndexOf('.')
        val hasExtension = dot in 0 until sanitized.length - 1
        val ext = (if (hasExtension) sanitized.substring(dot + 1) else "").ifEmpty { "txt" }
        val stem = when {
            hasExtension -> sanitized.substring(0, dot)
            sanitized.endsWith(".") -> sanitized.dropLast(1)
            else -> sanitized
        }
        return stem.ifEmpty { "text" } + "." + ext
    }

    /** 按码点截断（对齐 Swift `prefix` 的字素计数语义）。 */
    private fun limitCodePoints(value: String, limit: Int): String {
        if (value.codePointCount(0, value.length) <= limit) return value
        val builder = StringBuilder()
        var index = 0
        var count = 0
        while (index < value.length && count < limit) {
            val codePoint = value.codePointAt(index)
            builder.appendCodePoint(codePoint)
            index += Character.charCount(codePoint)
            count++
        }
        return builder.toString()
    }
}

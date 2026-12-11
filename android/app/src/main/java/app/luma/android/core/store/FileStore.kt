package app.luma.android.core.store

import android.content.Context
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 本地持久化基类（契约 §3.3）。
 *
 * - 落盘位置：`filesDir/luma/<fileName>`；
 * - [save] 为原子写（tmp + rename）；
 * - [load] 在文件缺失或内容损坏时返回 [default]。
 *
 * 子类只需给出 [encode]/[decode]；JVM 单测可覆盖 [storageDir]
 * 重定向到临时目录，从而绕开 Android Context。
 */
abstract class FileStore<T : Any>(protected val context: Context, fileName: String) {

    private val storeFileName: String = fileName

    /** 文件所在目录；生产实现为 filesDir/luma。 */
    protected open fun storageDir(): File = File(context.filesDir, DIR_NAME)

    /** 序列化为磁盘字节。 */
    protected abstract fun encode(value: T): ByteArray

    /** 反序列化；格式损坏时返回 null。 */
    protected abstract fun decode(bytes: ByteArray): T?

    protected fun load(default: T): T {
        val file = File(storageDir().apply { mkdirs() }, storeFileName)
        if (!file.isFile) return default
        return try {
            decode(file.readBytes()) ?: default
        } catch (e: Exception) {
            default
        }
    }

    protected fun save(value: T) {
        val dir = storageDir().apply { mkdirs() }
        val target = File(dir, storeFileName)
        val tmp = File(dir, "$storeFileName.tmp")
        tmp.writeBytes(encode(value))
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val DIR_NAME = "luma"
    }
}

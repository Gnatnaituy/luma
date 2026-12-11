package app.luma.android.core.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.luma.android.core.store.FileStore
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 密钥加密文件（契约 §3.4）。
 *
 * - 密钥来自 Android Keystore，别名 "luma-secret-box"，AES-256-GCM；
 * - [read]：无文件/解密失败返回 null（密文损坏、密钥随系统重置丢失、
 *   备份迁移到新设备等场景一律视为「无密文」，由上层引导重新配对）；
 * - [write]：随机 12 字节 IV + 密文(+tag) 原子落盘；
 * - Keystore 本身不可用（系统损坏/模拟器异常等环境错误）时抛出
 *   [SecretBoxUnavailableException] 明确异常，不做隐式降级。
 *
 * 文件布局：`filesDir/luma/<fileName>`，与 FileStore 一致。
 */
class SecretBox(context: Context, fileName: String) {

    private val dir = File(context.filesDir, FileStore.DIR_NAME)
    private val target = File(dir, fileName)
    private val lock = Any()

    fun read(): ByteArray? {
        if (!target.isFile) return null
        return try {
            val blob = target.readBytes()
            if (blob.size < IV_SIZE_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, blob.copyOfRange(0, IV_SIZE_BYTES)))
            cipher.doFinal(blob.copyOfRange(IV_SIZE_BYTES, blob.size))
        } catch (e: SecretBoxUnavailableException) {
            throw e
        } catch (e: AEADBadTagException) {
            null
        } catch (e: Exception) {
            // UnrecoverableKey / IllegalBlockSize / 损坏密文等：解密失败 → 无密文。
            null
        }
    }

    fun write(bytes: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ciphertext = cipher.doFinal(bytes)
        val iv = cipher.iv ?: error("Keystore 未返回 GCM IV")
        synchronized(lock) {
            dir.mkdirs()
            val tmp = File(dir, "${target.name}.tmp")
            tmp.writeBytes(iv + ciphertext)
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
    }

    /** 取出或生成 Keystore 密钥；Keystore 不可用时抛出明确异常。 */
    @Throws(SecretBoxUnavailableException::class)
    private fun secretKey(): SecretKey = synchronized(lock) {
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_SIZE_BITS)
                    .build()
            )
            generator.generateKey()
        } catch (e: Exception) {
            throw SecretBoxUnavailableException(
                "Android Keystore 不可用，无法初始化密钥别名 \"$KEY_ALIAS\"：${e.message}",
                e,
            )
        }
    }

    /** Keystore 不可用（环境错误）的明确异常，调用方不应静默吞掉。 */
    class SecretBoxUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "luma-secret-box"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_SIZE_BITS = 256
        private const val IV_SIZE_BYTES = 12
        private const val TAG_BITS = 128
    }
}

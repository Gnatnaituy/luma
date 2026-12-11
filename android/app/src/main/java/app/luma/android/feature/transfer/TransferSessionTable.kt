package app.luma.android.feature.transfer

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// MARK: - 结果类型

/** announce 的判定（协议 §3）。 */
sealed interface TransferAnnounceResult {
    data class Accepted(val id: String) : TransferAnnounceResult

    /** `accepted=false`（reason 供发送端展示）。 */
    data class Rejected(val reason: String) : TransferAnnounceResult

    /** 元数据非法：400，不建会话。 */
    data class Malformed(val reason: String) : TransferAnnounceResult
}

/** chunk 的判定（协议 §3）。 */
sealed interface TransferChunkResult {
    /** 已写入（或写满 size 后忽略的多余同号 chunk）。 */
    data object Ok : TransferChunkResult

    /** 乱序/越界/超长/空：400 且会话作废（删 tmp）。 */
    data object Bad : TransferChunkResult

    /** 会话不存在（sid/seq 缺失或不认识的 sid）。 */
    data object Unknown : TransferChunkResult

    /** 追加写失败：500 且会话作废。 */
    data object WriteFailed : TransferChunkResult
}

/** finish 的判定（协议 §3）。 */
sealed interface TransferFinishResult {
    /** 校验通过并已落盘；[fileName]/[path] 供记录与展示。 */
    data class Completed(
        val metadata: TransferMetadata,
        val fileName: String,
        val path: String,
    ) : TransferFinishResult

    /** SHA-256 或字节数不符：410，删 tmp。 */
    data object ChecksumMismatch : TransferFinishResult

    /** 会话不存在。 */
    data object Unknown : TransferFinishResult

    /** 落盘（改名/建目录）失败：500，删 tmp。 */
    data object Failed : TransferFinishResult
}

// MARK: - 会话表

/**
 * announce/chunk/finish 的会话状态机（协议 §3），无 Android 依赖、JVM 可测。
 *
 * 语义与 Mac 端 `TransferManager.handleAnnounce/…Chunk/…Finish` 逐条一致：
 *
 * - announce：校验元数据（UUID/kind）→ 4GiB 上限 → 同 `id` 幂等（返回原判定、
 *   不重置已写字节）→ 接收开关 → 建 `.tmp-<id>` 会话；
 * - chunk：`seq` 必须等于会话的下一序号且非空、≤1MiB，否则作废会话；
 *   任意大小的合法分块都接受（协议只上限 1MiB，不要求固定 1MiB），
 *   写满 `size` 后忽略多余 chunk，等 finish 校验；
 * - finish：重算 SHA-256 且 `written == size` 才落盘（净化+去重命名、原子改名），
 *   失败删 tmp；`kind=text` 的 `.txt` 命名规则同 Mac `destinationName`。
 *
 * [receiveEnabled]/[destinationDirectory] 为注入点（后者目录不可建时 announce 拒绝）。
 */
class TransferSessionTable(
    private val receiveEnabled: () -> Boolean,
    private val destinationDirectory: () -> File?,
    /** 可用磁盘字节数；null 表示无法探测（跳过检查）。 */
    private val freeBytes: () -> Long? = { null },
) {

    private class ReceiveSession(
        val metadata: TransferMetadata,
        val temporaryFile: File,
        var writtenBytes: Double,
        var nextSeq: Int,
    )

    private val lock = Any()
    private val sessions = HashMap<String, ReceiveSession>()

    fun announce(metadata: TransferMetadata): TransferAnnounceResult = synchronized(lock) {
        if (!metadata.isWellFormed) {
            return TransferAnnounceResult.Malformed("malformed announce")
        }
        if (metadata.size < 0 || metadata.size > TransferProtocol.MAXIMUM_BYTES) {
            return TransferAnnounceResult.Rejected("size out of range")
        }
        // 幂等：同 id 重复 announce 返回原判定（协议 §3），不重置会话。
        if (sessions.containsKey(metadata.id)) {
            return TransferAnnounceResult.Accepted(metadata.id)
        }
        if (!receiveEnabled()) {
            return TransferAnnounceResult.Rejected("receiving disabled")
        }
        val directory = destinationDirectory()
            ?: return TransferAnnounceResult.Rejected("cannot create temporary file")
        val available = freeBytes()
        if (available != null && metadata.size > available.toDouble()) {
            return TransferAnnounceResult.Rejected("not enough disk space")
        }
        val temporary = File(directory, TransferProtocol.TEMPORARY_PREFIX + metadata.id)
        // 建文件（已存在时截断，防旧残留字节混入）。
        val created = runCatching { FileOutputStream(temporary, false).close() }.isSuccess
        if (!created) {
            return TransferAnnounceResult.Rejected("cannot create temporary file")
        }
        sessions[metadata.id] = ReceiveSession(metadata, temporary, writtenBytes = 0.0, nextSeq = 0)
        return TransferAnnounceResult.Accepted(metadata.id)
    }

    fun chunk(sid: String?, seq: Int?, data: ByteArray): TransferChunkResult = synchronized(lock) {
        if (sid == null || seq == null) return TransferChunkResult.Unknown
        val session = sessions[sid] ?: return TransferChunkResult.Unknown
        if (data.isEmpty() || data.size > TransferProtocol.CHUNK_BYTES) {
            abandon(sid, session)
            return TransferChunkResult.Bad
        }
        // 尺寸已满足：按协议忽略多余 chunk（不看 seq），等 finish 校验（协议 §3）。
        if (session.writtenBytes >= session.metadata.size) {
            return TransferChunkResult.Ok
        }
        if (seq != session.nextSeq) {
            abandon(sid, session)
            return TransferChunkResult.Bad
        }
        if (data.size.toDouble() > session.metadata.size - session.writtenBytes) {
            // 分块超过 announce 声明的总长度：作废会话，避免 finish 时静默截断。
            abandon(sid, session)
            return TransferChunkResult.Bad
        }
        val wrote = runCatching { FileOutputStream(session.temporaryFile, true).use { it.write(data) } }.isSuccess
        if (!wrote) {
            abandon(sid, session)
            return TransferChunkResult.WriteFailed
        }
        session.writtenBytes += data.size
        session.nextSeq += 1
        return TransferChunkResult.Ok
    }

    fun finish(sid: String?): TransferFinishResult = synchronized(lock) {
        if (sid == null) return TransferFinishResult.Unknown
        val session = sessions[sid] ?: return TransferFinishResult.Unknown
        sessions.remove(sid)

        val digest = TransferDigest.sha256Hex(session.temporaryFile)
        if (digest != session.metadata.sha256 || session.writtenBytes != session.metadata.size) {
            runCatching { session.temporaryFile.delete() }
            return TransferFinishResult.ChecksumMismatch
        }
        val directory = destinationDirectory()
        if (directory == null) {
            runCatching { session.temporaryFile.delete() }
            return TransferFinishResult.Failed
        }
        val fileName = TransferNaming.destinationFileName(session.metadata)
        val destination = TransferNaming.uniqueDestination(directory, fileName)
        val moved = runCatching { atomicMove(session.temporaryFile, destination) }
        if (moved.isFailure) {
            runCatching { session.temporaryFile.delete() }
            return TransferFinishResult.Failed
        }
        return TransferFinishResult.Completed(session.metadata, destination.name, destination.absolutePath)
    }

    /** 作废全部会话（stop 时清理会话资源用）。 */
    fun abandonAll() = synchronized(lock) {
        for (session in sessions.values) {
            runCatching { session.temporaryFile.delete() }
        }
        sessions.clear()
    }

    private fun abandon(sid: String, session: ReceiveSession) {
        runCatching { session.temporaryFile.delete() }
        sessions.remove(sid)
    }

    private fun atomicMove(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

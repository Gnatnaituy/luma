package app.luma.android.feature.transfer

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import app.luma.android.MainActivity
import app.luma.android.core.json.JsonCodec
import app.luma.android.core.l10n.L10n
import app.luma.android.sync.LanLog
import app.luma.android.sync.LanServiceAdvertiser
import app.luma.android.sync.Pairing
import app.luma.android.sync.SyncSettingsStore
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** 接收完成通知渠道（minSdk 26 ≥ O，渠道 API 恒可用）。 */
object TransferChannels {
    const val CHANNEL_ID = "transfer_received"

    /** 幂等创建：通知前调用，防止渠道被清除后通知静默丢弃。 */
    fun ensure(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            L10n.t(zh = "文件传输", en = "File Transfer"),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = L10n.t(
                zh = "局域网文件传输接收提醒",
                en = "Notifications for received transfers",
            )
        }
        manager.createNotificationChannel(channel)
    }
}

/**
 * 传输服务端（接收方向，Android 是服务端；协议 §1/§3）。
 *
 * - `ServerSocket(0)` 随机端口 + 每连接一个线程，手写 HTTP/1.1 子集
 *   （`Connection: close`，语义同 Mac 端 `SyncServer.parseRequest`）；
 * - 路由 `/v1/transfer/announce|chunk|finish`：`Authorization: Luma <token>`
 *   必须等于 `settings.paired.token`；HKDF 同一派生密钥解密
 *   `{nonce, ciphertext}` 信封，**AAD = 请求目标含查询串**（协议 §2）；
 * - 会话状态机在 [TransferSessionTable]；未配对时不处理任何请求（401）；
 * - finish 通过后：写记录 + StateFlow 刷新 + 系统通知（未授权静默）+
 *   `kind=text` 时读内容入剪贴板（ClipboardManager）；
 * - [port] 为监听端口，供 AppGraph 注入同步信封 `transferPortProvider`；
 * - 启动成功且已配对时注册 NSD 广告 `_luma._tcp`（role=android，id=myDeviceId，
 *   SRV 端口=boundPort），供 Mac 端发现并直连；停止/解除配对时注销。
 *   广告失败只记日志，不阻断本地接收服务（Mac 仍可经同步信封/缓存端点传输）。
 */
class TransferServer(
    private val context: Context,
    private val settings: SyncSettingsStore,
    private val store: TransferStore,
) {

    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null
    private val openSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val advertiser = LanServiceAdvertiser(context) { settings.myDeviceId }

    @Volatile
    private var boundPort: Int = 0

    private val table = TransferSessionTable(
        receiveEnabled = { store.isReceivingEnabled },
        destinationDirectory = {
            val directory = store.receivedDirectory
            if (directory.isDirectory || directory.mkdirs()) directory else null
        },
        freeBytes = {
            // Android 没有与 Mac「important usage」完全对应的 API，用可用字节数即可。
            runCatching { StatFs(store.receivedDirectory.absolutePath).availableBytes }.getOrNull()
        },
    )

    /** 服务是否在监听。 */
    val isRunning: Boolean
        get() = synchronized(lock) { serverSocket != null }

    /** 监听端口（`ServerSocket(0)` 系统分配）；未监听时为 0。 */
    val port: Int
        get() = boundPort

    /** 开始监听（幂等）；失败返回 false。已配对时同时注册 NSD 广告（失败不影响返回 true）。 */
    fun start(): Boolean {
        synchronized(lock) {
            if (serverSocket == null) {
                try {
                    val socket = ServerSocket(0)
                    val pool = Executors.newCachedThreadPool { runnable ->
                        Thread(runnable, THREAD_CONNECTION).apply { isDaemon = true }
                    }
                    serverSocket = socket
                    executor = pool
                    boundPort = socket.localPort
                    acceptThread = Thread({ acceptLoop(socket, pool) }, THREAD_ACCEPT).apply {
                        isDaemon = true
                        start()
                    }
                } catch (e: IOException) {
                    serverSocket = null
                    executor?.shutdownNow()
                    executor = null
                    boundPort = 0
                    return false
                }
            }
            // 仅已配对时广播（未配对服务不对外暴露）；在锁内发起，保证与 stop() 的注销顺序一致。
            // 广告失败只记日志，不影响本地接收服务（Mac 仍可经同步信封/缓存端点传输）。
            if (settings.paired != null) {
                runCatching { advertiser.start(boundPort) }
                    .onFailure { LanLog.w("TransferServer 启动 NSD 广告异常（不影响接收服务）", it) }
            }
        }
        return true
    }

    /** 停止监听：注销 NSD 广告、关闭 ServerSocket、在途连接与线程池，并作废全部会话资源。 */
    fun stop() {
        val wasRunning: Boolean
        synchronized(lock) {
            val socket = serverSocket
            serverSocket = null
            acceptThread = null
            boundPort = 0
            wasRunning = socket != null
            if (socket != null) {
                runCatching { socket.close() }
                executor?.shutdownNow()
                executor = null
            }
            // 与 start() 的广告请求共用同一把锁：先 start 后 stop 不会残留广告，反之亦然。
            runCatching { advertiser.stop() }
                .onFailure { LanLog.w("TransferServer 停止 NSD 广告异常", it) }
        }
        if (wasRunning) {
            for (client in openSockets) runCatching { client.close() }
            openSockets.clear()
            table.abandonAll()
        }
    }

    // MARK: - 连接处理

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (true) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                break
            }
            val remote = client.inetAddress?.hostAddress.orEmpty()
            if (!Pairing.isLocalHost(remote)) {
                runCatching { client.close() }
                continue
            }
            openSockets.add(client)
            try {
                pool.execute {
                    try {
                        handleConnection(client)
                    } finally {
                        openSockets.remove(client)
                        runCatching { client.close() }
                    }
                }
            } catch (e: RejectedExecutionException) {
                // stop() 与 accept() 的竞态：线程池已 shutdownNow，丢弃这个刚接入的连接；
                // 不能把 RejectedExecutionException 抛到 accept 线程（未捕获异常会崩进程）。
                openSockets.remove(client)
                runCatching { client.close() }
            }
        }
    }

    /** 单连接：读到一条完整请求 → 路由 → 回包 → 关连接（`Connection: close`）。 */
    private fun handleConnection(client: Socket) {
        val input = BufferedInputStream(client.getInputStream(), READ_CHUNK_BYTES)
        val output = client.getOutputStream()
        val buffer = ByteArray(TransferHttp.MAXIMUM_HEADER_BYTES + TransferHttp.MAXIMUM_BODY_BYTES + READ_CHUNK_BYTES)
        var length = 0
        while (true) {
            when (val outcome = TransferHttp.parse(buffer, length)) {
                is TransferHttp.ParseOutcome.Parsed -> {
                    writeResponse(output, route(outcome.request))
                    return
                }

                is TransferHttp.ParseOutcome.Incomplete -> {
                    // 声明的 body 远小于实际流入字节时兜底回 413，避免缓冲填满死循环。
                    if (length >= buffer.size) {
                        writeResponse(output, plainResponse(STATUS_PAYLOAD_TOO_LARGE))
                        return
                    }
                    val read = try {
                        input.read(buffer, length, buffer.size - length)
                    } catch (e: IOException) {
                        -1
                    }
                    if (read <= 0) return
                    length += read
                }

                is TransferHttp.ParseOutcome.TooLarge -> {
                    writeResponse(output, plainResponse(STATUS_PAYLOAD_TOO_LARGE))
                    return
                }

                is TransferHttp.ParseOutcome.Malformed -> {
                    writeResponse(output, plainResponse(STATUS_BAD_REQUEST))
                    return
                }
            }
        }
    }

    // MARK: - 路由

    /** 路由与回包字节。鉴权失败等路由级错误回明文 `{}`（同 Mac 端行为）。 */
    private fun route(request: TransferHttpRequest): ByteArray {
        val pairing = settings.paired ?: return plainResponse(STATUS_UNAUTHORIZED)
        if (request.method != METHOD_POST) return plainResponse(STATUS_METHOD_NOT_ALLOWED)
        val path = request.path
        if (path != TransferProtocol.ROUTE_ANNOUNCE &&
            path != TransferProtocol.ROUTE_CHUNK &&
            path != TransferProtocol.ROUTE_FINISH
        ) {
            return plainResponse(STATUS_NOT_FOUND)
        }
        val token = request.authorizationToken
        if (token == null || token != pairing.token) return plainResponse(STATUS_UNAUTHORIZED)

        val key = TransferCrypto.deriveKey(pairing)
        val plaintext = TransferCrypto.open(request.body.decodeToString(), key, request.target)
            ?: return plainResponse(STATUS_BAD_REQUEST)

        val status: Int
        val wire: String
        when (path) {
            TransferProtocol.ROUTE_ANNOUNCE -> {
                val metadata = decodeMetadata(plaintext)
                if (metadata == null) {
                    status = STATUS_BAD_REQUEST
                    wire = TransferJSON.error("malformed announce")
                } else {
                    when (val result = table.announce(metadata)) {
                        is TransferAnnounceResult.Accepted -> {
                            status = STATUS_OK
                            wire = TransferJSON.announce(accepted = true, reason = null)
                        }

                        is TransferAnnounceResult.Rejected -> {
                            status = STATUS_OK
                            wire = TransferJSON.announce(accepted = false, reason = result.reason)
                        }

                        is TransferAnnounceResult.Malformed -> {
                            status = STATUS_BAD_REQUEST
                            wire = TransferJSON.error(result.reason)
                        }
                    }
                }
            }

            TransferProtocol.ROUTE_CHUNK -> {
                when (table.chunk(request.query["sid"], request.query["seq"]?.toIntOrNull(), plaintext)) {
                    TransferChunkResult.Ok -> {
                        status = STATUS_OK
                        wire = TransferJSON.status()
                    }

                    TransferChunkResult.Bad -> {
                        status = STATUS_BAD_REQUEST
                        wire = TransferJSON.error("bad chunk")
                    }

                    TransferChunkResult.Unknown -> {
                        status = STATUS_BAD_REQUEST
                        wire = TransferJSON.error("unknown session")
                    }

                    TransferChunkResult.WriteFailed -> {
                        status = STATUS_SERVER_ERROR
                        wire = TransferJSON.error("write failed")
                    }
                }
            }

            else -> {
                when (val result = table.finish(request.query["sid"])) {
                    is TransferFinishResult.Completed -> {
                        store.appendRecord(
                            TransferRecord(
                                id = result.metadata.id,
                                direction = TransferRecord.DIRECTION_RECEIVED,
                                kind = result.metadata.kind,
                                name = result.fileName,
                                size = result.metadata.size,
                                at = System.currentTimeMillis() / 1000.0,
                                path = result.path,
                                peer = TransferProtocol.PEER_MAC,
                                status = TransferRecord.STATUS_DONE,
                            )
                        )
                        postReceivedNotification(result.metadata.kind, result.fileName)
                        if (result.metadata.kind == TransferProtocol.KIND_TEXT) {
                            copyTextToClipboard(File(result.path))
                        }
                        status = STATUS_OK
                        wire = TransferJSON.finish(result.path)
                    }

                    TransferFinishResult.ChecksumMismatch -> {
                        status = STATUS_GONE
                        wire = TransferJSON.error("checksum mismatch")
                    }

                    TransferFinishResult.Unknown -> {
                        status = STATUS_BAD_REQUEST
                        wire = TransferJSON.error("unknown session")
                    }

                    TransferFinishResult.Failed -> {
                        status = STATUS_SERVER_ERROR
                        wire = TransferJSON.error("finalize failed")
                    }
                }
            }
        }

        // 处理结果（含 400/410）也走加密回包；AAD 与请求目标相同（协议 §2）。
        val sealed = TransferCrypto.seal(wire.toByteArray(Charsets.UTF_8), key, request.target)
        return TransferHttp.responseBytes(status, sealed.toByteArray(Charsets.UTF_8))
    }

    private fun decodeMetadata(body: ByteArray): TransferMetadata? =
        runCatching {
            JsonCodec.json.decodeFromString(TransferMetadata.serializer(), body.decodeToString())
        }.getOrNull()

    private fun writeResponse(output: java.io.OutputStream, bytes: ByteArray) {
        runCatching {
            output.write(bytes)
            output.flush()
        }
    }

    private fun plainResponse(status: Int): ByteArray =
        TransferHttp.responseBytes(status, "{}".toByteArray(Charsets.UTF_8))

    // MARK: - 通知与剪贴板

    /** 接收完成通知：POST_NOTIFICATIONS 未授权时静默（权限由骨架 manifest 申明）。 */
    private fun postReceivedNotification(kind: String, name: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        TransferChannels.ensure(context)
        val title = if (kind == TransferProtocol.KIND_TEXT) {
            L10n.t(zh = "收到文本", en = "Text received")
        } else {
            L10n.t(zh = "收到文件", en = "File received")
        }
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_TRANSFER, true)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, TransferChannels.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(name)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java)?.notify(name.hashCode(), notification)
    }

    /** 文本片段（kind=text）读内容入系统剪贴板（协议 §4）。 */
    private fun copyTextToClipboard(file: File) {
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java) ?: return
        mainHandler.post {
            runCatching {
                clipboard.setPrimaryClip(ClipData.newPlainText("Luma", text))
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        private const val THREAD_ACCEPT = "luma-transfer-accept"
        private const val THREAD_CONNECTION = "luma-transfer-conn"
        private const val READ_CHUNK_BYTES = 64 * 1024
        private const val METHOD_POST = "POST"
        private const val STATUS_OK = 200
        private const val STATUS_BAD_REQUEST = 400
        private const val STATUS_UNAUTHORIZED = 401
        private const val STATUS_NOT_FOUND = 404
        private const val STATUS_METHOD_NOT_ALLOWED = 405
        private const val STATUS_GONE = 410
        private const val STATUS_PAYLOAD_TOO_LARGE = 413
        private const val STATUS_SERVER_ERROR = 500
    }
}

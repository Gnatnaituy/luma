package app.luma.android.feature.twofactor

import android.content.Context
import app.luma.android.core.crypto.SecretBox
import app.luma.android.core.json.JsonCodec
import app.luma.android.core.l10n.L10n
import app.luma.android.core.store.FileStore
import app.luma.android.sync.RecordMeta
import app.luma.android.sync.SyncProtocol
import app.luma.android.sync.SyncRecord
import app.luma.android.sync.SyncableStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID

// MARK: - 账户模型

/**
 * 两步验证账户（协议 §5 `twofactor.accounts` payload 字段与 Mac 端完全一致）。
 *
 * `id` 为小写 UUID 字符串；`createdAt` 为 epoch 秒。
 */
@Serializable
data class TwoFactorAccount(
    val id: String,
    val issuer: String,
    val name: String,
    val algorithm: TOTPAlgorithm = TOTPAlgorithm.sha1,
    val digits: Int = 6,
    val period: Int = 30,
    val createdAt: Double,
) {
    constructor(id: String, draft: TwoFactorAccountDraft, createdAt: Double) : this(
        id = id,
        issuer = draft.issuer,
        name = draft.name,
        algorithm = draft.algorithm,
        digits = draft.digits,
        period = draft.period,
        createdAt = createdAt,
    )

    /** 列表主标题：优先发行方，没有发行方时退回账户名。 */
    val title: String
        get() = issuer.ifEmpty { name }

    /** 副标题：发行方与账户名相同时不重复展示。 */
    val subtitle: String
        get() = if (issuer.isEmpty() || issuer == name) "" else name

    val detailText: String
        get() = L10n.t(
            "${algorithm.title} · $digits 位 · $period 秒",
            "${algorithm.title} · $digits digits · ${period}s",
        )

    val initial: String
        get() = title.take(1).uppercase()

    fun matches(query: String): Boolean {
        val value = query.lowercase()
        return issuer.lowercase().contains(value) ||
            name.lowercase().contains(value) ||
            detailText.lowercase().contains(value)
    }
}

/** add 的四种结果，照抄 Mac 端 `TwoFactorStore.AddOutcome`。 */
sealed interface TwoFactorAddOutcome {
    data class Added(val account: TwoFactorAccount) : TwoFactorAddOutcome

    /** 账户已存在但密钥丢失，这次把密钥补了回来。 */
    data class Restored(val account: TwoFactorAccount) : TwoFactorAddOutcome
    data class Duplicate(val account: TwoFactorAccount) : TwoFactorAddOutcome
    data object Failed : TwoFactorAddOutcome
}

// MARK: - 密钥表

/**
 * 密钥存储通道（对应 Mac 端 `TwoFactorSecretStoring`）。
 * Android 生产实现是 [SecretBoxTwoFactorSecretStore]（SecretBox 加密落盘），测试用 [InMemoryTwoFactorSecretStore]。
 */
interface TwoFactorSecretStoring {
    fun secret(id: String): String
    fun setSecret(secret: String, id: String): Boolean
    fun removeSecret(id: String): Boolean

    /** 当前存有密钥的 id 全集（同步数据集构建用）。 */
    fun allIds(): Set<String>

    /** 密钥表当前是否可读；不可用时写入必须失败，而不是用空表覆盖已有密钥。 */
    val isAvailable: Boolean
}

/** 测试与预览用的内存密钥表。 */
class InMemoryTwoFactorSecretStore : TwoFactorSecretStoring {
    private val values = mutableMapOf<String, String>()

    override val isAvailable: Boolean
        get() = true

    override fun secret(id: String): String = values[id] ?: ""

    override fun setSecret(secret: String, id: String): Boolean {
        if (secret.isEmpty()) return removeSecret(id)
        values[id] = secret
        return true
    }

    override fun removeSecret(id: String): Boolean {
        values.remove(id)
        return true
    }

    override fun allIds(): Set<String> = values.keys.toSet()
}

/** 密钥表（`{账户 id: Base32}`）的磁盘字节编解码；独立暴露供 JVM 单测覆盖。 */
object TwoFactorSecretArchive {
    private val SERIALIZER = MapSerializer(String.serializer(), String.serializer())

    fun encode(secrets: Map<String, String>): ByteArray =
        JsonCodec.json.encodeToString(SERIALIZER, secrets).toByteArray(Charsets.UTF_8)

    /** 解码失败返回 null；无法解析成 UUID 的键跳过而不是让整包失败。 */
    fun decode(bytes: ByteArray): Map<String, String>? {
        if (bytes.isEmpty()) return null
        return try {
            JsonCodec.json.decodeFromString(SERIALIZER, bytes.decodeToString())
                .filterKeys { it.toUuidOrNull() != null }
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * 密钥表：`Map<UUID, Base32>` 经 [SecretBox]（AES-256-GCM，密钥在 Android Keystore）
 * 加密落盘 `twofactor-secrets.bin`；整表常驻内存（内存缓存）。
 *
 * 语义照抄 Mac 端 `KeychainTwoFactorSecretStore`：
 * - 文件缺失 → 空表、可用；
 * - 解密失败 / Keystore 不可用 → 不可用，写入一律失败（防止用空表覆盖已有密钥）；
 * - id 不存在时 set 空串 / remove 都是成功空操作。
 */
class SecretBoxTwoFactorSecretStore(context: Context) : TwoFactorSecretStoring {

    private val box = SecretBox(context, FILE_NAME)

    /** 与 SecretBox 相同的落盘路径，用于区分「无文件」与「解密失败」。 */
    private val targetFile = File(File(context.filesDir, FileStore.DIR_NAME), FILE_NAME)

    private val lock = Any()
    private var cached: MutableMap<String, String>? = null
    private var failedToLoad = false

    override val isAvailable: Boolean
        get() = synchronized(lock) { cached != null || !failedToLoad }

    override fun secret(id: String): String = synchronized(lock) { table()[id] ?: "" }

    override fun setSecret(secret: String, id: String): Boolean = synchronized(lock) {
        if (!isAvailable) return false
        val values = table().toMutableMap()
        if (secret.isEmpty()) {
            if (!values.containsKey(id)) return true
            values.remove(id)
        } else {
            values[id] = secret
        }
        persist(values)
    }

    override fun removeSecret(id: String): Boolean = synchronized(lock) {
        if (!isAvailable) return false
        val values = table().toMutableMap()
        if (!values.containsKey(id)) return true
        values.remove(id)
        persist(values)
    }

    override fun allIds(): Set<String> = synchronized(lock) { table().keys.toSet() }

    private fun table(): MutableMap<String, String> {
        cached?.let { return it }
        if (!targetFile.isFile) {
            cached = mutableMapOf()
            failedToLoad = false
            return cached!!
        }
        val bytes = try {
            box.read()
        } catch (e: SecretBox.SecretBoxUnavailableException) {
            null
        }
        if (bytes == null) {
            // 不缓存空结果：解密成功后的下一次读取会重新尝试。
            failedToLoad = true
            return mutableMapOf()
        }
        val decoded = TwoFactorSecretArchive.decode(bytes)
        if (decoded == null) {
            failedToLoad = true
            return mutableMapOf()
        }
        cached = decoded.toMutableMap()
        failedToLoad = false
        return cached!!
    }

    private fun persist(values: MutableMap<String, String>): Boolean {
        return try {
            box.write(TwoFactorSecretArchive.encode(values))
            cached = values
            failedToLoad = false
            true
        } catch (e: Exception) {
            // Keystore/IO 故障：如实向调用方报失败，内存表保持旧值。
            false
        }
    }

    companion object {
        internal const val FILE_NAME = "twofactor-secrets.bin"
    }
}

// MARK: - 模块偏好

/** 模块内偏好通道；生产实现落盘 `twofactor-sync-prefs.json`。 */
interface TwoFactorPrefsStore {
    /** 「同步两步验证密钥」开关，默认 false（协议 §5）。 */
    var syncSecretsEnabled: Boolean

    /** 只显示验证码占位符的开关（复制仍可用），默认 false。 */
    var hidesCodes: Boolean
}

/** 测试用的内存偏好。 */
class InMemoryTwoFactorPrefs(
    override var syncSecretsEnabled: Boolean = false,
    override var hidesCodes: Boolean = false,
) : TwoFactorPrefsStore

/** 模块偏好的磁盘形态（`twofactor-sync-prefs.json`）。 */
@Serializable
data class TwoFactorPrefsData(
    val syncSecretsEnabled: Boolean = false,
    val hidesCodes: Boolean = false,
)

/**
 * 模块偏好（FileStore 落盘 `twofactor-sync-prefs.json`）。
 * 字段名 `syncSecretsEnabled` 是协议开关的持久化名。
 */
class TwoFactorSyncPrefs(context: Context) :
    FileStore<TwoFactorPrefsData>(context, FILE_NAME), TwoFactorPrefsStore {

    private var cached: TwoFactorPrefsData = load(TwoFactorPrefsData())

    override fun encode(value: TwoFactorPrefsData): ByteArray = encodePrefs(value)

    override fun decode(bytes: ByteArray): TwoFactorPrefsData? = decodePrefs(bytes)

    override var syncSecretsEnabled: Boolean
        get() = cached.syncSecretsEnabled
        set(value) {
            cached = cached.copy(syncSecretsEnabled = value)
            save(cached)
        }

    override var hidesCodes: Boolean
        get() = cached.hidesCodes
        set(value) {
            cached = cached.copy(hidesCodes = value)
            save(cached)
        }

    companion object {
        internal const val FILE_NAME = "twofactor-sync-prefs.json"

        /** 偏好快照的磁盘字节编解码；独立暴露供 JVM 单测覆盖持久化语义。 */
        internal fun encodePrefs(value: TwoFactorPrefsData): ByteArray =
            JsonCodec.json.encodeToString(TwoFactorPrefsData.serializer(), value)
                .toByteArray(Charsets.UTF_8)

        internal fun decodePrefs(bytes: ByteArray): TwoFactorPrefsData? =
            try {
                JsonCodec.json.decodeFromString(TwoFactorPrefsData.serializer(), bytes.decodeToString())
            } catch (e: Exception) {
                null
            }
    }
}

// MARK: - 账户落盘通道

/** 账户元数据的落盘通道；生产实现走 FileStore（`twofactor-accounts.json`）。 */
interface TwoFactorAccountsIO {
    fun loadAccounts(): List<TwoFactorAccount>
    fun saveAccounts(accounts: List<TwoFactorAccount>)
}

/** 账户元数据 FileStore 持久化（`filesDir/luma/twofactor-accounts.json`）。 */
class TwoFactorAccountsFileStore(context: Context) :
    FileStore<List<TwoFactorAccount>>(context, FILE_NAME), TwoFactorAccountsIO {

    private val loaded: List<TwoFactorAccount> = load(emptyList())

    override fun encode(value: List<TwoFactorAccount>): ByteArray = encodeAccounts(value)

    override fun decode(bytes: ByteArray): List<TwoFactorAccount>? = decodeAccounts(bytes)

    override fun loadAccounts(): List<TwoFactorAccount> = loaded

    override fun saveAccounts(accounts: List<TwoFactorAccount>) {
        save(accounts)
    }

    companion object {
        internal const val FILE_NAME = "twofactor-accounts.json"

        /** 账户快照的磁盘字节编解码；独立暴露供 JVM 单测覆盖持久化语义。 */
        internal fun encodeAccounts(value: List<TwoFactorAccount>): ByteArray =
            JsonCodec.json.encodeToString(ListSerializer(TwoFactorAccount.serializer()), value)
                .toByteArray(Charsets.UTF_8)

        internal fun decodeAccounts(bytes: ByteArray): List<TwoFactorAccount>? =
            try {
                JsonCodec.json.decodeFromString(
                    ListSerializer(TwoFactorAccount.serializer()),
                    bytes.decodeToString(),
                )
            } catch (e: Exception) {
                null
            }
    }
}

// MARK: - 账户存储（twofactor.accounts 数据集）

/**
 * 两步验证账户存储，完整移植 Mac 端 `TwoFactorStore`：
 *
 * - 账户列表经 [TwoFactorAccountsFileStore] 落盘；
 * - 密钥经共享的 [TwoFactorSecretStoring] 加密落盘；
 * - 同一周期同参数直接复用验证码缓存（codeCache 语义与 Mac 一致）；
 * - add 去重：同密钥 → duplicate；同 issuer+name 无密钥 → orphan 补写 restored；
 * - [SyncableStore]：管理 `twofactor.accounts` 数据集；密钥数据集由配对的
 *   [TwoFactorSecretStore] 管理，本地密钥变更会转发给它打写戳（开关关闭时不参与）。
 */
class TwoFactorStore(
    private val io: TwoFactorAccountsIO,
    private val secrets: TwoFactorSecretStoring,
    private val secretSync: TwoFactorSecretStore? = null,
    private val now: () -> Double = { System.currentTimeMillis() / 1000.0 },
) : SyncableStore {

    /** Android 生产构造（整合代理接线用）：与密钥数据集店共享同一密钥表。 */
    constructor(context: Context, secretSync: TwoFactorSecretStore? = null) : this(
        io = TwoFactorAccountsFileStore(context),
        secrets = secretSync?.secretTable ?: SecretBoxTwoFactorSecretStore(context),
        secretSync = secretSync,
    )

    init {
        secretSync?.bindAccounts(this)
    }

    private val lock = Any()
    private var accountsList: MutableList<TwoFactorAccount> = io.loadAccounts().toMutableList()
    private val codeCache = HashMap<String, CachedCode>()

    private data class CachedCode(
        val counter: ULong,
        val algorithm: TOTPAlgorithm,
        val digits: Int,
        val period: Int,
        val code: String,
    )

    override val datasetKey: String = DATASET_ACCOUNTS

    override var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)? =
        null

    val accounts: List<TwoFactorAccount>
        get() = synchronized(lock) { accountsList.toList() }

    val isEmpty: Boolean
        get() = accounts.isEmpty()

    /** 密钥表当前读不到（Keystore 异常等）。此时缺失密钥不等于账户损坏。 */
    val secretsUnavailable: Boolean
        get() = !secrets.isAvailable

    val missingSecretCount: Int
        get() = accounts.count { !hasSecret(it) }

    fun accounts(query: String): List<TwoFactorAccount> {
        val value = query.trim().lowercase()
        val all = accounts
        if (value.isEmpty()) return all
        return all.filter { it.matches(value) }
    }

    // MARK: 密钥与验证码

    fun secret(account: TwoFactorAccount): String? = synchronized(lock) { secretLocked(account) }

    fun hasSecret(account: TwoFactorAccount): Boolean = secret(account) != null

    /** 当前周期的验证码。同一周期内复用缓存，倒计时刷新不会反复计算 HMAC。 */
    fun code(account: TwoFactorAccount, at: Double = now()): String? {
        val stored = secret(account) ?: return null
        val key = Base32.decode(stored) ?: return null
        val counter = TotpGenerator.counter(at, account.period)
        synchronized(lock) {
            val cached = codeCache[account.id]
            if (cached != null &&
                cached.counter == counter &&
                cached.algorithm == account.algorithm &&
                cached.digits == account.digits &&
                cached.period == account.period
            ) {
                return cached.code
            }
        }
        val generated = TotpGenerator.hotp(key, counter, account.algorithm, account.digits)
        synchronized(lock) {
            codeCache[account.id] = CachedCode(
                counter = counter,
                algorithm = account.algorithm,
                digits = account.digits,
                period = account.period,
                code = generated,
            )
        }
        return generated
    }

    fun remainingSeconds(account: TwoFactorAccount, at: Double = now()): Int =
        TotpGenerator.remainingSeconds(account.period, at)

    /** 剩余时间不足时把验证码与倒计时环标红（Mac 默认 ≤5 秒）。 */
    fun isExpiring(account: TwoFactorAccount, at: Double = now()): Boolean =
        remainingSeconds(account, at) <= EXPIRING_SECONDS

    // MARK: 增删改

    fun add(draft: TwoFactorAccountDraft, createdAt: Double = now()): TwoFactorAddOutcome {
        val value = draft.validated().draftOrNull ?: return TwoFactorAddOutcome.Failed
        var fireAccounts: Set<String>? = null
        var fireSecrets: Set<String>? = null
        val outcome: TwoFactorAddOutcome
        synchronized(lock) {
            val duplicate = accountsList.firstOrNull { secretLocked(it) == value.normalizedSecret }
            if (duplicate != null) {
                outcome = TwoFactorAddOutcome.Duplicate(duplicate)
            } else {
                // 账户还在、密钥没了（换了存储方式、从备份恢复、密文被清）时补写密钥，
                // 而不是再插一条同名账户。同名账户的标签相同、可互换，取第一个匹配项即可。
                val orphan = accountsList.firstOrNull {
                    !hasSecretLocked(it) && it.issuer == value.issuer && it.name == value.name
                }
                if (orphan != null) {
                    if (!secrets.setSecret(value.normalizedSecret, orphan.id)) {
                        outcome = TwoFactorAddOutcome.Failed
                    } else {
                        val restored = orphan.copy(
                            algorithm = value.algorithm,
                            digits = value.digits,
                            period = value.period,
                        )
                        val index = accountsList.indexOfFirst { it.id == orphan.id }
                        if (index >= 0) accountsList[index] = restored
                        codeCache.remove(orphan.id)
                        persistLocked()
                        fireAccounts = setOf(orphan.id)
                        fireSecrets = setOf(orphan.id)
                        outcome = TwoFactorAddOutcome.Restored(restored)
                    }
                } else {
                    val account = TwoFactorAccount(
                        id = UUID.randomUUID().toString(),
                        draft = value,
                        createdAt = createdAt,
                    )
                    if (!secrets.setSecret(value.normalizedSecret, account.id)) {
                        outcome = TwoFactorAddOutcome.Failed
                    } else {
                        accountsList.add(account)
                        persistLocked()
                        fireAccounts = setOf(account.id)
                        fireSecrets = setOf(account.id)
                        outcome = TwoFactorAddOutcome.Added(account)
                    }
                }
            }
        }
        fireAccounts?.let { changed -> onMutation?.invoke(datasetKey, changed, emptySet()) }
        fireSecrets?.let { changed -> secretSync?.noteSecretMutation(changed, emptySet()) }
        return outcome
    }

    /** 批量添加并汇总结果（文案与 Mac 端 `TwoFactorImportSummary` 一致）。 */
    fun addAll(drafts: List<TwoFactorAccountDraft>, createdAt: Double = now()): TwoFactorImportSummary {
        val summary = TwoFactorImportSummary()
        for (draft in drafts) {
            when (val outcome = add(draft, createdAt)) {
                is TwoFactorAddOutcome.Added -> summary.added.add(outcome.account)
                is TwoFactorAddOutcome.Restored -> summary.restored.add(outcome.account)
                is TwoFactorAddOutcome.Duplicate -> summary.duplicates.add(outcome.account)
                TwoFactorAddOutcome.Failed -> summary.failed += 1
            }
        }
        return summary
    }

    fun update(account: TwoFactorAccount, draft: TwoFactorAccountDraft): Boolean {
        val value = draft.validated().draftOrNull ?: return false
        var secretChanged = false
        var didUpdate = false
        synchronized(lock) {
            val index = accountsList.indexOfFirst { it.id == account.id }
            if (index >= 0) {
                val updated = accountsList[index].copy(
                    issuer = value.issuer,
                    name = value.name,
                    algorithm = value.algorithm,
                    digits = value.digits,
                    period = value.period,
                )
                if (value.normalizedSecret != secretLocked(updated)) {
                    if (!secrets.setSecret(value.normalizedSecret, updated.id)) return false
                    secretChanged = true
                }
                accountsList[index] = updated
                codeCache.remove(updated.id)
                persistLocked()
                didUpdate = true
            }
        }
        if (didUpdate) {
            onMutation?.invoke(datasetKey, setOf(account.id), emptySet())
            if (secretChanged) secretSync?.noteSecretMutation(setOf(account.id), emptySet())
        }
        return didUpdate
    }

    fun remove(account: TwoFactorAccount) {
        var didRemove = false
        var hadSecret = false
        synchronized(lock) {
            if (accountsList.any { it.id == account.id }) {
                didRemove = true
                hadSecret = hasSecretLocked(account)
                accountsList.removeAll { it.id == account.id }
                secrets.removeSecret(account.id)
                codeCache.remove(account.id)
                persistLocked()
            }
        }
        if (!didRemove) return
        onMutation?.invoke(datasetKey, emptySet(), setOf(account.id))
        if (hadSecret) secretSync?.noteSecretMutation(emptySet(), setOf(account.id))
    }

    fun removeAll() {
        var removedIds: List<String> = emptyList()
        var removedSecretIds: List<String> = emptyList()
        synchronized(lock) {
            removedSecretIds = accountsList.filter { hasSecretLocked(it) }.map { it.id }
            removedIds = accountsList.map { it.id }
            for (account in accountsList) secrets.removeSecret(account.id)
            accountsList.clear()
            codeCache.clear()
            persistLocked()
        }
        if (removedIds.isNotEmpty()) {
            onMutation?.invoke(datasetKey, emptySet(), removedIds.toSet())
        }
        if (removedSecretIds.isNotEmpty()) {
            secretSync?.noteSecretMutation(emptySet(), removedSecretIds.toSet())
        }
    }

    // MARK: SyncableStore（契约 §3.6）

    override fun liveIds(): Set<String> = synchronized(lock) { accountsList.map { it.id }.toSet() }

    override fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord {
        val payload = if (isTombstone) {
            JsonObject(emptyMap())
        } else {
            synchronized(lock) { accountsList.firstOrNull { it.id == id } }
                ?.let { accountPayload(it) }
                ?: JsonObject(emptyMap())
        }
        return SyncRecord(
            id = id,
            deviceId = meta.deviceId,
            updatedAt = meta.updatedAt,
            deletedAt = meta.deletedAt,
            payload = payload,
        )
    }

    /** 用合并结果的存活记录全集整体替换账户（协议 §6 应用路径）。 */
    override fun applyRecords(records: List<SyncRecord>) {
        val parsed = records.mapNotNull { accountFromRecord(it) }
        synchronized(lock) {
            accountsList = parsed.toMutableList()
            codeCache.clear()
        }
        io.saveAccounts(parsed)
    }

    /** 账户数据集始终随信封发送。 */
    override fun eligibleForEnvelope(): Boolean = true

    // MARK: 同步 payload 编解码

    /** `twofactor.accounts` payload（字段名与 Mac 端一致）。 */
    internal fun accountPayload(account: TwoFactorAccount): JsonObject = buildJsonObject {
        put("issuer", account.issuer)
        put("name", account.name)
        put("algorithm", account.algorithm.name)
        put("digits", account.digits)
        put("period", account.period)
        put("createdAt", account.createdAt)
    }

    /** 由同步记录还原账户；字段缺失、算法未知或 id 非 UUID 时跳过该记录。 */
    internal fun accountFromRecord(record: SyncRecord): TwoFactorAccount? {
        if (record.deletedAt != null) return null
        val payload = record.payload
        val id = record.id.toUuidOrNull() ?: return null
        val issuer = payload.stringValue("issuer") ?: return null
        val name = payload.stringValue("name") ?: return null
        val algorithmName = payload.stringValue("algorithm") ?: return null
        val algorithm = TOTPAlgorithm.entries.firstOrNull { it.name == algorithmName } ?: return null
        val digits = payload.numberValue("digits")?.toInt() ?: return null
        val period = payload.numberValue("period")?.toInt() ?: return null
        val createdAt = payload.numberValue("createdAt") ?: return null
        return TwoFactorAccount(
            id = id.toString(),
            issuer = issuer,
            name = name,
            algorithm = algorithm,
            digits = digits,
            period = period,
            createdAt = createdAt,
        )
    }

    private fun secretLocked(account: TwoFactorAccount): String? =
        secrets.secret(account.id).ifEmpty { null }

    private fun hasSecretLocked(account: TwoFactorAccount): Boolean = secretLocked(account) != null

    private fun persistLocked() {
        io.saveAccounts(accountsList.toList())
    }

    companion object {
        /** 账户数据集（协议 §5）。 */
        const val DATASET_ACCOUNTS = "twofactor.accounts"

        /** 剩余 ≤5 秒视为临期。 */
        const val EXPIRING_SECONDS = 5
    }
}

// MARK: - 密钥数据集（twofactor.secrets）

/**
 * 两步验证密钥数据集店（契约 §3.6 / 协议 §5）：
 *
 * - `datasetKey = "twofactor.secrets"`，payload 为 `{secret: Base32}`；
 * - [eligibleForEnvelope] 返回本地「同步密钥」开关（`twofactor-sync-prefs.json`
 *   的 `syncSecretsEnabled`，默认 false）；
 * - [applyRecords] 同样检查开关，关闭即忽略（不删除本地密钥）；
 * - liveIds 按账户驱动（照抄 Mac `currentSecrets`）：绑定 [TwoFactorStore] 后
 *   为「有密钥的账户」全集；
 * - 本地密钥变更由 [TwoFactorStore] 经 [noteSecretMutation] 转发；开关关闭时
 *   密钥不参与同步（协议 §5）。
 */
class TwoFactorSecretStore(
    private val prefs: TwoFactorPrefsStore,
    private val table: TwoFactorSecretStoring,
) : SyncableStore {

    /** Android 生产构造（整合代理接线用）。 */
    constructor(context: Context) : this(
        prefs = TwoFactorSyncPrefs(context),
        table = SecretBoxTwoFactorSecretStore(context),
    )

    override val datasetKey: String = SyncProtocol.TWOFACTOR_SECRETS_DATASET

    override var onMutation: ((datasetKey: String, changed: Set<String>, removed: Set<String>) -> Unit)? =
        null

    /** 密钥表（与 [TwoFactorStore] 共享同一实例）。 */
    val secretTable: TwoFactorSecretStoring
        get() = table

    /** 「同步两步验证密钥」开关（模块内持久化，默认关闭）。 */
    var syncSecretsEnabled: Boolean
        get() = prefs.syncSecretsEnabled
        set(value) {
            prefs.syncSecretsEnabled = value
        }

    /** UI 的「隐藏验证码」开关同样落在模块偏好里。 */
    var hidesCodes: Boolean
        get() = prefs.hidesCodes
        set(value) {
            prefs.hidesCodes = value
        }

    /** 绑定账户数据集店后按「有密钥的账户」计算 liveIds。 */
    @Volatile
    internal var accountsSource: TwoFactorStore? = null

    internal fun bindAccounts(source: TwoFactorStore) {
        accountsSource = source
    }

    override fun liveIds(): Set<String> {
        val source = accountsSource
        if (source != null) {
            return source.accounts
                .filter { table.secret(it.id).isNotEmpty() }
                .map { it.id }
                .toSet()
        }
        return table.allIds().filter { table.secret(it).isNotEmpty() }.toSet()
    }

    override fun buildRecord(id: String, meta: RecordMeta, isTombstone: Boolean): SyncRecord {
        val payload = if (isTombstone) {
            JsonObject(emptyMap())
        } else {
            table.secret(id).takeIf { it.isNotEmpty() }
                ?.let { secret -> buildJsonObject { put("secret", secret) } }
                ?: JsonObject(emptyMap())
        }
        return SyncRecord(
            id = id,
            deviceId = meta.deviceId,
            updatedAt = meta.updatedAt,
            deletedAt = meta.deletedAt,
            payload = payload,
        )
    }

    /**
     * 应用合并结果的存活记录全集：开关关闭时静默忽略；打开时逐条写回密钥，
     * 合并结果里消失的本地密钥一并移除（墓碑删除语义，协议 §6）。
     */
    override fun applyRecords(records: List<SyncRecord>) {
        if (!syncSecretsEnabled) return
        val applied = mutableSetOf<String>()
        for (record in records) {
            if (record.id.toUuidOrNull() == null) continue
            val secret = record.payload.stringValue("secret") ?: continue
            if (table.setSecret(secret, record.id)) {
                applied.add(record.id)
            }
        }
        for (id in table.allIds()) {
            if (id !in applied) table.removeSecret(id)
        }
    }

    override fun eligibleForEnvelope(): Boolean = syncSecretsEnabled

    /** TwoFactorStore 本地密钥变更后的写戳；开关关闭时密钥不参与同步（协议 §5）。 */
    internal fun noteSecretMutation(changed: Set<String>, removed: Set<String>) {
        if (!syncSecretsEnabled) return
        if (changed.isEmpty() && removed.isEmpty()) return
        onMutation?.invoke(datasetKey, changed, removed)
    }
}

// MARK: - 批量导入汇总

/** 批量导入的结果；文案与 Mac 端 `TwoFactorImportSummary` 逐句一致。 */
class TwoFactorImportSummary {
    val added = mutableListOf<TwoFactorAccount>()

    /** 账户本来就在、这次只补回了密钥的账户。 */
    val restored = mutableListOf<TwoFactorAccount>()
    val duplicates = mutableListOf<TwoFactorAccount>()
    var failed: Int = 0

    val isEmpty: Boolean
        get() = added.isEmpty() && restored.isEmpty() && duplicates.isEmpty() && failed == 0

    /** 一个都没写进去（全部重复或全部失败）时按错误样式展示。 */
    val isProblem: Boolean
        get() = added.isEmpty() && restored.isEmpty()

    val message: String
        get() {
            val parts = mutableListOf<String>()
            if (added.size == 1) {
                parts.add(L10n.t("已添加「${added.first().title}」", "Added \"${added.first().title}\""))
            } else if (added.isNotEmpty()) {
                parts.add(L10n.t("已添加 ${added.size} 个账户", "Added ${added.size} accounts"))
            }
            if (restored.isNotEmpty()) {
                parts.add(L10n.t(
                    "已补回 ${restored.size} 个账户的密钥",
                    "Restored secrets for ${restored.size} accounts",
                ))
            }
            if (duplicates.isNotEmpty()) {
                val titles = duplicates.map { it.title }
                val shown = titles.take(3).joinToString(L10n.t("、", ", "))
                val suffix = if (titles.size > 3) L10n.t(" 等", " and others") else ""
                parts.add(L10n.t(
                    "${duplicates.size} 个密钥已存在：$shown$suffix",
                    "${duplicates.size} already added: $shown$suffix",
                ))
            }
            if (failed > 0) {
                parts.add(L10n.t("$failed 个无法保存", "$failed could not be saved"))
            }
            return parts.joinToString(L10n.t("；", "; "))
        }
}

// MARK: - JSON 帮助

private fun JsonObject.stringValue(name: String): String? =
    this[name]?.jsonPrimitive?.contentOrNull

private fun JsonObject.numberValue(name: String): Double? =
    this[name]?.jsonPrimitive?.doubleOrNull

/** 解析 UUID；非法输入返回 null（Mac 端 `UUID(uuidString:)` 的 nil 语义）。 */
internal fun String.toUuidOrNull(): UUID? = try {
    UUID.fromString(this)
} catch (e: IllegalArgumentException) {
    null
}

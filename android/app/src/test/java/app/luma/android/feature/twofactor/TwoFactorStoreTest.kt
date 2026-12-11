package app.luma.android.feature.twofactor

import app.luma.android.sync.RecordMeta
import app.luma.android.sync.SyncRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * 账户存储与两个 SyncableStore 的行为测试（JVM 纯逻辑，无 Android 依赖）：
 *
 * - add 去重 / orphan 补写 restored / update / remove / removeAll；
 * - 验证码缓存与密钥缺失报告；
 * - `twofactor.accounts` / `twofactor.secrets` 的 buildRecord payload 字段名断言
 *   与 applyRecords round-trip；
 * - 密钥数据集的开关（默认关）与写戳转发（契约 §3.6 / 协议 §5）。
 */
class TwoFactorStoreTest {

    // ---- 测试替身 ----

    private class MemoryAccountsIO : TwoFactorAccountsIO {
        var saved: List<TwoFactorAccount> = emptyList()
        var saveCount = 0
        override fun loadAccounts(): List<TwoFactorAccount> = saved
        override fun saveAccounts(accounts: List<TwoFactorAccount>) {
            saved = accounts
            saveCount++
        }
    }

    /** 模拟 Keystore 异常：读不到密钥，写入必须失败。 */
    private class UnavailableSecretStore : TwoFactorSecretStoring {
        override val isAvailable: Boolean = false
        override fun secret(id: String): String = ""
        override fun setSecret(secret: String, id: String): Boolean = false
        override fun removeSecret(id: String): Boolean = false
        override fun allIds(): Set<String> = emptySet()
    }

    private fun newStore(
        io: MemoryAccountsIO = MemoryAccountsIO(),
        secrets: TwoFactorSecretStoring = InMemoryTwoFactorSecretStore(),
        secretSync: TwoFactorSecretStore? = null,
    ): TwoFactorStore = TwoFactorStore(io = io, secrets = secrets, secretSync = secretSync)

    // ---- 增删改与验证码 ----

    @Test
    fun addGeneratesPersistsAndDedupes() {
        val io = MemoryAccountsIO()
        val secrets = InMemoryTwoFactorSecretStore()
        val store = newStore(io, secrets)
        assertTrue("a fresh store has no accounts", store.accounts.isEmpty())

        val draft = TwoFactorAccountDraft(
            issuer = "GitHub",
            name = "alice@example.com",
            secret = "gezd-gnbv gy3tqojq gezdgnbvgy3tqojq",
            algorithm = TOTPAlgorithm.sha1,
            digits = 6,
            period = 30,
        )
        val account = (store.add(draft, createdAt = 100.0) as TwoFactorAddOutcome.Added).account
        assertEquals("GitHub", account.issuer)
        assertEquals("alice@example.com", account.name)
        assertEquals("the issuer is the title", "GitHub", account.title)
        assertEquals("alice@example.com", account.subtitle)
        assertEquals("G", account.initial)
        assertEquals(
            "the secret is normalized before storage",
            "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
            store.secret(account),
        )
        assertTrue(store.hasSecret(account))

        // T=59 对应 RFC 4226 counter 1 的向量码。
        assertEquals("the store generates the RFC 4226 vector code", "287082", store.code(account, at = 59.0))
        assertEquals("the cached code is stable", "287082", store.code(account, at = 59.0))
        assertEquals(1, store.remainingSeconds(account, at = 59.0))
        assertTrue("one second left is expiring", store.isExpiring(account, at = 59.0))
        assertFalse("twenty seconds left is not expiring", store.isExpiring(account, at = 40.0))
        assertEquals(0, store.missingSecretCount)

        // 相同密钥不会重复添加。
        assertEquals(TwoFactorAddOutcome.Duplicate(account), store.add(draft))
        assertEquals(1, store.accounts.size)

        // 搜索。
        assertEquals(1, store.accounts("git").size)
        assertEquals(1, store.accounts("ALICE").size)
        assertEquals(0, store.accounts("nothing").size)

        // 重新载入：元数据来自 io，密钥来自密钥存储。
        val reloaded = newStore(io, secrets)
        assertEquals("accounts survive a relaunch", 1, reloaded.accounts.size)
        assertEquals(
            "secrets survive a relaunch",
            "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
            reloaded.secret(reloaded.accounts.first()),
        )
    }

    @Test
    fun updateAppliesEditsAndInvalidatesCodeCache() {
        val io = MemoryAccountsIO()
        val secrets = InMemoryTwoFactorSecretStore()
        val store = newStore(io, secrets)
        val account = (
            store.add(TwoFactorAccountDraft("GitHub", "alice", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")) as
                TwoFactorAddOutcome.Added
            ).account
        assertEquals("287082", store.code(account, at = 59.0))

        // 换成 RFC 6238 的 SHA-256 种子（32 字节）。
        val editDraft = TwoFactorAccountDraft(
            issuer = "GitHub",
            name = "bob@example.com",
            secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA",
            algorithm = TOTPAlgorithm.sha256,
            digits = 8,
            period = 30,
        )
        assertTrue("editing succeeds", store.update(account, editDraft))
        val updated = store.accounts.single()
        assertEquals("bob@example.com", updated.name)
        assertEquals(TOTPAlgorithm.sha256, updated.algorithm)
        assertEquals(8, updated.digits)
        assertEquals("the code follows the new algorithm", "46119246", store.code(updated, at = 59.0))

        // 元数据与密钥都落了盘。
        val reloaded = newStore(io, secrets)
        val reloadedAccount = reloaded.accounts.single()
        assertEquals(TOTPAlgorithm.sha256, reloadedAccount.algorithm)
        assertEquals("46119246", reloaded.code(reloadedAccount, at = 59.0))

        // 不存在的账户编辑失败。
        assertFalse(store.update(account.copy(id = "cccccccc-0000-0000-0000-000000000003"), editDraft))
    }

    @Test
    fun removeRemovesAccountAndSecret() {
        val io = MemoryAccountsIO()
        val secrets = InMemoryTwoFactorSecretStore()
        val store = newStore(io, secrets)
        val account = (
            store.add(TwoFactorAccountDraft("GitHub", "alice", "JBSWY3DPEHPK3PXP")) as
                TwoFactorAddOutcome.Added
            ).account

        store.remove(account)
        assertTrue("the account is removed", store.accounts.isEmpty())
        assertEquals("the secret is removed from the secret store", "", secrets.secret(account.id))
        assertEquals(0, store.missingSecretCount)
        assertTrue(newStore(io, secrets).accounts.isEmpty())

        // 不存在的 remove 是空操作，不抛错。
        store.remove(account)
    }

    @Test
    fun invalidDraftsAreRejectedWithoutSideEffects() {
        val io = MemoryAccountsIO()
        val store = newStore(io, InMemoryTwoFactorSecretStore())
        assertEquals(
            "an invalid secret cannot be added",
            TwoFactorAddOutcome.Failed,
            store.add(TwoFactorAccountDraft("x", "y", "!!")),
        )
        assertEquals(
            "a nameless account cannot be added",
            TwoFactorAddOutcome.Failed,
            store.add(TwoFactorAccountDraft("", "", "JBSWY3DPEHPK3PXP")),
        )
        assertTrue("failed adds do not change the list", store.accounts.isEmpty())
        assertEquals(0, io.saveCount)
    }

    @Test
    fun orphanAccountIsRestoredInsteadOfDuplicated() {
        val io = MemoryAccountsIO()
        val secrets = InMemoryTwoFactorSecretStore()
        val store = newStore(io, secrets)
        val draft = TwoFactorAccountDraft("GitHub", "alice", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")
        val account = (store.add(draft) as TwoFactorAddOutcome.Added).account

        // 模拟密钥丢失：账户元数据还在，密钥表里没有。
        secrets.removeSecret(account.id)
        val restoredStore = newStore(io, secrets)
        val orphan = restoredStore.accounts.first()
        assertFalse("a missing secret entry is detected", restoredStore.hasSecret(orphan))
        assertEquals("missing secrets are counted", 1, restoredStore.missingSecretCount)
        assertNull("a missing secret yields no code", restoredStore.code(orphan, at = 59.0))

        // 重新导入同一份导出：补回密钥，而不是插入重复账户。
        val restored = (restoredStore.add(draft) as TwoFactorAddOutcome.Restored).account
        assertEquals("the existing account is reused", orphan.id, restored.id)
        assertEquals(1, restoredStore.accounts.size)
        assertTrue("the secret is back", restoredStore.hasSecret(orphan))
        assertEquals("the restored secret generates the RFC vector code", "287082", restoredStore.code(orphan, at = 59.0))

        // 再导入一次就是普通重复。
        assertEquals(TwoFactorAddOutcome.Duplicate(orphan), restoredStore.add(draft))

        // 补回时用草稿里的参数刷新元数据（位数/算法可能已经改过）。
        secrets.removeSecret(orphan.id)
        val third = newStore(io, secrets)
        val updatedDraft = TwoFactorAccountDraft(
            issuer = "GitHub",
            name = "alice",
            secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA",
            algorithm = TOTPAlgorithm.sha256,
            digits = 8,
        )
        val refreshed = (third.add(updatedDraft) as TwoFactorAddOutcome.Restored).account
        assertEquals("metadata follows the draft", TOTPAlgorithm.sha256, refreshed.algorithm)
        assertEquals(8, refreshed.digits)
        assertEquals("the refreshed parameters generate the RFC vector code", "46119246", third.code(refreshed, at = 59.0))
    }

    @Test
    fun removeAllClearsAccountsAndSecrets() {
        val io = MemoryAccountsIO()
        val secrets = InMemoryTwoFactorSecretStore()
        val store = newStore(io, secrets)
        store.add(TwoFactorAccountDraft("A", "a", "JBSWY3DPEHPK3PXP"))
        store.add(TwoFactorAccountDraft("B", "b", "MFRGGZDFMZTWQ2LK"))
        assertEquals(2, store.accounts.size)

        store.removeAll()
        assertTrue("clearing removes every account", store.accounts.isEmpty())
        assertEquals("clearing removes every secret", emptySet<String>(), secrets.allIds())
        assertTrue(newStore(io, secrets).accounts.isEmpty())
    }

    @Test
    fun unavailableSecretStoreBlocksWrites() {
        val store = newStore(secrets = UnavailableSecretStore())
        assertTrue("an unreadable secret store is reported", store.secretsUnavailable)
        assertEquals(
            "writes fail while the secret store is unreadable",
            TwoFactorAddOutcome.Failed,
            store.add(TwoFactorAccountDraft("GitHub", "alice", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")),
        )
        assertTrue("nothing is written", store.accounts.isEmpty())

        val summary = store.addAll(listOf(TwoFactorAccountDraft("GitHub", "alice", "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")))
        assertEquals(1, summary.failed)
        assertTrue("the summary reports the failure", summary.isProblem)
    }

    @Test
    fun addAllSummarizesOutcomes() {
        val store = newStore()
        val drafts = listOf(
            TwoFactorAccountDraft("A", "a", "JBSWY3DPEHPK3PXP"),
            TwoFactorAccountDraft("B", "b", "MFRGGZDFMZTWQ2LK"),
        )
        val first = store.addAll(drafts)
        assertEquals(2, first.added.size)
        assertTrue(first.duplicates.isEmpty())
        assertEquals(0, first.failed)
        assertFalse("a clean import is not a problem", first.isProblem)
        assertTrue(first.message.isNotBlank())

        val second = store.addAll(drafts)
        assertTrue("re-importing the same file adds nothing", second.added.isEmpty())
        assertEquals(2, second.duplicates.size)
        assertTrue("an all-duplicate import is reported as a problem", second.isProblem)
        assertEquals("the store keeps exactly one copy of each account", 2, store.accounts.size)
    }

    // ---- twofactor.accounts 数据集 ----

    @Test
    fun accountsDatasetRoundTrip() {
        val source = newStore()
        val account = (
            source.add(
                TwoFactorAccountDraft("GitHub", "alice@example.com", "JBSWY3DPEHPK3PXP"),
                createdAt = 123.5,
            ) as TwoFactorAddOutcome.Added
            ).account

        assertEquals("twofactor.accounts", source.datasetKey)
        assertEquals(setOf(account.id), source.liveIds())
        assertTrue("the accounts dataset always joins the envelope", source.eligibleForEnvelope())

        val meta = RecordMeta(deviceId = "bbbbbbbb-0000-0000-0000-000000000002", updatedAt = 200.0)
        val record = source.buildRecord(account.id, meta, isTombstone = false)

        // payload 字段名断言（协议 §5）。
        assertEquals(
            setOf("issuer", "name", "algorithm", "digits", "period", "createdAt"),
            record.payload.keys.toSet(),
        )
        assertEquals(account.id, record.id)
        assertEquals(meta.deviceId, record.deviceId)
        assertEquals(200.0, record.updatedAt, 0.0)
        assertNull(record.deletedAt)
        assertEquals("GitHub", record.payload["issuer"]!!.jsonPrimitive.content)
        assertEquals("alice@example.com", record.payload["name"]!!.jsonPrimitive.content)
        assertEquals("sha1", record.payload["algorithm"]!!.jsonPrimitive.content)
        assertEquals(6, record.payload["digits"]!!.jsonPrimitive.int)
        assertEquals(30, record.payload["period"]!!.jsonPrimitive.int)
        assertEquals(123.5, record.payload["createdAt"]!!.jsonPrimitive.double, 0.0)

        // 墓碑记录 payload 为空对象。
        val tombstone = source.buildRecord(
            account.id,
            RecordMeta("d", 1.0, deletedAt = 1.0),
            isTombstone = true,
        )
        assertEquals(0, tombstone.payload.size)

        // round-trip：应用到新店，全字段一致；apply 不打写戳。
        val target = newStore()
        var fired = 0
        target.onMutation = { _, _, _ -> fired++ }
        target.applyRecords(listOf(record))
        assertEquals(account, target.accounts.single())
        assertEquals(setOf(account.id), target.liveIds())
        assertEquals("applyRecords 是同步应用，不打写戳", 0, fired)
    }

    @Test
    fun applyRecordsReplacesFullSetAndSkipsInvalidRecords() {
        val source = newStore()
        val good = (
            source.add(TwoFactorAccountDraft("A", "a", "JBSWY3DPEHPK3PXP"), createdAt = 10.0) as
                TwoFactorAddOutcome.Added
            ).account

        val badAlgorithm = SyncRecord(
            id = "aaaaaaaa-0000-0000-0000-000000000001",
            deviceId = "d",
            updatedAt = 10.0,
            payload = buildJsonObject {
                put("issuer", "i")
                put("name", "n")
                put("algorithm", "md5")
                put("digits", 6)
                put("period", 30)
                put("createdAt", 10.0)
            },
        )
        val badId = SyncRecord(
            id = "not-a-uuid",
            deviceId = "d",
            updatedAt = 10.0,
            payload = buildJsonObject {
                put("issuer", "i")
                put("name", "n")
                put("algorithm", "sha1")
                put("digits", 6)
                put("period", 30)
                put("createdAt", 10.0)
            },
        )

        val target = newStore()
        target.add(TwoFactorAccountDraft("Local", "local", "MFRGGZDFMZTWQ2LK"))
        target.applyRecords(
            listOf(
                source.buildRecord(good.id, RecordMeta("d", 10.0), isTombstone = false),
                badAlgorithm,
                badId,
            ),
        )
        // 全量替换：本地旧账户消失，只有合法记录落进来。
        assertEquals(listOf(good), target.accounts)
    }

    @Test
    fun accountsFileEncodingRoundTrip() {
        val account = TwoFactorAccount(
            id = "aaaaaaaa-0000-0000-0000-000000000001",
            issuer = "GitHub",
            name = "alice",
            algorithm = TOTPAlgorithm.sha256,
            digits = 8,
            period = 60,
            createdAt = 1234.5,
        )
        val bytes = TwoFactorAccountsFileStore.encodeAccounts(listOf(account))

        // 磁盘字段名与同步 payload 一致。
        val element = Json.parseToJsonElement(bytes.decodeToString()).jsonArray.single().jsonObject
        assertEquals(
            setOf("id", "issuer", "name", "algorithm", "digits", "period", "createdAt"),
            element.keys,
        )
        assertEquals(listOf(account), TwoFactorAccountsFileStore.decodeAccounts(bytes))
        assertNull(
            "corrupt payloads fall back to default",
            TwoFactorAccountsFileStore.decodeAccounts("not json".toByteArray()),
        )
    }

    // ---- twofactor.secrets 数据集 ----

    @Test
    fun secretsDatasetRespectsToggleAndFieldNames() {
        val prefs = InMemoryTwoFactorPrefs()
        val table = InMemoryTwoFactorSecretStore()
        val secretStore = TwoFactorSecretStore(prefs, table)
        val store = newStore(secrets = table, secretSync = secretStore)

        assertEquals("twofactor.secrets", secretStore.datasetKey)
        assertFalse("密钥同步默认关闭", secretStore.eligibleForEnvelope())

        val account = (
            store.add(TwoFactorAccountDraft("GitHub", "alice", "JBSWY3DPEHPK3PXP")) as
                TwoFactorAddOutcome.Added
            ).account
        // 绑定账户店后按「有密钥的账户」计算 liveIds。
        assertEquals(setOf(account.id), secretStore.liveIds())

        val record = secretStore.buildRecord(account.id, RecordMeta("d", 1.0), isTombstone = false)
        assertEquals("payload 字段名断言（协议 §5）", setOf("secret"), record.payload.keys.toSet())
        assertEquals("JBSWY3DPEHPK3PXP", record.payload["secret"]!!.jsonPrimitive.content)

        val tombstone = secretStore.buildRecord(account.id, RecordMeta("d", 1.0, 1.0), isTombstone = true)
        assertEquals(0, tombstone.payload.size)

        // 打开开关后进入信封。
        secretStore.syncSecretsEnabled = true
        assertTrue(secretStore.eligibleForEnvelope())
    }

    @Test
    fun secretsApplyIgnoresWhenToggleOff() {
        val prefs = InMemoryTwoFactorPrefs()
        val table = InMemoryTwoFactorSecretStore()
        val secretStore = TwoFactorSecretStore(prefs, table)
        table.setSecret("JBSWY3DPEHPK3PXP", "aaaaaaaa-0000-0000-0000-000000000001")

        val incoming = SyncRecord(
            id = "bbbbbbbb-0000-0000-0000-000000000002",
            deviceId = "d",
            updatedAt = 10.0,
            payload = buildJsonObject { put("secret", "MFRGGZDFMZTWQ2LK") },
        )
        secretStore.applyRecords(listOf(incoming))

        // 关闭即忽略：不写入新密钥，也不删除本地密钥。
        assertEquals(setOf("aaaaaaaa-0000-0000-0000-000000000001"), table.allIds())
        assertEquals("", table.secret("bbbbbbbb-0000-0000-0000-000000000002"))
    }

    @Test
    fun secretsApplySetsAndRemovesWhenToggleOn() {
        val prefs = InMemoryTwoFactorPrefs(syncSecretsEnabled = true)
        val table = InMemoryTwoFactorSecretStore()
        val secretStore = TwoFactorSecretStore(prefs, table)

        val keep = "aaaaaaaa-0000-0000-0000-000000000001"
        val gone = "bbbbbbbb-0000-0000-0000-000000000002"
        val added = "cccccccc-0000-0000-0000-000000000003"
        table.setSecret("JBSWY3DPEHPK3PXP", keep)
        table.setSecret("GEZDGNBVGY3TQOJQ", gone)

        secretStore.applyRecords(
            listOf(
                SyncRecord(keep, "d", 10.0, payload = buildJsonObject { put("secret", "JBSWY3DPEHPK3PXP") }),
                SyncRecord(added, "d", 10.0, payload = buildJsonObject { put("secret", "MFRGGZDFMZTWQ2LK") }),
                // 非 UUID id 照抄 Mac：跳过，而不是让整包失败。
                SyncRecord("not-a-uuid", "d", 10.0, payload = buildJsonObject { put("secret", "XXX") }),
            ),
        )
        assertEquals(
            "存活记录全集替换：新密钥写回、缺席的本地密钥移除、非 UUID 跳过",
            setOf(keep, added),
            table.allIds(),
        )
        assertEquals("MFRGGZDFMZTWQ2LK", table.secret(added))
    }

    @Test
    fun localMutationsStampBothDatasetsWhenEnabled() {
        val prefs = InMemoryTwoFactorPrefs(syncSecretsEnabled = true)
        val table = InMemoryTwoFactorSecretStore()
        val secretStore = TwoFactorSecretStore(prefs, table)
        val store = newStore(secrets = table, secretSync = secretStore)

        val accountsEvents = mutableListOf<Triple<String, Set<String>, Set<String>>>()
        val secretsEvents = mutableListOf<Triple<String, Set<String>, Set<String>>>()
        store.onMutation = { key, changed, removed -> accountsEvents.add(Triple(key, changed, removed)) }
        secretStore.onMutation = { key, changed, removed -> secretsEvents.add(Triple(key, changed, removed)) }

        val account = (
            store.add(TwoFactorAccountDraft("GitHub", "alice", "JBSWY3DPEHPK3PXP")) as
                TwoFactorAddOutcome.Added
            ).account
        assertEquals(
            Triple("twofactor.accounts", setOf(account.id), emptySet<String>()),
            accountsEvents.single(),
        )
        assertEquals(
            "密钥写戳转发到密钥数据集",
            Triple("twofactor.secrets", setOf(account.id), emptySet<String>()),
            secretsEvents.single(),
        )

        // 重复添加不打写戳。
        assertEquals(TwoFactorAddOutcome.Duplicate(account), store.add(TwoFactorAccountDraft("GitHub", "alice", "JBSWY3DPEHPK3PXP")))
        assertEquals(1, accountsEvents.size)
        assertEquals(1, secretsEvents.size)

        // 删除：两个数据集都出墓碑。
        store.remove(account)
        assertEquals(Triple("twofactor.accounts", emptySet<String>(), setOf(account.id)), accountsEvents.last())
        assertEquals(Triple("twofactor.secrets", emptySet<String>(), setOf(account.id)), secretsEvents.last())
    }

    @Test
    fun localSecretMutationsAreIgnoredWhenToggleOff() {
        val prefs = InMemoryTwoFactorPrefs()
        val table = InMemoryTwoFactorSecretStore()
        val secretStore = TwoFactorSecretStore(prefs, table)
        val store = newStore(secrets = table, secretSync = secretStore)

        var accountsEvents = 0
        var secretsEvents = 0
        store.onMutation = { _, _, _ -> accountsEvents++ }
        secretStore.onMutation = { _, _, _ -> secretsEvents++ }

        store.add(TwoFactorAccountDraft("GitHub", "alice", "JBSWY3DPEHPK3PXP"))
        assertEquals("账户数据集照常打写戳", 1, accountsEvents)
        assertEquals("开关关闭时密钥不参与同步", 0, secretsEvents)

        val account = store.accounts.single()
        store.remove(account)
        assertEquals(2, accountsEvents)
        assertEquals(0, secretsEvents)
    }

    // ---- 磁盘编解码 ----

    @Test
    fun secretArchiveRoundTrip() {
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        val encoded = TwoFactorSecretArchive.encode(mapOf(first to "JBSWY3DPEHPK3PXP", second to "GEZDGNBVGY3TQOJQ"))
        assertEquals(
            mapOf(first to "JBSWY3DPEHPK3PXP", second to "GEZDGNBVGY3TQOJQ"),
            TwoFactorSecretArchive.decode(encoded),
        )

        assertNull("corrupt payloads are rejected", TwoFactorSecretArchive.decode("not json".toByteArray()))
        assertEquals(
            "an empty archive decodes to no secrets",
            emptyMap<String, String>(),
            TwoFactorSecretArchive.decode("{}".toByteArray()),
        )
        assertEquals(
            "unknown keys are skipped",
            emptyMap<String, String>(),
            TwoFactorSecretArchive.decode("""{"not-a-uuid":"x"}""".toByteArray()),
        )
        assertNull("empty bytes are rejected", TwoFactorSecretArchive.decode(ByteArray(0)))
    }

    @Test
    fun syncPrefsRoundTripAndFieldNames() {
        val data = TwoFactorPrefsData(syncSecretsEnabled = true, hidesCodes = true)
        val bytes = TwoFactorSyncPrefs.encodePrefs(data)

        // 任务要求的持久化字段名。
        val element = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        assertTrue(element.containsKey("syncSecretsEnabled"))
        assertTrue(element.containsKey("hidesCodes"))
        assertEquals(data, TwoFactorSyncPrefs.decodePrefs(bytes))

        // 默认值与损坏容错。
        assertFalse(TwoFactorPrefsData().syncSecretsEnabled)
        assertFalse(TwoFactorPrefsData().hidesCodes)
        assertFalse(TwoFactorSyncPrefs.decodePrefs("{}".toByteArray())!!.syncSecretsEnabled)
        assertNull(TwoFactorSyncPrefs.decodePrefs("not json".toByteArray()))
    }
}

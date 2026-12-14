import AppKit
import Combine
import CryptoKit
import Foundation
import Security
import UniformTypeIdentifiers
import Vision

// MARK: - 密钥存储

protocol TwoFactorSecretStoring {
    func secret(for id: UUID) -> String
    @discardableResult func setSecret(_ secret: String, for id: UUID) -> Bool
    @discardableResult func removeSecret(for id: UUID) -> Bool
    /// 密钥当前是否可读。钥匙串条目因为重新签名而等待授权时为 false。
    var isAvailable: Bool { get }
}

extension TwoFactorSecretStoring {
    var isAvailable: Bool { true }
}

/// 钥匙串条目里的 `{账户 id: 密钥}` 映射。
enum TwoFactorSecretArchive {
    static func encode(_ secrets: [UUID: String]) -> Data {
        let payload = Dictionary(uniqueKeysWithValues: secrets.map { ($0.key.uuidString, $0.value) })
        return (try? JSONEncoder().encode(payload)) ?? Data()
    }

    static func decode(_ data: Data) -> [UUID: String]? {
        guard let payload = try? JSONDecoder().decode([String: String].self, from: data) else {
            return nil
        }
        var secrets: [UUID: String] = [:]
        for (key, value) in payload {
            guard let id = UUID(uuidString: key) else { continue }
            secrets[id] = value
        }
        return secrets
    }
}

/// 全部密钥合并成一个钥匙串条目。
///
/// 每个账户一个条目时，`install-app.sh` 每次重新构建都会改变 ad-hoc 签名，钥匙串 ACL 随之
/// 失配，读 25 个账户就要授权 25 次；合并成一条后重新授权最多发生一次（与 AI API Key 相同）。
/// 代价是读取失败时不能安全地做增量写入，因此读失败会让写入一并失败，由调用方如实报告，
/// 而不是用一份空表覆盖掉已经存在的密钥。
final class KeychainTwoFactorSecretStore: TwoFactorSecretStoring {
    private let service = "app.luma.launcher.two-factor"
    private let account = "secrets"

    private var cached: [UUID: String]?
    private var didFailToLoad = false

    var isAvailable: Bool { cached != nil || !didFailToLoad }

    func secret(for id: UUID) -> String {
        load()[id] ?? ""
    }

    @discardableResult
    func setSecret(_ secret: String, for id: UUID) -> Bool {
        var secrets = load()
        if secret.isEmpty {
            guard secrets[id] != nil else { return true }
            secrets[id] = nil
        } else {
            secrets[id] = secret
        }
        return persist(secrets)
    }

    @discardableResult
    func removeSecret(for id: UUID) -> Bool {
        var secrets = load()
        guard secrets[id] != nil else { return true }
        secrets[id] = nil
        return persist(secrets)
    }

    private func load() -> [UUID: String] {
        if let cached { return cached }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var result: CFTypeRef?
        switch SecItemCopyMatching(query as CFDictionary, &result) {
        case errSecSuccess:
            guard let data = result as? Data, let secrets = TwoFactorSecretArchive.decode(data) else {
                didFailToLoad = true
                return [:]
            }
            cached = secrets
            didFailToLoad = false
            return secrets
        case errSecItemNotFound:
            cached = [:]
            didFailToLoad = false
            return [:]
        default:
            // 不缓存空结果：用户完成授权后下一次读取会重新尝试。
            didFailToLoad = true
            return [:]
        }
    }

    private func persist(_ secrets: [UUID: String]) -> Bool {
        guard !didFailToLoad else { return false }
        let data = TwoFactorSecretArchive.encode(secrets)
        let key: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]

        // 应用刚被替换、重新签名后，钥匙串访问可能瞬时失败（实测一次 25 条的批量导入有 9 条
        // 写入失败，重跑同一文件即全部成功），因此失败后重试一次，两次都失败才上报。
        var status = errSecSuccess
        for attempt in 0..<2 {
            status = SecItemUpdate(key as CFDictionary, [kSecValueData as String: data] as CFDictionary)
            if status == errSecItemNotFound {
                var item = key
                item[kSecValueData as String] = data
                status = SecItemAdd(item as CFDictionary, nil)
            }
            if status == errSecSuccess {
                cached = secrets
                return true
            }
            if attempt == 0 { Thread.sleep(forTimeInterval: 0.05) }
        }
        NSLog("Luma two-factor keychain write failed: %d", status)
        return false
    }
}

final class InMemoryTwoFactorSecretStore: TwoFactorSecretStoring {
    private var values: [UUID: String] = [:]

    func secret(for id: UUID) -> String { values[id] ?? "" }

    @discardableResult
    func setSecret(_ secret: String, for id: UUID) -> Bool {
        if secret.isEmpty { return removeSecret(for: id) }
        values[id] = secret
        return true
    }

    @discardableResult
    func removeSecret(for id: UUID) -> Bool {
        values[id] = nil
        return true
    }
}

// MARK: - 账户

struct TwoFactorAccount: Codable, Equatable, Identifiable {
    let id: UUID
    var issuer: String
    var name: String
    var algorithm: TOTPAlgorithm
    var digits: Int
    var period: Int
    var createdAt: Date

    init(
        id: UUID = UUID(),
        issuer: String,
        name: String,
        algorithm: TOTPAlgorithm = .sha1,
        digits: Int = 6,
        period: Int = 30,
        createdAt: Date = Date()
    ) {
        self.id = id
        self.issuer = issuer
        self.name = name
        self.algorithm = algorithm
        self.digits = digits
        self.period = period
        self.createdAt = createdAt
    }

    init(id: UUID = UUID(), draft: TwoFactorAccountDraft, createdAt: Date = Date()) {
        self.init(
            id: id,
            issuer: draft.issuer,
            name: draft.name,
            algorithm: draft.algorithm,
            digits: draft.digits,
            period: draft.period,
            createdAt: createdAt
        )
    }

    /// 列表主标题：优先发行方，没有发行方时退回账户名。
    var title: String { issuer.isEmpty ? name : issuer }

    /// 副标题：发行方与账户名相同时不重复展示。
    var subtitle: String { issuer.isEmpty || issuer == name ? "" : name }

    var detailText: String {
        L10n.text(
            "\(algorithm.title) · \(digits) 位 · \(period) 秒",
            "\(algorithm.title) · \(digits) digits · \(period)s"
        )
    }

    var initial: String {
        String(title.prefix(1)).uppercased()
    }

    func matches(_ query: String) -> Bool {
        let value = query.lowercased()
        return issuer.lowercased().contains(value)
            || name.lowercased().contains(value)
            || detailText.lowercased().contains(value)
    }
}

// MARK: - 账户存储

@MainActor
final class TwoFactorStore: ObservableObject {
    enum AddOutcome: Equatable {
        case added(TwoFactorAccount)
        /// 账户已存在但密钥丢失，这次把密钥补了回来。
        case restored(TwoFactorAccount)
        case duplicate(TwoFactorAccount)
        case failed
    }

    @Published private(set) var accounts: [TwoFactorAccount] = []
    /// 密钥表版本号：任何密钥增删改都会自增。同步引擎订阅它，在账户变更发布完成后再补算
    /// 密钥墓碑——`@Published accounts` 的 sink 在 willSet 阶段触发，此时读到的还是旧账户。
    @Published private(set) var secretsRevision = 0
    /// 复制验证码后自动收起面板，默认开启：符合启动器「取码即走」的用法。
    @Published var autoDismissesAfterCopy: Bool {
        didSet { defaults.set(autoDismissesAfterCopy, forKey: autoDismissKey) }
    }
    /// 剩余时间不足时把验证码与倒计时环标红。
    @Published var highlightsExpiringCodes: Bool {
        didSet { defaults.set(highlightsExpiringCodes, forKey: highlightKey) }
    }
    /// 只显示占位符、不显示验证码数字。复制仍然可用，所以「取码即走」不受影响。
    @Published var hidesCodes: Bool {
        didSet { defaults.set(hidesCodes, forKey: hidesCodesKey) }
    }

    private let defaults: UserDefaults
    private let secrets: TwoFactorSecretStoring
    private let accountsKey = "luma.twofactor.accounts.v1"
    private let autoDismissKey = "luma.twofactor.auto-dismiss.v1"
    private let highlightKey = "luma.twofactor.highlight-expiring.v1"
    private let hidesCodesKey = "luma.twofactor.hides-codes.v1"

    private var secretCache: [UUID: String] = [:]
    private var codeCache: [UUID: CachedCode] = [:]

    private struct CachedCode {
        let counter: UInt64
        let algorithm: TOTPAlgorithm
        let digits: Int
        let period: Int
        let code: String
    }

    init(
        defaults: UserDefaults = .standard,
        secrets: TwoFactorSecretStoring = KeychainTwoFactorSecretStore()
    ) {
        self.defaults = defaults
        self.secrets = secrets
        if let data = defaults.data(forKey: accountsKey),
           let saved = try? JSONDecoder().decode([TwoFactorAccount].self, from: data) {
            accounts = saved
        }
        autoDismissesAfterCopy = defaults.object(forKey: autoDismissKey) as? Bool ?? true
        highlightsExpiringCodes = defaults.object(forKey: highlightKey) as? Bool ?? true
        // 默认显示：隐藏是显式选择，选过一次之后就一直保持。
        hidesCodes = defaults.object(forKey: hidesCodesKey) as? Bool ?? false
    }

    var isEmpty: Bool { accounts.isEmpty }

    var missingSecretCount: Int {
        accounts.filter { !hasSecret(for: $0) }.count
    }

    /// 钥匙串当前读不到密钥（例如重新签名后等待授权）。此时缺失密钥不等于账户损坏。
    var secretsUnavailable: Bool { !secrets.isAvailable }

    func accounts(matching query: String) -> [TwoFactorAccount] {
        let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else { return accounts }
        return accounts.filter { $0.matches(value) }
    }

    // MARK: 密钥与验证码

    func secret(for account: TwoFactorAccount) -> String? {
        if let cached = secretCache[account.id] { return cached.isEmpty ? nil : cached }
        let stored = secrets.secret(for: account.id)
        // 只缓存读到的密钥：钥匙串暂时不可用时不能把「空」缓存下来，否则用户完成授权后
        // 账户仍会一直显示缺少密钥。
        if !stored.isEmpty { secretCache[account.id] = stored }
        return stored.isEmpty ? nil : stored
    }

    func hasSecret(for account: TwoFactorAccount) -> Bool {
        secret(for: account) != nil
    }

    /// 当前周期的验证码。同一周期内复用缓存，倒计时刷新不会反复计算 HMAC。
    func code(for account: TwoFactorAccount, at date: Date = Date()) -> String? {
        guard let stored = secret(for: account), let key = Base32.decode(stored) else { return nil }
        let counter = TOTPGenerator.counter(at: date, period: account.period)
        if let cached = codeCache[account.id],
           cached.counter == counter,
           cached.algorithm == account.algorithm,
           cached.digits == account.digits,
           cached.period == account.period {
            return cached.code
        }
        let code = TOTPGenerator.hotp(
            secret: key,
            counter: counter,
            algorithm: account.algorithm,
            digits: account.digits
        )
        codeCache[account.id] = CachedCode(
            counter: counter,
            algorithm: account.algorithm,
            digits: account.digits,
            period: account.period,
            code: code
        )
        return code
    }

    func remainingSeconds(for account: TwoFactorAccount, at date: Date = Date()) -> Int {
        TOTPGenerator.remainingSeconds(period: account.period, at: date)
    }

    func isExpiring(_ account: TwoFactorAccount, at date: Date = Date()) -> Bool {
        remainingSeconds(for: account, at: date) <= 5
    }

    // MARK: 增删改

    @discardableResult
    func add(_ draft: TwoFactorAccountDraft, at date: Date = Date()) -> AddOutcome {
        guard case .success(let value) = draft.validated() else { return .failed }
        if let existing = accounts.first(where: { secret(for: $0) == value.normalizedSecret }) {
            return .duplicate(existing)
        }
        // 账户还在、密钥没了（换了存储方式、从备份恢复、钥匙串条目被删）时补写密钥，
        // 而不是再插一条同名账户。同名账户的标签相同、可互换，所以取第一个匹配项即可：
        // 补回一个之后它就有密钥了，下一个同名草稿会自然落到下一个账户上。
        if let orphan = accounts.first(where: {
            !hasSecret(for: $0) && $0.issuer == value.issuer && $0.name == value.name
        }) {
            guard secrets.setSecret(value.normalizedSecret, for: orphan.id) else { return .failed }
            secretCache[orphan.id] = value.normalizedSecret
            codeCache[orphan.id] = nil
            var restored = orphan
            restored.algorithm = value.algorithm
            restored.digits = value.digits
            restored.period = value.period
            if let index = accounts.firstIndex(where: { $0.id == orphan.id }) {
                accounts[index] = restored
            }
            persist()
            secretsRevision &+= 1
            return .restored(restored)
        }
        let account = TwoFactorAccount(draft: value, createdAt: date)
        guard secrets.setSecret(value.normalizedSecret, for: account.id) else { return .failed }
        secretCache[account.id] = value.normalizedSecret
        accounts.append(account)
        persist()
        secretsRevision &+= 1
        return .added(account)
    }

    @discardableResult
    func add(_ drafts: [TwoFactorAccountDraft], at date: Date = Date()) -> [AddOutcome] {
        drafts.map { add($0, at: date) }
    }

    /// 批量添加并汇总结果。插件页与「用 Luma 打开导出文件」共用同一套文案。
    @discardableResult
    func addAll(_ drafts: [TwoFactorAccountDraft], at date: Date = Date()) -> TwoFactorImportSummary {
        var summary = TwoFactorImportSummary()
        for draft in drafts {
            switch add(draft, at: date) {
            case .added(let account): summary.added.append(account)
            case .restored(let account): summary.restored.append(account)
            case .duplicate(let existing): summary.duplicates.append(existing)
            case .failed: summary.failed += 1
            }
        }
        return summary
    }

    @discardableResult
    func update(_ account: TwoFactorAccount, with draft: TwoFactorAccountDraft) -> Bool {
        guard case .success(let value) = draft.validated(),
              let index = accounts.firstIndex(where: { $0.id == account.id }) else { return false }

        var updated = accounts[index]
        updated.issuer = value.issuer
        updated.name = value.name
        updated.algorithm = value.algorithm
        updated.digits = value.digits
        updated.period = value.period

        let secretChanged = value.normalizedSecret != secret(for: updated)
        if secretChanged {
            guard secrets.setSecret(value.normalizedSecret, for: updated.id) else { return false }
            secretCache[updated.id] = value.normalizedSecret
        }
        accounts[index] = updated
        codeCache[updated.id] = nil
        persist()
        if secretChanged { secretsRevision &+= 1 }
        return true
    }

    func remove(_ account: TwoFactorAccount) {
        guard accounts.contains(where: { $0.id == account.id }) else { return }
        accounts.removeAll { $0.id == account.id }
        secrets.removeSecret(for: account.id)
        secretCache[account.id] = nil
        codeCache[account.id] = nil
        persist()
        // 账户已从 accounts 移除后再发版本号，引擎读到的 currentSecrets 才不含被删密钥。
        secretsRevision &+= 1
    }

    func removeAll() {
        for account in accounts { secrets.removeSecret(for: account.id) }
        accounts = []
        secretCache = [:]
        codeCache = [:]
        persist()
        secretsRevision &+= 1
    }

    // MARK: 同步引擎专用

    /// 用合并结果整体替换账户全集（协议 §6 应用路径）。调用方保证 id 唯一。
    func replaceAllAccounts(_ values: [TwoFactorAccount]) {
        accounts = values
        codeCache.removeAll()
        persist()
    }

    /// 应用同步到的密钥（仅当本端「同步两步验证密钥」开关打开时由引擎调用）。
    func syncSetSecrets(_ values: [UUID: String]) {
        var changed = false
        for (id, secret) in values {
            guard secrets.setSecret(secret, for: id) else { continue }
            secretCache[id] = secret
            codeCache[id] = nil
            changed = true
        }
        if changed { secretsRevision &+= 1 }
    }

    /// 移除同步到的墓碑密钥。
    func syncRemoveSecrets(_ ids: [UUID]) {
        var changed = false
        for id in ids {
            guard secrets.removeSecret(for: id) else { continue }
            secretCache[id] = nil
            codeCache[id] = nil
            changed = true
        }
        if changed { secretsRevision &+= 1 }
    }

    private func persist() {
        guard let data = try? JSONEncoder().encode(accounts) else { return }
        defaults.set(data, forKey: accountsKey)
    }
}

/// 批量导入的结果。文案在这里统一生成，插件页与「用 Luma 打开导出文件」共用。
struct TwoFactorImportSummary: Equatable {
    var added: [TwoFactorAccount] = []
    /// 账户本来就在、这次只补回了密钥的数量。
    var restored: [TwoFactorAccount] = []
    var duplicates: [TwoFactorAccount] = []
    var failed = 0

    var isEmpty: Bool { added.isEmpty && restored.isEmpty && duplicates.isEmpty && failed == 0 }

    /// 一个都没写进去（全部重复或全部失败）时按错误样式展示。
    var isProblem: Bool { added.isEmpty && restored.isEmpty }

    var message: String {
        var parts: [String] = []
        if added.count == 1, let account = added.first {
            parts.append(L10n.text("已添加「\(account.title)」", "Added \"\(account.title)\""))
        } else if !added.isEmpty {
            parts.append(L10n.text("已添加 \(added.count) 个账户", "Added \(added.count) accounts"))
        }

        if !restored.isEmpty {
            parts.append(L10n.text(
                "已补回 \(restored.count) 个账户的密钥",
                "Restored secrets for \(restored.count) accounts"
            ))
        }

        if !duplicates.isEmpty {
            let titles = duplicates.map(\.title)
            let shown = titles.prefix(3).joined(separator: L10n.text("、", ", "))
            let suffix = titles.count > 3 ? L10n.text(" 等", " and others") : ""
            parts.append(L10n.text(
                "\(duplicates.count) 个密钥已存在：\(shown)\(suffix)",
                "\(duplicates.count) already added: \(shown)\(suffix)"
            ))
        }

        if failed > 0 {
            parts.append(L10n.text("\(failed) 个无法保存", "\(failed) could not be saved"))
        }
        return parts.joined(separator: L10n.text("；", "; "))
    }
}

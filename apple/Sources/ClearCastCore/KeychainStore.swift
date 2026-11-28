import Foundation
#if canImport(Security)
import Security
#endif

public final class CredentialsStore: @unchecked Sendable {
    private let defaults: UserDefaults
    private let service = "com.olympus.iptv.apple"
    private let tokenAccount = "deviceToken"
    private let apiKeyAccount = "apiKey"
    private let credsKey = "clearcast.sync.credentials.v1"
    private let lineupKey = "clearcast.local.lineup.v1"
    private let favoritesKey = "clearcast.local.favorites.v1"

    public init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    public func loadCredentials() -> SyncCredentials {
        var creds = SyncCredentials()
        if let data = defaults.data(forKey: credsKey),
           let decoded = try? JSONDecoder().decode(SyncCredentials.self, from: data) {
            creds = decoded
        }
        if let token = readKeychain(account: tokenAccount), !token.isEmpty {
            creds.deviceToken = token
        }
        if let apiKey = readKeychain(account: apiKeyAccount), !apiKey.isEmpty {
            creds.apiKey = apiKey
        }
        if creds.deviceId.isEmpty {
            creds.deviceId = generateDeviceId()
        }
        return creds
    }

    public func saveCredentials(_ creds: SyncCredentials) {
        var safeCopy = creds
        writeKeychain(value: creds.deviceToken, account: tokenAccount)
        writeKeychain(value: creds.apiKey, account: apiKeyAccount)
        safeCopy.deviceToken = ""
        safeCopy.apiKey = ""
        if let data = try? JSONEncoder().encode(safeCopy) {
            defaults.set(data, forKey: credsKey)
        }
    }

    public func clearCredentials() {
        defaults.removeObject(forKey: credsKey)
        deleteKeychain(account: tokenAccount)
        deleteKeychain(account: apiKeyAccount)
    }

    public func loadLineup() -> LineupConfig {
        guard let data = defaults.data(forKey: lineupKey),
              let decoded = try? JSONDecoder().decode(LineupConfig.self, from: data) else {
            return LineupConfig()
        }
        return decoded
    }

    public func saveLineup(_ lineup: LineupConfig) {
        if let data = try? JSONEncoder().encode(lineup) {
            defaults.set(data, forKey: lineupKey)
        }
    }

    public func loadFavorites() -> [String] {
        defaults.stringArray(forKey: favoritesKey) ?? []
    }

    public func saveFavorites(_ ids: [String]) {
        defaults.set(ids, forKey: favoritesKey)
    }

    public func loadETag(for kind: ContentKind) -> String? {
        defaults.string(forKey: "clearcast.etag.\(kind.rawValue)")
    }

    public func saveETag(_ etag: String?, for kind: ContentKind) {
        let key = "clearcast.etag.\(kind.rawValue)"
        if let etag, !etag.isEmpty {
            defaults.set(etag, forKey: key)
        } else {
            defaults.removeObject(forKey: key)
        }
    }

    public func loadCachedCatalog(kind: ContentKind) -> CatalogSyncResponse? {
        guard let url = catalogCacheUrl(for: kind),
              let data = try? Data(contentsOf: url) else { return nil }
        return try? JSONDecoder().decode(CatalogSyncResponse.self, from: data)
    }

    public func saveCachedCatalog(_ response: CatalogSyncResponse, kind: ContentKind) {
        guard let url = catalogCacheUrl(for: kind),
              let data = try? JSONEncoder().encode(response) else { return }
        try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? data.write(to: url, options: .atomic)
    }

    public func clearCachedCatalogs() {
        for kind in ContentKind.allCases {
            saveETag(nil, for: kind)
            if let url = catalogCacheUrl(for: kind) {
                try? FileManager.default.removeItem(at: url)
            }
        }
    }

    private func catalogCacheUrl(for kind: ContentKind) -> URL? {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)
            .first?
            .appendingPathComponent("ClearCast", isDirectory: true)
            .appendingPathComponent("catalog-\(kind.rawValue).json")
    }

    private func generateDeviceId() -> String {
        #if os(tvOS)
        let prefix = "appletv"
        #else
        let prefix = "apple"
        #endif
        return "\(prefix)-\(UUID().uuidString.prefix(8).lowercased())"
    }

    private func writeKeychain(value: String, account: String) {
        #if canImport(Security)
        guard let data = value.data(using: .utf8) else { return }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        SecItemDelete(query as CFDictionary)
        guard !value.isEmpty else { return }
        var insert = query
        insert[kSecValueData as String] = data
        SecItemAdd(insert as CFDictionary, nil)
        #endif
    }

    private func readKeychain(account: String) -> String? {
        #if canImport(Security)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        var item: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        guard status == errSecSuccess, let data = item as? Data else { return nil }
        return String(data: data, encoding: .utf8)
        #else
        return nil
        #endif
    }

    private func deleteKeychain(account: String) {
        #if canImport(Security)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        SecItemDelete(query as CFDictionary)
        #endif
    }
}

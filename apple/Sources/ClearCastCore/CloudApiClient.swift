import Foundation

public enum CloudApiError: LocalizedError {
    case invalidUrl
    case httpError(Int, String)
    case missingCredentials

    public var errorDescription: String? {
        switch self {
        case .invalidUrl:
            return "Invalid ClearCast Cloud API URL."
        case .httpError(let code, let message):
            return message.isEmpty ? "Server returned HTTP \(code)." : message
        case .missingCredentials:
            return "Sign in with your ClearCast Cloud URL and email first."
        }
    }
}

public actor CloudApiClient {
    private let session: URLSession
    private let decoder: JSONDecoder
    private let encoder: JSONEncoder

    public init(session: URLSession = .shared) {
        self.session = session
        self.decoder = JSONDecoder()
        self.encoder = JSONEncoder()
    }

    private func normalizedBase(_ raw: String) throws -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard trimmed.lowercased().hasPrefix("http://") || trimmed.lowercased().hasPrefix("https://") else {
            throw CloudApiError.invalidUrl
        }
        return trimmed
    }

    public func registerDevice(
        cloudUrl: String,
        email: String,
        apiKey: String,
        deviceId: String,
        deviceName: String,
        platform: String
    ) async throws -> RegisterResponse {
        let base = try normalizedBase(cloudUrl)
        guard let url = URL(string: "\(base)/api/register") else { throw CloudApiError.invalidUrl }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if !apiKey.isEmpty {
            req.setValue(apiKey, forHTTPHeaderField: "X-Olympus-Api-Key")
        }
        let body: [String: String] = [
            "email": email.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
            "deviceId": deviceId,
            "platform": platform,
            "deviceName": deviceName
        ]
        req.httpBody = try encoder.encode(body)
        return try await execute(req, as: RegisterResponse.self)
    }

    public enum CatalogSyncResult: Sendable {
        case notModified
        case updated(CatalogSyncResponse, etag: String?)
    }

    public func syncCatalog(
        credentials: SyncCredentials,
        kind: ContentKind,
        ifNoneMatch: String? = nil
    ) async throws -> CatalogSyncResult {
        let base = try normalizedBase(credentials.cloudUrl)
        var components = URLComponents(string: "\(base)/api/catalog/sync")
        components?.queryItems = [
            URLQueryItem(name: "email", value: credentials.email),
            URLQueryItem(name: "deviceId", value: credentials.deviceId),
            URLQueryItem(name: "kind", value: kind.rawValue)
        ]
        guard let url = components?.url else { throw CloudApiError.invalidUrl }
        var req = authorizedRequest(url: url, method: "GET", credentials: credentials)
        if let etag = ifNoneMatch, !etag.isEmpty {
            req.setValue(etag, forHTTPHeaderField: "If-None-Match")
        }
        let (data, response) = try await session.data(for: req)
        guard let http = response as? HTTPURLResponse else {
            throw CloudApiError.httpError(0, "No HTTP response")
        }
        if http.statusCode == 304 {
            return .notModified
        }
        guard (200...299).contains(http.statusCode) else {
            let msg = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["error"] as? String ?? ""
            throw CloudApiError.httpError(http.statusCode, msg)
        }
        let decoded = try decoder.decode(CatalogSyncResponse.self, from: data)
        let newEtag = http.value(forHTTPHeaderField: "ETag")
        return .updated(decoded, etag: newEtag)
    }

    public func searchCatalog(credentials: SyncCredentials, query: String, kind: ContentKind? = nil) async throws -> [CloudChannel] {
        let base = try normalizedBase(credentials.cloudUrl)
        var components = URLComponents(string: "\(base)/api/catalog/search")
        var items = [
            URLQueryItem(name: "email", value: credentials.email),
            URLQueryItem(name: "deviceId", value: credentials.deviceId),
            URLQueryItem(name: "q", value: query)
        ]
        if let kind {
            items.append(URLQueryItem(name: "kind", value: kind.rawValue))
        }
        components?.queryItems = items
        guard let url = components?.url else { throw CloudApiError.invalidUrl }
        let req = authorizedRequest(url: url, method: "GET", credentials: credentials)
        let resp = try await execute(req, as: SearchResponse.self)
        return resp.channels
    }

    public func fetchLineup(credentials: SyncCredentials) async throws -> LineupConfig {
        let base = try normalizedBase(credentials.cloudUrl)
        var components = URLComponents(string: "\(base)/api/lineup")
        components?.queryItems = [
            URLQueryItem(name: "email", value: credentials.email),
            URLQueryItem(name: "deviceId", value: credentials.deviceId)
        ]
        guard let url = components?.url else { throw CloudApiError.invalidUrl }
        let req = authorizedRequest(url: url, method: "GET", credentials: credentials)
        let resp = try await execute(req, as: LineupResponse.self)
        return resp.lineup ?? LineupConfig()
    }

    public func pushLineup(credentials: SyncCredentials, lineup: LineupConfig) async throws -> LineupConfig {
        let base = try normalizedBase(credentials.cloudUrl)
        guard let url = URL(string: "\(base)/api/lineup") else { throw CloudApiError.invalidUrl }
        var req = authorizedRequest(url: url, method: "POST", credentials: credentials)
        struct Payload: Encodable {
            let email: String
            let deviceId: String
            let lineup: LineupConfig
        }
        req.httpBody = try encoder.encode(Payload(email: credentials.email, deviceId: credentials.deviceId, lineup: lineup))
        let resp = try await execute(req, as: LineupResponse.self)
        return resp.lineup ?? lineup
    }

    public func fetchFavorites(credentials: SyncCredentials) async throws -> [String] {
        let base = try normalizedBase(credentials.cloudUrl)
        var components = URLComponents(string: "\(base)/api/favorites")
        components?.queryItems = [
            URLQueryItem(name: "email", value: credentials.email),
            URLQueryItem(name: "deviceId", value: credentials.deviceId)
        ]
        guard let url = components?.url else { throw CloudApiError.invalidUrl }
        let req = authorizedRequest(url: url, method: "GET", credentials: credentials)
        let resp = try await execute(req, as: FavoritesResponse.self)
        return resp.ids ?? []
    }

    public func pushFavorites(credentials: SyncCredentials, ids: [String]) async throws {
        let base = try normalizedBase(credentials.cloudUrl)
        guard let url = URL(string: "\(base)/api/favorites") else { throw CloudApiError.invalidUrl }
        var req = authorizedRequest(url: url, method: "POST", credentials: credentials)
        struct Payload: Encodable {
            let email: String
            let deviceId: String
            let ids: [String]
            let revision: Int64
        }
        let rev = Int64(Date().timeIntervalSince1970 * 1000)
        req.httpBody = try encoder.encode(Payload(email: credentials.email, deviceId: credentials.deviceId, ids: ids, revision: rev))
        let _ = try await executeRaw(req)
    }

    public func fetchDevices(credentials: SyncCredentials) async throws -> [AccountDevice] {
        let base = try normalizedBase(credentials.cloudUrl)
        guard let url = URL(string: "\(base)/api/devices") else { throw CloudApiError.invalidUrl }
        var req = authorizedRequest(url: url, method: "POST", credentials: credentials)
        req.httpBody = try encoder.encode(["email": credentials.email, "deviceId": credentials.deviceId])
        let resp = try await execute(req, as: DevicesResponse.self)
        return resp.devices ?? []
    }

    public func cloneConfigToDevices(
        credentials: SyncCredentials,
        targetDeviceIds: [String],
        lineup: LineupConfig
    ) async throws -> [String] {
        let base = try normalizedBase(credentials.cloudUrl)
        guard let url = URL(string: "\(base)/api/devices/clone") else { throw CloudApiError.invalidUrl }
        var req = authorizedRequest(url: url, method: "POST", credentials: credentials)
        struct Payload: Encodable {
            let email: String
            let sourceDeviceId: String
            let targetDeviceIds: [String]
            let lineup: LineupConfig
        }
        req.httpBody = try encoder.encode(
            Payload(
                email: credentials.email,
                sourceDeviceId: credentials.deviceId,
                targetDeviceIds: targetDeviceIds,
                lineup: lineup
            )
        )
        let resp = try await execute(req, as: CloneResponse.self)
        return resp.copiedTo ?? []
    }

    public func fetchAlternates(credentials: SyncCredentials, channelId: String) async throws -> [AlternateStream] {
        let base = try normalizedBase(credentials.cloudUrl)
        let encodedId = channelId.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? channelId
        var components = URLComponents(string: "\(base)/api/channels/\(encodedId)/alternates")
        components?.queryItems = [
            URLQueryItem(name: "email", value: credentials.email),
            URLQueryItem(name: "deviceId", value: credentials.deviceId)
        ]
        guard let url = components?.url else { throw CloudApiError.invalidUrl }
        let req = authorizedRequest(url: url, method: "GET", credentials: credentials)
        let resp = try await execute(req, as: AlternatesResponse.self)
        return resp.alternates ?? []
    }

    public func sendTelemetryHeartbeat(
        credentials: SyncCredentials,
        channelId: String,
        channelName: String,
        event: String
    ) async {
        guard let base = try? normalizedBase(credentials.cloudUrl),
              let url = URL(string: "\(base)/api/telemetry/heartbeat") else { return }
        var req = authorizedRequest(url: url, method: "POST", credentials: credentials)
        let payload: [String: String] = [
            "email": credentials.email,
            "deviceId": credentials.deviceId,
            "channelId": channelId,
            "channelName": channelName,
            "event": event
        ]
        req.httpBody = try? encoder.encode(payload)
        _ = try? await executeRaw(req)
    }

    private func authorizedRequest(url: URL, method: String, credentials: SyncCredentials) -> URLRequest {
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.timeoutInterval = 30
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(credentials.deviceId, forHTTPHeaderField: "X-Device-Id")
        req.setValue(credentials.deviceToken, forHTTPHeaderField: "X-Device-Token")
        if !credentials.apiKey.isEmpty {
            req.setValue(credentials.apiKey, forHTTPHeaderField: "X-Olympus-Api-Key")
        }
        return req
    }

    private func execute<T: Decodable>(_ request: URLRequest, as type: T.Type) async throws -> T {
        let data = try await executeRaw(request)
        return try decoder.decode(T.self, from: data)
    }

    private func executeRaw(_ request: URLRequest) async throws -> Data {
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else {
            throw CloudApiError.httpError(0, "No HTTP response")
        }
        guard (200...299).contains(http.statusCode) else {
            let msg = (try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["error"] as? String ?? ""
            throw CloudApiError.httpError(http.statusCode, msg)
        }
        return data
    }
}

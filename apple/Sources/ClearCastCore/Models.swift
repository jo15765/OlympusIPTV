import Foundation

public enum ContentKind: String, Codable, CaseIterable, Sendable {
    case live
    case movie
    case series
}

public struct CloudCategory: Identifiable, Codable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let kind: String?

    public init(id: String, name: String, kind: String? = nil) {
        self.id = id
        self.name = name
        self.kind = kind
    }
}

public struct CloudChannel: Identifiable, Codable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let streamUrl: String
    public let logoUrl: String?
    public let groupTitle: String?
    public let categoryId: String?
    public let kind: String?
    public let seriesId: String?
    public let season: Int?
    public let isEventSlot: Bool?
    public let eventStartMs: Int64?
    public let eventEndMs: Int64?
    public let tvArchive: Bool?
    public let tvArchiveDuration: Int?

    public init(
        id: String,
        name: String,
        streamUrl: String,
        logoUrl: String? = nil,
        groupTitle: String? = nil,
        categoryId: String? = nil,
        kind: String? = nil,
        seriesId: String? = nil,
        season: Int? = nil,
        isEventSlot: Bool? = nil,
        eventStartMs: Int64? = nil,
        eventEndMs: Int64? = nil,
        tvArchive: Bool? = nil,
        tvArchiveDuration: Int? = nil
    ) {
        self.id = id
        self.name = name
        self.streamUrl = streamUrl
        self.logoUrl = logoUrl
        self.groupTitle = groupTitle
        self.categoryId = categoryId
        self.kind = kind
        self.seriesId = seriesId
        self.season = season
        self.isEventSlot = isEventSlot
        self.eventStartMs = eventStartMs
        self.eventEndMs = eventEndMs
        self.tvArchive = tvArchive
        self.tvArchiveDuration = tvArchiveDuration
    }
}

public struct CatalogSyncResponse: Codable, Sendable {
    public let categories: [CloudCategory]
    public let channels: [CloudChannel]
    public let stamp: Int64?
}

public struct SearchResponse: Codable, Sendable {
    public let channels: [CloudChannel]
}

public struct LineupConfig: Codable, Equatable, Sendable {
    public var groupOrder: [String]?
    public var hiddenGroups: [String]?
    public var hiddenChannels: [String]?
    public var groupNames: [String: String]?
    public var channelNames: [String: String]?
    public var channelOrder: [String: [String]]?
    public var hiddenCountries: [String]?
    public var includeInternational: Bool?
    public var namePrefixes: [String]?
    public var nameSuffixes: [String]?
    public var nameEpg: Bool?
    public var autoCleanNames: Bool?
    public var groupFind: String?
    public var groupReplace: String?
    public var groupPins: [String: String]?
    public var revision: Int64?

    public init(
        groupOrder: [String]? = [],
        hiddenGroups: [String]? = [],
        hiddenChannels: [String]? = [],
        groupNames: [String: String]? = [:],
        channelNames: [String: String]? = [:],
        channelOrder: [String: [String]]? = [:],
        hiddenCountries: [String]? = [],
        includeInternational: Bool? = false,
        namePrefixes: [String]? = [],
        nameSuffixes: [String]? = [],
        nameEpg: Bool? = false,
        autoCleanNames: Bool? = true,
        groupFind: String? = nil,
        groupReplace: String? = nil,
        groupPins: [String: String]? = nil,
        revision: Int64? = 0
    ) {
        self.groupOrder = groupOrder
        self.hiddenGroups = hiddenGroups
        self.hiddenChannels = hiddenChannels
        self.groupNames = groupNames
        self.channelNames = channelNames
        self.channelOrder = channelOrder
        self.hiddenCountries = hiddenCountries
        self.includeInternational = includeInternational
        self.namePrefixes = namePrefixes
        self.nameSuffixes = nameSuffixes
        self.nameEpg = nameEpg
        self.autoCleanNames = autoCleanNames
        self.groupFind = groupFind
        self.groupReplace = groupReplace
        self.groupPins = groupPins
        self.revision = revision
    }
}

public struct AccountDevice: Identifiable, Codable, Hashable, Sendable {
    public let id: String
    public let name: String
    public let platform: String?
    public let sharedMode: Bool?
    public let hiddenGroups: Int?
    public let hiddenChannels: Int?

    public init(
        id: String,
        name: String,
        platform: String? = nil,
        sharedMode: Bool? = nil,
        hiddenGroups: Int? = nil,
        hiddenChannels: Int? = nil
    ) {
        self.id = id
        self.name = name
        self.platform = platform
        self.sharedMode = sharedMode
        self.hiddenGroups = hiddenGroups
        self.hiddenChannels = hiddenChannels
    }
}

public struct RegisterResponse: Codable, Sendable {
    public let ok: Bool
    public let deviceId: String
    public let deviceToken: String
    public let pairingCode: String?
}

public struct LineupResponse: Codable, Sendable {
    public let lineup: LineupConfig?
}

public struct FavoritesResponse: Codable, Sendable {
    public let ids: [String]?
    public let revision: Int64?
}

public struct DevicesResponse: Codable, Sendable {
    public let ok: Bool?
    public let email: String?
    public let devices: [AccountDevice]?
}

public struct CloneResponse: Codable, Sendable {
    public let ok: Bool?
    public let copiedTo: [String]?
    public let revision: Int64?
    public let lineup: LineupConfig?
}

public struct AlternateStream: Identifiable, Codable, Hashable, Sendable {
    public var id: String { "\(sourceId ?? "backup")-\(streamUrl)" }
    public let name: String?
    public let streamUrl: String
    public let sourceId: String?
    public let providerName: String?
}

public struct AlternatesResponse: Codable, Sendable {
    public let alternates: [AlternateStream]?
}

public struct SyncCredentials: Codable, Equatable, Sendable {
    public var cloudUrl: String
    public var email: String
    public var apiKey: String
    public var deviceId: String
    public var deviceToken: String

    public init(
        cloudUrl: String = "",
        email: String = "",
        apiKey: String = "",
        deviceId: String = "",
        deviceToken: String = ""
    ) {
        self.cloudUrl = cloudUrl
        self.email = email
        self.apiKey = apiKey
        self.deviceId = deviceId
        self.deviceToken = deviceToken
    }

    public var isConfigured: Bool {
        !cloudUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
        !email.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
        !deviceId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
        !deviceToken.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
}

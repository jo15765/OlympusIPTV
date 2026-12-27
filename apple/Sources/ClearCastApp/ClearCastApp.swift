import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

public enum ClearCastTheme {
    public static let obsidian = Color(red: 0.05, green: 0.06, blue: 0.08)
    public static let surface = Color(red: 0.10, green: 0.11, blue: 0.15)
    public static let card = Color(red: 0.14, green: 0.16, blue: 0.21)
    public static let gold = Color(red: 0.96, green: 0.76, blue: 0.26)
    public static let textPrimary = Color.white
    public static let textSecondary = Color(white: 0.72)
}

@MainActor
public final class AppState: ObservableObject {
    @Published public var credentials: SyncCredentials
    @Published public var lineup: LineupConfig
    @Published public var favoriteIds: Set<String>
    @Published public var liveCategories: [CloudCategory] = []
    @Published public var liveChannels: [CloudChannel] = []
    @Published public private(set) var liveIndex: LiveCatalogIndex = LiveCatalogIndex()
    @Published public var movieCategories: [CloudCategory] = []
    @Published public var movies: [CloudChannel] = []
    @Published public private(set) var moviesByCategoryId: [String: [CloudChannel]] = [:]
    @Published public var seriesCategories: [CloudCategory] = []
    @Published public var series: [CloudChannel] = []
    @Published public private(set) var seriesByCategoryId: [String: [CloudChannel]] = [:]
    @Published public var activeChannel: CloudChannel?
    @Published public var isSyncing: Bool = false
    @Published public var statusMessage: String?
    @Published public var errorMessage: String?
    @Published public var unlockedGroups: Set<String> = []

    public let api = CloudApiClient()
    private let store = CredentialsStore()

    public init() {
        self.credentials = store.loadCredentials()
        self.lineup = store.loadLineup()
        self.favoriteIds = Set(store.loadFavorites())
        hydrateFromDiskCache()
    }

    private func hydrateFromDiskCache() {
        if let cachedLive = store.loadCachedCatalog(kind: .live) {
            liveCategories = cachedLive.categories
            liveChannels = cachedLive.channels.filter { EventWindow.isChannelVisible($0) }
            rebuildLiveIndex()
        }
        if let cachedMovies = store.loadCachedCatalog(kind: .movie) {
            movieCategories = cachedMovies.categories
            movies = cachedMovies.channels
            moviesByCategoryId = Dictionary(grouping: movies) { $0.categoryId ?? "" }
        }
        if let cachedSeries = store.loadCachedCatalog(kind: .series) {
            seriesCategories = cachedSeries.categories
            series = cachedSeries.channels
            seriesByCategoryId = Dictionary(grouping: series) { $0.categoryId ?? "" }
        }
    }

    private func rebuildLiveIndex() {
        liveIndex = LiveCatalogIndex.build(
            categories: liveCategories,
            channels: liveChannels,
            lineup: lineup,
            favoriteIds: favoriteIds
        )
    }

    public var isSignedIn: Bool {
        credentials.isConfigured
    }

    public static var currentPlatformTag: String {
        #if os(tvOS)
        return "tvos"
        #else
        #if canImport(UIKit)
        return UIDevice.current.userInterfaceIdiom == .pad ? "ipados" : "ios"
        #else
        return "ios"
        #endif
        #endif
    }

    public static var currentDeviceName: String {
        #if canImport(UIKit)
        return UIDevice.current.name
        #else
        return "Apple Device"
        #endif
    }

    public func signIn(cloudUrl: String, email: String, apiKey: String) async {
        isSyncing = true
        errorMessage = nil
        defer { isSyncing = false }

        let cleanUrl = cloudUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanEmail = email.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let cleanKey = apiKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let deviceId = credentials.deviceId.isEmpty ? store.loadCredentials().deviceId : credentials.deviceId

        do {
            let reg = try await api.registerDevice(
                cloudUrl: cleanUrl,
                email: cleanEmail,
                apiKey: cleanKey,
                deviceId: deviceId,
                deviceName: Self.currentDeviceName,
                platform: Self.currentPlatformTag
            )
            credentials = SyncCredentials(
                cloudUrl: cleanUrl,
                email: cleanEmail,
                apiKey: cleanKey,
                deviceId: reg.deviceId,
                deviceToken: reg.deviceToken
            )
            store.saveCredentials(credentials)
            await syncAll()
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    public func signOut() {
        store.clearCredentials()
        store.clearCachedCatalogs()
        credentials = store.loadCredentials()
        liveCategories = []
        liveChannels = []
        liveIndex = LiveCatalogIndex()
        movieCategories = []
        movies = []
        moviesByCategoryId = [:]
        seriesCategories = []
        series = []
        seriesByCategoryId = [:]
        activeChannel = nil
        unlockedGroups = []
    }

    public func syncAll() async {
        guard credentials.isConfigured else { return }
        if activeChannel != nil { return }
        isSyncing = true
        errorMessage = nil
        defer { isSyncing = false }

        let liveEtag = store.loadETag(for: .live)
        let movieEtag = store.loadETag(for: .movie)
        let seriesEtag = store.loadETag(for: .series)

        do {
            async let remoteLineupTask = api.fetchLineup(credentials: credentials)
            async let remoteFavsTask = api.fetchFavorites(credentials: credentials)
            async let liveTask = api.syncCatalog(credentials: credentials, kind: .live, ifNoneMatch: liveEtag)
            async let movieTask = api.syncCatalog(credentials: credentials, kind: .movie, ifNoneMatch: movieEtag)
            async let seriesTask = api.syncCatalog(credentials: credentials, kind: .series, ifNoneMatch: seriesEtag)

            let remoteLineup = try await remoteLineupTask
            let safeLineup = AdultGroup.preserveLocalParentalOverrides(local: lineup, incoming: remoteLineup)
            lineup = safeLineup
            store.saveLineup(safeLineup)

            let remoteFavs = try await remoteFavsTask
            favoriteIds = Set(remoteFavs)
            store.saveFavorites(remoteFavs)

            if case let .updated(liveResp, etag) = try await liveTask {
                liveCategories = liveResp.categories
                liveChannels = liveResp.channels.filter { EventWindow.isChannelVisible($0) }
                store.saveCachedCatalog(liveResp, kind: .live)
                store.saveETag(etag, for: .live)
            } else {
                liveChannels = liveChannels.filter { EventWindow.isChannelVisible($0) }
            }
            rebuildLiveIndex()

            if case let .updated(movieResp, etag) = try await movieTask {
                movieCategories = movieResp.categories
                movies = movieResp.channels
                moviesByCategoryId = Dictionary(grouping: movies) { $0.categoryId ?? "" }
                store.saveCachedCatalog(movieResp, kind: .movie)
                store.saveETag(etag, for: .movie)
            }

            if case let .updated(seriesResp, etag) = try await seriesTask {
                seriesCategories = seriesResp.categories
                series = seriesResp.channels
                seriesByCategoryId = Dictionary(grouping: series) { $0.categoryId ?? "" }
                store.saveCachedCatalog(seriesResp, kind: .series)
                store.saveETag(etag, for: .series)
            }

            statusMessage = "Synced \(liveChannels.count) live channels"
        } catch {
            errorMessage = error.localizedDescription
        }
    }

    public func toggleFavorite(_ channel: CloudChannel) {
        if favoriteIds.contains(channel.id) {
            favoriteIds.remove(channel.id)
        } else {
            favoriteIds.insert(channel.id)
        }
        rebuildLiveIndex()
        let ordered = Array(favoriteIds)
        store.saveFavorites(ordered)
        Task {
            try? await api.pushFavorites(credentials: credentials, ids: ordered)
        }
    }

    public var isAdultHiddenLocally: Bool {
        (lineup.hiddenGroups ?? []).contains { AdultGroup.isAdultGroupId($0) }
    }

    public func setAdultHiddenLocally(_ hidden: Bool) {
        var nextHidden = lineup.hiddenGroups ?? []
        if hidden {
            if !nextHidden.contains(where: { AdultGroup.isAdultGroupId($0) }) {
                nextHidden.append(AdultGroup.groupId)
            }
        } else {
            nextHidden.removeAll { AdultGroup.isAdultGroupId($0) }
        }
        lineup.hiddenGroups = nextHidden
        lineup.revision = Int64(Date().timeIntervalSince1970 * 1000)
        store.saveLineup(lineup)
        rebuildLiveIndex()
        Task {
            _ = try? await api.pushLineup(credentials: credentials, lineup: lineup)
        }
    }

    public func setAdultPin(_ rawPin: String) {
        var pins = lineup.groupPins ?? [:]
        let clean = rawPin.trimmingCharacters(in: .whitespacesAndNewlines)
        if clean.isEmpty {
            pins.removeValue(forKey: AdultGroup.groupId)
        } else {
            pins[AdultGroup.groupId] = AdultGroup.pinCodeHash(clean)
        }
        lineup.groupPins = pins
        lineup.revision = Int64(Date().timeIntervalSince1970 * 1000)
        store.saveLineup(lineup)
        Task {
            _ = try? await api.pushLineup(credentials: credentials, lineup: lineup)
        }
    }

    public func isGroupLocked(_ groupId: String) -> Bool {
        guard let hash = lineup.groupPins?[groupId], !hash.isEmpty else { return false }
        return !unlockedGroups.contains(groupId)
    }

    public func unlockGroup(_ groupId: String, withPin pin: String) -> Bool {
        guard let expected = lineup.groupPins?[groupId], !expected.isEmpty else { return true }
        if AdultGroup.pinCodeHash(pin) == expected {
            unlockedGroups.insert(groupId)
            return true
        }
        return false
    }

    public var displayLiveGroups: [CloudCategory] {
        liveIndex.groups
    }

    public func channels(forLiveGroup groupId: String) -> [CloudChannel] {
        liveIndex.channelsByGroupId[groupId] ?? []
    }
}

@main
public struct ClearCastTunerApp: App {
    @StateObject private var appState = AppState()

    public init() {}

    public var body: some Scene {
        WindowGroup {
            Group {
                if appState.isSignedIn {
                    MainShellView()
                } else {
                    SetupView()
                }
            }
            .environmentObject(appState)
            .preferredColorScheme(.dark)
            .tint(ClearCastTheme.gold)
            .task {
                if appState.isSignedIn {
                    await appState.syncAll()
                }
            }
        }
    }
}

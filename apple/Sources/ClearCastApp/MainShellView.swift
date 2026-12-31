import SwiftUI

enum MainTab: String, CaseIterable, Identifiable {
    case live = "Live TV"
    case movies = "Movies"
    case series = "TV Shows"
    case search = "Search"
    case settings = "Settings"

    var id: String { rawValue }

    var systemImage: String {
        switch self {
        case .live: return "tv"
        case .movies: return "film"
        case .series: return "play.rectangle.on.rectangle"
        case .search: return "magnifyingglass"
        case .settings: return "gearshape"
        }
    }
}

struct MainShellView: View {
    @EnvironmentObject private var appState: AppState
    @State private var selectedTab: MainTab = .live
    #if os(iOS)
    @Environment(\.horizontalSizeClass) private var horizontalSizeClass
    #endif

    var body: some View {
        ZStack {
            Group {
                #if os(iOS)
                if horizontalSizeClass == .regular {
                    iPadSidebarShell
                } else {
                    tabShell
                }
                #else
                tabShell
                #endif
            }
            if appState.isSyncing {
                ClearCastTheme.obsidian.ignoresSafeArea()
                VStack(spacing: 16) {
                    ProgressView()
                        .tint(ClearCastTheme.gold)
                    Text("Standby while we grab your data")
                        .font(.headline)
                        .foregroundStyle(ClearCastTheme.textPrimary)
                }
            }
        }
        .fullScreenCover(item: $appState.activeChannel) { channel in
            PlayerView(channel: channel)
                .environmentObject(appState)
        }
    }

    #if os(iOS)
    private var iPadSidebarShell: some View {
        NavigationSplitView {
            List(MainTab.allCases, selection: $selectedTab) { tab in
                Label(tab.rawValue, systemImage: tab.systemImage)
                    .tag(tab)
            }
            .navigationTitle("Olympus IPTV")
            .scrollContentBackground(.hidden)
            .background(ClearCastTheme.obsidian)
        } detail: {
            tabContent(for: selectedTab)
        }
        .background(ClearCastTheme.obsidian)
    }
    #endif

    private var tabShell: some View {
        TabView(selection: $selectedTab) {
            ForEach(MainTab.allCases) { tab in
                tabContent(for: tab)
                    .tabItem {
                        Label(tab.rawValue, systemImage: tab.systemImage)
                    }
                    .tag(tab)
            }
        }
        .background(ClearCastTheme.obsidian)
    }

    @ViewBuilder
    private func tabContent(for tab: MainTab) -> some View {
        switch tab {
        case .live:
            LiveGuideView()
        case .movies:
            MediaCatalogView(kind: .movie)
        case .series:
            MediaCatalogView(kind: .series)
        case .search:
            SearchView()
        case .settings:
            SettingsView()
        }
    }
}

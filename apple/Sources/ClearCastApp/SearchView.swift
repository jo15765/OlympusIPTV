import SwiftUI

struct SearchView: View {
    @EnvironmentObject private var appState: AppState
    @State private var query: String = ""
    @State private var results: [CloudChannel] = []
    @State private var isSearching: Bool = false
    @State private var searchTask: Task<Void, Never>?

    var body: some View {
        NavigationStack {
            ZStack {
                ClearCastTheme.obsidian.ignoresSafeArea()
                VStack(spacing: 12) {
                    HStack(spacing: 10) {
                        Image(systemName: "magnifyingglass")
                            .foregroundStyle(ClearCastTheme.gold)
                        TextField("Search Live TV, Movies, TV Shows…", text: $query)
                            .autocorrectionDisabled()
                            .onChange(of: query) { newValue in
                                scheduleDebouncedSearch(newValue)
                            }
                            .onSubmit {
                                searchTask?.cancel()
                                searchTask = Task { await runSearch(for: query) }
                            }
                        if !query.isEmpty {
                            Button("Clear") {
                                searchTask?.cancel()
                                query = ""
                                results = []
                            }
                            .font(.caption.bold())
                        }
                    }
                    .padding(12)
                    .background(ClearCastTheme.surface, in: RoundedRectangle(cornerRadius: 12))
                    .padding(.horizontal, 16)
                    .padding(.top, 8)

                    if isSearching {
                        Spacer()
                        ProgressView("Searching…")
                        Spacer()
                    } else if results.isEmpty {
                        Spacer()
                        Text(query.trimmingCharacters(in: .whitespaces).isEmpty
                             ? "Type a channel, game, movie, or show name."
                             : "No matches found.")
                            .foregroundStyle(ClearCastTheme.textSecondary)
                        Spacer()
                    } else {
                        List(results) { item in
                            Button {
                                appState.activeChannel = item
                            } label: {
                                HStack(spacing: 12) {
                                    CachedMediaImage(urlString: item.logoUrl, contentMode: .fit) {
                                        Image(systemName: "play.tv").foregroundStyle(ClearCastTheme.gold)
                                    }
                                    .frame(width: 44, height: 32)

                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(item.name)
                                            .font(.subheadline.weight(.semibold))
                                            .foregroundStyle(ClearCastTheme.textPrimary)
                                        Text("\(item.kind?.uppercased() ?? "LIVE") · \(item.groupTitle ?? "")")
                                            .font(.caption)
                                            .foregroundStyle(ClearCastTheme.textSecondary)
                                    }
                                    Spacer()
                                }
                            }
                            .listRowBackground(ClearCastTheme.card)
                        }
                        .scrollContentBackground(.hidden)
                    }
                }
            }
            .navigationTitle("Search")
        }
    }

    private func scheduleDebouncedSearch(_ text: String) {
        searchTask?.cancel()
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 2 else {
            results = []
            isSearching = false
            return
        }
        searchTask = Task {
            try? await Task.sleep(nanoseconds: 300_000_000)
            guard !Task.isCancelled else { return }
            await runSearch(for: trimmed)
        }
    }

    private func runSearch(for rawQuery: String) async {
        let trimmed = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 2 else { return }
        isSearching = true
        defer { isSearching = false }
        do {
            let found = try await appState.api.searchCatalog(credentials: appState.credentials, query: trimmed)
            guard !Task.isCancelled else { return }
            let adultHidden = appState.isAdultHiddenLocally
            results = found.filter { ch in
                if adultHidden && (AdultGroup.isAdultGroup(ch.groupTitle) || AdultGroup.isAdultGroupId(ch.categoryId)) {
                    return false
                }
                return ch.kind != "live" || EventWindow.isChannelVisible(ch)
            }
        } catch {
            if !Task.isCancelled {
                results = []
            }
        }
    }
}

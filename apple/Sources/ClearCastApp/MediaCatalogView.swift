import SwiftUI

struct MediaCatalogView: View {
    @EnvironmentObject private var appState: AppState
    let kind: ContentKind
    @State private var selectedCategoryId: String = "__all__"

    private var title: String {
        kind == .movie ? "Movies" : "TV Shows"
    }

    private var categories: [CloudCategory] {
        kind == .movie ? appState.movieCategories : appState.seriesCategories
    }

    private var items: [CloudChannel] {
        if selectedCategoryId == "__all__" {
            let base = kind == .movie ? appState.movies : appState.series
            return Array(base.prefix(250))
        }
        let map = kind == .movie ? appState.moviesByCategoryId : appState.seriesByCategoryId
        return map[selectedCategoryId] ?? []
    }

    private var cardMinWidth: CGFloat {
        #if os(tvOS)
        return 220
        #else
        return 140
        #endif
    }

    var body: some View {
        NavigationStack {
            ZStack {
                ClearCastTheme.obsidian.ignoresSafeArea()
                VStack(spacing: 12) {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            categoryChip(id: "__all__", name: "All \(title)")
                            ForEach(categories) { cat in
                                if !AdultGroup.isAdultGroup(cat.name) || !appState.isAdultHiddenLocally {
                                    categoryChip(id: cat.id, name: cat.name)
                                }
                            }
                        }
                        .padding(.horizontal, 16)
                    }
                    .padding(.top, 8)

                    if items.isEmpty {
                        Spacer()
                        Text("No \(title.lowercased()) synced yet.")
                            .foregroundStyle(ClearCastTheme.textSecondary)
                        Spacer()
                    } else {
                        ScrollView {
                            LazyVGrid(
                                columns: [GridItem(.adaptive(minimum: cardMinWidth), spacing: 14)],
                                spacing: 16
                            ) {
                                ForEach(items) { item in
                                    Button {
                                        appState.activeChannel = item
                                    } label: {
                                        VStack(alignment: .leading, spacing: 8) {
                                            CachedMediaImage(urlString: item.logoUrl, contentMode: .fill) {
                                                ZStack {
                                                    ClearCastTheme.surface
                                                    Image(systemName: kind == .movie ? "film" : "tv")
                                                        .font(.title2)
                                                        .foregroundStyle(ClearCastTheme.gold)
                                                }
                                            }
                                            .frame(height: cardMinWidth * 1.45)
                                            .clipped()
                                            .clipShape(RoundedRectangle(cornerRadius: 12))

                                            Text(item.name)
                                                .font(.caption.weight(.semibold))
                                                .foregroundStyle(ClearCastTheme.textPrimary)
                                                .lineLimit(2)
                                        }
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                            .padding(16)
                        }
                    }
                }
            }
            .navigationTitle(title)
        }
    }

    private func categoryChip(id: String, name: String) -> some View {
        let selected = selectedCategoryId == id
        return Button {
            selectedCategoryId = id
        } label: {
            Text(name)
                .font(.subheadline.weight(.semibold))
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(selected ? ClearCastTheme.gold : ClearCastTheme.surface, in: Capsule())
                .foregroundStyle(selected ? Color.black : ClearCastTheme.textPrimary)
        }
        .buttonStyle(.plain)
    }
}

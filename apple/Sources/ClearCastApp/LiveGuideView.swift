import SwiftUI

struct LiveGuideView: View {
    @EnvironmentObject private var appState: AppState
    @State private var selectedGroupId: String?
    @State private var pendingUnlockGroup: CloudCategory?
    @State private var pinInput: String = ""
    @State private var pinError: String?

    var body: some View {
        NavigationStack {
            ZStack {
                ClearCastTheme.obsidian.ignoresSafeArea()
                if appState.isSyncing && appState.liveChannels.isEmpty {
                    ProgressView("Loading Live TV Guide…")
                        .foregroundStyle(ClearCastTheme.textSecondary)
                } else {
                    content
                }
            }
            .navigationTitle("Live TV")
            .toolbar {
                ToolbarItem(placement: .automatic) {
                    Button {
                        Task { await appState.syncAll() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                }
            }
            .alert("Enter Group PIN", isPresented: Binding(
                get: { pendingUnlockGroup != nil },
                set: { if !$0 { pendingUnlockGroup = nil; pinInput = ""; pinError = nil } }
            )) {
                SecureField("PIN", text: $pinInput)
                Button("Unlock") {
                    if let group = pendingUnlockGroup {
                        if appState.unlockGroup(group.id, withPin: pinInput) {
                            selectedGroupId = group.id
                            pendingUnlockGroup = nil
                            pinInput = ""
                            pinError = nil
                        } else {
                            pinError = "Incorrect PIN"
                        }
                    }
                }
                Button("Cancel", role: .cancel) {
                    pendingUnlockGroup = nil
                    pinInput = ""
                    pinError = nil
                }
            } message: {
                Text(pinError ?? "This group is protected by a local PIN override.")
            }
        }
    }

    private var content: some View {
        let groups = appState.displayLiveGroups
        let activeId = selectedGroupId ?? groups.first?.id ?? ""
        let channels = appState.channels(forLiveGroup: activeId)

        return VStack(spacing: 12) {
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 10) {
                    ForEach(groups) { group in
                        let isSelected = group.id == activeId
                        let isLocked = appState.isGroupLocked(group.id)
                        Button {
                            if isLocked {
                                pendingUnlockGroup = group
                            } else {
                                selectedGroupId = group.id
                            }
                        } label: {
                            HStack(spacing: 6) {
                                if isLocked {
                                    Image(systemName: "lock.fill")
                                        .font(.caption)
                                }
                                Text(group.name)
                                    .font(.subheadline.weight(.semibold))
                            }
                            .padding(.horizontal, 14)
                            .padding(.vertical, 9)
                            .background(
                                isSelected ? ClearCastTheme.gold : ClearCastTheme.surface,
                                in: Capsule()
                            )
                            .foregroundStyle(isSelected ? Color.black : ClearCastTheme.textPrimary)
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 16)
            }
            .padding(.top, 8)

            if channels.isEmpty {
                Spacer()
                Text("No active live channels in this group.")
                    .foregroundStyle(ClearCastTheme.textSecondary)
                Spacer()
            } else {
                ScrollView {
                    LazyVGrid(
                        columns: [GridItem(.adaptive(minimum: gridCardMinWidth), spacing: 14)],
                        spacing: 14
                    ) {
                        ForEach(channels) { channel in
                            channelCard(channel)
                        }
                    }
                    .padding(16)
                }
            }
        }
    }

    private var gridCardMinWidth: CGFloat {
        #if os(tvOS)
        return 340
        #else
        return 280
        #endif
    }

    private func channelCard(_ channel: CloudChannel) -> some View {
        let isFav = appState.favoriteIds.contains(channel.id)
        return HStack(spacing: 12) {
            Button {
                appState.activeChannel = channel
            } label: {
                HStack(spacing: 12) {
                    CachedMediaImage(urlString: channel.logoUrl, contentMode: .fit) {
                        Image(systemName: "tv")
                            .foregroundStyle(ClearCastTheme.gold)
                    }
                    .frame(width: 48, height: 36)
                    .background(ClearCastTheme.obsidian, in: RoundedRectangle(cornerRadius: 8))

                    VStack(alignment: .leading, spacing: 3) {
                        Text(channel.name)
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(ClearCastTheme.textPrimary)
                            .lineLimit(2)
                        if let grp = channel.groupTitle, !grp.isEmpty {
                            Text(grp)
                                .font(.caption)
                                .foregroundStyle(ClearCastTheme.textSecondary)
                                .lineLimit(1)
                        }
                    }
                    Spacer()
                }
            }
            .buttonStyle(.plain)

            Button {
                appState.toggleFavorite(channel)
            } label: {
                Image(systemName: isFav ? "star.fill" : "star")
                    .foregroundStyle(isFav ? ClearCastTheme.gold : ClearCastTheme.textSecondary)
            }
            .buttonStyle(.plain)
        }
        .padding(12)
        .background(ClearCastTheme.card, in: RoundedRectangle(cornerRadius: 14))
    }
}

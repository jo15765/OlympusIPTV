import SwiftUI

struct SettingsView: View {
    @EnvironmentObject private var appState: AppState
    @State private var showCopySheet: Bool = false
    @State private var pinDraft: String = ""
    @State private var notice: String?

    var body: some View {
        NavigationStack {
            ZStack {
                ClearCastTheme.obsidian.ignoresSafeArea()
                Form {
                    Section("Connected Device") {
                        LabeledContent("Platform", value: AppState.currentPlatformTag.uppercased())
                        LabeledContent("Device ID", value: appState.credentials.deviceId)
                        LabeledContent("Account", value: appState.credentials.email)
                        LabeledContent("Cloud API", value: appState.credentials.cloudUrl)
                    }

                    Section {
                        Toggle(
                            "Hide Adult (Nutflix) on This Device",
                            isOn: Binding(
                                get: { appState.isAdultHiddenLocally },
                                set: { appState.setAdultHiddenLocally($0) }
                            )
                        )
                        HStack {
                            SecureField("Set/Clear Adult PIN (blank clears)", text: $pinDraft)
                            Button("Save PIN") {
                                appState.setAdultPin(pinDraft)
                                pinDraft = ""
                                notice = "Local PIN override updated."
                            }
                        }
                    } header: {
                        Text("Parental Override (Always Protected)")
                    } footer: {
                        Text("Hiding Adult channels or setting a PIN here acts as a permanent local override — pushing config from another device will never un-hide adult channels or clear this PIN.")
                    }

                    Section("Multi-Device Sync") {
                        Button {
                            Task { await appState.syncAll() }
                        } label: {
                            Label(appState.isSyncing ? "Syncing…" : "Sync Catalog & Lineup Now", systemImage: "arrow.triangle.2.circlepath")
                        }
                        .disabled(appState.isSyncing)

                        Button {
                            showCopySheet = true
                        } label: {
                            Label("Copy Config to Other Devices", systemImage: "square.on.square")
                        }
                    }

                    if let notice {
                        Section {
                            Text(notice)
                                .foregroundStyle(ClearCastTheme.gold)
                        }
                    }

                    Section {
                        Button("Sign Out", role: .destructive) {
                            appState.signOut()
                        }
                    }
                }
                .scrollContentBackground(.hidden)
            }
            .navigationTitle("Settings")
            .sheet(isPresented: $showCopySheet) {
                CopyConfigSheet { msg in
                    notice = msg
                }
                .environmentObject(appState)
            }
        }
    }
}

private struct CopyConfigSheet: View {
    @EnvironmentObject private var appState: AppState
    @Environment(\.dismiss) private var dismiss
    let onComplete: (String) -> Void

    @State private var devices: [AccountDevice] = []
    @State private var selectedIds: Set<String> = []
    @State private var isLoading: Bool = true
    @State private var isCopying: Bool = false
    @State private var errorText: String?

    var body: some View {
        NavigationStack {
            ZStack {
                ClearCastTheme.obsidian.ignoresSafeArea()
                VStack(spacing: 12) {
                    if isLoading {
                        ProgressView("Loading devices under your account…")
                    } else if devices.isEmpty {
                        Text("No other registered devices found under this account.")
                            .foregroundStyle(ClearCastTheme.textSecondary)
                            .padding()
                    } else {
                        List(devices) { device in
                            Button {
                                if selectedIds.contains(device.id) {
                                    selectedIds.remove(device.id)
                                } else {
                                    selectedIds.insert(device.id)
                                }
                            } label: {
                                HStack {
                                    Image(systemName: selectedIds.contains(device.id) ? "checkmark.circle.fill" : "circle")
                                        .foregroundStyle(ClearCastTheme.gold)
                                    VStack(alignment: .leading) {
                                        Text(device.name)
                                            .foregroundStyle(ClearCastTheme.textPrimary)
                                        Text("\(device.platform?.uppercased() ?? "DEVICE") · \(device.id)")
                                            .font(.caption)
                                            .foregroundStyle(ClearCastTheme.textSecondary)
                                    }
                                    Spacer()
                                }
                            }
                            .listRowBackground(ClearCastTheme.card)
                        }
                        .scrollContentBackground(.hidden)

                        Text("Target devices' existing adult/PIN restrictions are always preserved.")
                            .font(.caption)
                            .foregroundStyle(ClearCastTheme.textSecondary)
                            .padding(.horizontal)

                        if let errorText {
                            Text(errorText).font(.caption).foregroundStyle(.red)
                        }

                        Button {
                            Task { await performCopy() }
                        } label: {
                            Text(isCopying ? "Copying…" : "Copy Config to \(selectedIds.count) Device(s)")
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 12)
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(selectedIds.isEmpty || isCopying)
                        .padding()
                    }
                }
            }
            .navigationTitle("Copy Config to Devices")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
            }
            .task {
                await loadDevices()
            }
        }
    }

    private func loadDevices() async {
        isLoading = true
        defer { isLoading = false }
        do {
            let all = try await appState.api.fetchDevices(credentials: appState.credentials)
            devices = all.filter { $0.id.caseInsensitiveCompare(appState.credentials.deviceId) != .orderedSame }
        } catch {
            errorText = error.localizedDescription
        }
    }

    private func performCopy() async {
        isCopying = true
        errorText = nil
        defer { isCopying = false }
        do {
            let copied = try await appState.api.cloneConfigToDevices(
                credentials: appState.credentials,
                targetDeviceIds: Array(selectedIds),
                lineup: appState.lineup
            )
            onComplete("Copied config to \(copied.count) device(s). Target adult/PIN overrides were preserved.")
            dismiss()
        } catch {
            errorText = error.localizedDescription
        }
    }
}

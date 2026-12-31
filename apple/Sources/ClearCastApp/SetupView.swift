import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

struct SetupView: View {
    @EnvironmentObject private var appState: AppState
    @State private var cloudUrl: String = ""
    @State private var email: String = ""
    @State private var apiKey: String = ""

    var body: some View {
        ZStack {
            ClearCastTheme.obsidian.ignoresSafeArea()
            ScrollView {
                VStack(spacing: 22) {
                    VStack(spacing: 8) {
                        OlympusLogo(size: 92)
                        Text("Olympus IPTV")
                            .font(.largeTitle.bold())
                            .foregroundStyle(ClearCastTheme.textPrimary)
                        Text("Connect your iPhone, iPad, or Apple TV to your Olympus IPTV cloud.")
                            .font(.subheadline)
                            .foregroundStyle(ClearCastTheme.textSecondary)
                            .multilineTextAlignment(.center)
                    }
                    .padding(.top, 32)

                    VStack(alignment: .leading, spacing: 14) {
                        fieldLabel("Cloud API URL")
                        TextField("https://api.yourdomain.com", text: $cloudUrl)
                            #if os(iOS)
                            .keyboardType(.URL)
                            .textInputAutocapitalization(.never)
                            #endif
                            .autocorrectionDisabled()
                            .padding(14)
                            .background(ClearCastTheme.surface, in: RoundedRectangle(cornerRadius: 12))

                        fieldLabel("Account Email")
                        TextField("you@example.com", text: $email)
                            #if os(iOS)
                            .keyboardType(.emailAddress)
                            .textInputAutocapitalization(.never)
                            #endif
                            .autocorrectionDisabled()
                            .padding(14)
                            .background(ClearCastTheme.surface, in: RoundedRectangle(cornerRadius: 12))

                        fieldLabel("API Secret Key (Optional)")
                        SecureField("X-Olympus-Api-Key", text: $apiKey)
                            .padding(14)
                            .background(ClearCastTheme.surface, in: RoundedRectangle(cornerRadius: 12))
                    }
                    .frame(maxWidth: 520)

                    if let error = appState.errorMessage {
                        Text(error)
                            .font(.footnote)
                            .foregroundStyle(.red)
                            .multilineTextAlignment(.center)
                            .frame(maxWidth: 520)
                    }

                    Button {
                        Task {
                            await appState.signIn(cloudUrl: cloudUrl, email: email, apiKey: apiKey)
                        }
                    } label: {
                        HStack(spacing: 10) {
                            if appState.isSyncing {
                                ProgressView()
                            }
                            Text(appState.isSyncing ? "Connecting…" : "Sign In & Sync")
                                .font(.headline)
                        }
                        .frame(maxWidth: 520)
                        .padding(.vertical, 14)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(cloudUrl.trimmingCharacters(in: .whitespaces).isEmpty || email.trimmingCharacters(in: .whitespaces).isEmpty || appState.isSyncing)
                }
                .padding(24)
            }
        }
        .onAppear {
            if cloudUrl.isEmpty { cloudUrl = appState.credentials.cloudUrl }
            if email.isEmpty { email = appState.credentials.email }
            if apiKey.isEmpty { apiKey = appState.credentials.apiKey }
        }
    }

    private func fieldLabel(_ text: String) -> some View {
        Text(text)
            .font(.caption.bold())
            .foregroundStyle(ClearCastTheme.gold)
            .textCase(.uppercase)
    }
}

struct OlympusLogo: View {
    var size: CGFloat = 72

    var body: some View {
        Group {
            #if canImport(UIKit)
            if let image = UIImage(named: "olympus_logo") ?? UIImage(named: "olympus_logo.png") {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFit()
            } else if let url = Bundle.main.url(forResource: "olympus_logo", withExtension: "png"),
                      let image = UIImage(contentsOfFile: url.path) {
                Image(uiImage: image)
                    .resizable()
                    .scaledToFit()
            } else {
                Image(systemName: "bolt.circle.fill")
                    .font(.system(size: size * 0.55, weight: .semibold))
                    .foregroundStyle(ClearCastTheme.gold)
            }
            #else
            Image(systemName: "bolt.circle.fill")
                .font(.system(size: size * 0.55, weight: .semibold))
                .foregroundStyle(ClearCastTheme.gold)
            #endif
        }
        .frame(width: size, height: size)
        .accessibilityLabel("Olympus IPTV")
    }
}

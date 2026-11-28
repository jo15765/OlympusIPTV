import AVFoundation
import AVKit
import SwiftUI

struct PlayerView: View {
    @EnvironmentObject private var appState: AppState
    @Environment(\.dismiss) private var dismiss
    let channel: CloudChannel

    @State private var player: AVPlayer?
    @State private var statusBanner: String?
    @State private var alternates: [AlternateStream] = []
    @State private var alternateIndex: Int = -1
    @State private var failureObserver: NSObjectProtocol?
    @State private var statusObservation: NSKeyValueObservation?

    var body: some View {
        ZStack(alignment: .topLeading) {
            Color.black.ignoresSafeArea()

            if let player {
                VideoPlayer(player: player)
                    .ignoresSafeArea()
            } else {
                ProgressView("Tuning \(channel.name)…")
                    .foregroundStyle(.white)
            }

            HStack(spacing: 12) {
                Button {
                    stopPlayback()
                    dismiss()
                } label: {
                    Label("Back", systemImage: "chevron.left")
                        .font(.subheadline.bold())
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(.ultraThinMaterial, in: Capsule())
                }
                .buttonStyle(.plain)

                if let statusBanner {
                    Text(statusBanner)
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(.ultraThinMaterial, in: Capsule())
                }

                Spacer()

                Button {
                    Task { await tryNextAlternate() }
                } label: {
                    Label("Failover", systemImage: "arrow.triangle.2.circlepath")
                        .font(.caption.bold())
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(.ultraThinMaterial, in: Capsule())
                }
                .buttonStyle(.plain)
            }
            .padding(20)
        }
        .onAppear {
            startStream(urlString: channel.streamUrl, label: channel.name)
            Task {
                await appState.api.sendTelemetryHeartbeat(
                    credentials: appState.credentials,
                    channelId: channel.id,
                    channelName: channel.name,
                    event: "play"
                )
            }
        }
        .onDisappear {
            stopPlayback()
        }
    }

    private func startStream(urlString: String, label: String) {
        stopPlayback()
        guard let url = URL(string: urlString) else {
            statusBanner = "Invalid stream URL"
            return
        }
        #if os(iOS) || os(tvOS)
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback, options: [])
        try? AVAudioSession.sharedInstance().setActive(true)
        #endif

        let item = AVPlayerItem(url: url)
        item.preferredForwardBufferDuration = 1.2
        let avPlayer = AVPlayer(playerItem: item)
        avPlayer.automaticallyWaitsToMinimizeStalling = true
        avPlayer.allowsExternalPlayback = true
        player = avPlayer
        statusBanner = label

        statusObservation = item.observe(\.status, options: [.new]) { observedItem, _ in
            if observedItem.status == .failed {
                Task { @MainActor in
                    await tryNextAlternate()
                }
            }
        }

        failureObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            queue: .main
        ) { _ in
            Task { @MainActor in
                await tryNextAlternate()
            }
        }

        avPlayer.play()
    }

    private func tryNextAlternate() async {
        if alternates.isEmpty {
            alternates = (try? await appState.api.fetchAlternates(credentials: appState.credentials, channelId: channel.id)) ?? []
        }
        let nextIdx = alternateIndex + 1
        guard nextIdx < alternates.count else {
            statusBanner = "No backup stream available"
            await appState.api.sendTelemetryHeartbeat(
                credentials: appState.credentials,
                channelId: channel.id,
                channelName: channel.name,
                event: "failover_exhausted"
            )
            return
        }
        alternateIndex = nextIdx
        let alt = alternates[nextIdx]
        let sourceLabel = alt.providerName ?? "Backup #\(nextIdx + 1)"
        startStream(urlString: alt.streamUrl, label: "Switched to \(sourceLabel)")
        await appState.api.sendTelemetryHeartbeat(
            credentials: appState.credentials,
            channelId: channel.id,
            channelName: channel.name,
            event: "failover_switch"
        )
    }

    private func stopPlayback() {
        statusObservation?.invalidate()
        statusObservation = nil
        if let observer = failureObserver {
            NotificationCenter.default.removeObserver(observer)
            failureObserver = nil
        }
        player?.pause()
        player = nil
    }
}

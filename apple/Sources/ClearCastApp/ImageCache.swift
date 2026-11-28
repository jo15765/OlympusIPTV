import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

#if canImport(UIKit)
final class MediaImageCache: @unchecked Sendable {
    static let shared = MediaImageCache()

    private let memory = NSCache<NSString, UIImage>()
    private let session: URLSession

    private init() {
        memory.countLimit = 180
        memory.totalCostLimit = 32 * 1024 * 1024
        let config = URLSessionConfiguration.default
        config.urlCache = URLCache(
            memoryCapacity: 16 * 1024 * 1024,
            diskCapacity: 50 * 1024 * 1024,
            diskPath: "ClearCastImageCache"
        )
        config.requestCachePolicy = .returnCacheDataElseLoad
        config.timeoutIntervalForRequest = 10
        session = URLSession(configuration: config)
    }

    func cached(for key: String) -> UIImage? {
        memory.object(forKey: key as NSString)
    }

    func load(urlString: String) async -> UIImage? {
        if let hit = memory.object(forKey: urlString as NSString) {
            return hit
        }
        guard let url = URL(string: urlString) else { return nil }
        do {
            let (data, _) = try await session.data(from: url)
            guard let img = UIImage(data: data) else { return nil }
            let cost = Int(img.size.width * img.size.height * img.scale * img.scale * 4)
            memory.setObject(img, forKey: urlString as NSString, cost: cost)
            return img
        } catch {
            return nil
        }
    }
}
#endif

struct CachedMediaImage<Placeholder: View>: View {
    let urlString: String?
    let contentMode: ContentMode
    @ViewBuilder let placeholder: () -> Placeholder

    #if canImport(UIKit)
    @State private var loaded: UIImage?
    #endif

    var body: some View {
        #if canImport(UIKit)
        Group {
            if let loaded {
                Image(uiImage: loaded)
                    .resizable()
                    .aspectRatio(contentMode: contentMode)
            } else {
                placeholder()
            }
        }
        .task(id: urlString) {
            guard let raw = urlString, !raw.isEmpty else {
                loaded = nil
                return
            }
            if let hit = MediaImageCache.shared.cached(for: raw) {
                loaded = hit
                return
            }
            loaded = await MediaImageCache.shared.load(urlString: raw)
        }
        #else
        placeholder()
        #endif
    }
}

import UIKit
import Foundation
import ImageIO

/// Image loading with memory + disk cache, multi-host failover, and JM page de-scrambling.
final class ImagePipe {
    static let shared = ImagePipe()

    /// Built-in fallback order; the live pool is managed by LineStore.
    static var imageHosts: [String] { LineStore.builtinIMG }

    static func coverURLString(albumId: String) -> String {
        "https://\(LineStore.shared.imgHosts().first ?? imageHosts[0])/media/albums/\(albumId)_3x4.jpg"
    }
    static func coverPath(albumId: String) -> String { "/media/albums/\(albumId)_3x4.jpg" }
    static func pagePath(chapterId: String, file: String) -> String { "/media/photos/\(chapterId)/\(file)" }

    private let memCache = NSCache<NSString, UIImage>()
    private let session: URLSession
    private let diskDir: URL
    private let inFlightLock = NSLock()
    private var inFlight: [String: Task<UIImage?, Never>] = [:]

    private init() {
        let cfg = URLSessionConfiguration.default
        cfg.timeoutIntervalForRequest = 8
        cfg.timeoutIntervalForResource = 12
        session = URLSession(configuration: cfg)
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        diskDir = base.appendingPathComponent("JMImages", isDirectory: true)
        try? FileManager.default.createDirectory(at: diskDir, withIntermediateDirectories: true)
        memCache.countLimit = 160
        memCache.totalCostLimit = 96 * 1024 * 1024
    }

    /// Disk usage of the image cache (Caches/JMImages), for the storage page.
    func diskCacheUsage() -> (bytes: Int64, files: Int) {
        let fm = FileManager.default
        guard let entries = try? fm.contentsOfDirectory(at: diskDir, includingPropertiesForKeys: [.fileSizeKey]) else {
            return (0, 0)
        }
        var bytes: Int64 = 0
        var files = 0
        for url in entries {
            if let size = (try? url.resourceValues(forKeys: [.fileSizeKey]))?.fileSize {
                bytes += Int64(size)
                files += 1
            }
        }
        return (bytes, files)
    }

    /// Drop every cached image, on disk and in memory.
    func clearDiskCache() {
        let fm = FileManager.default
        if let entries = try? fm.contentsOfDirectory(at: diskDir, includingPropertiesForKeys: nil) {
            for url in entries { try? fm.removeItem(at: url) }
        }
        memCache.removeAllObjects()
    }

    /// Load an image by path (e.g. /media/albums/123_3x4.jpg).
    /// Deduplicates concurrent loads for the same key and runs IO/decode/descramble off main.
    func load(path: String, scrambleNum: Int = 0, targetWidth: CGFloat = 0) async -> UIImage? {
        let key = "\(path)#\(scrambleNum)#\(Int(targetWidth))"
        let memKey = key as NSString
        if let hit = memCache.object(forKey: memKey) { return hit }

        let task: Task<UIImage?, Never>
        inFlightLock.lock()
        if let hit = memCache.object(forKey: memKey) {
            inFlightLock.unlock()
            return hit
        }
        if let existing = inFlight[key] {
            task = existing
        } else {
            let created = Task.detached(priority: .userInitiated) { [self] () -> UIImage? in
                let result = await loadOffMain(path: path, scrambleNum: scrambleNum, targetWidth: targetWidth)
                if let result {
                    let cost = Int(result.size.width * result.scale) * Int(result.size.height * result.scale) * 4
                    memCache.setObject(result, forKey: memKey, cost: cost)
                }
                inFlightLock.lock()
                inFlight.removeValue(forKey: key)
                inFlightLock.unlock()
                return result
            }
            inFlight[key] = created
            task = created
        }
        inFlightLock.unlock()
        return await task.value
    }

    private enum FetchEvent {
        case success(host: String, data: Data, img: UIImage)
        case failure(host: String, shouldCooldown: Bool)
        case hedgeTick
    }

    private func loadOffMain(path: String, scrambleNum: Int, targetWidth: CGFloat) async -> UIImage? {
        let fileKey = JMCrypto.md5Hex(path)
        let fileURL = diskDir.appendingPathComponent(fileKey)
        let raw: UIImage?
        if let data = try? Data(contentsOf: fileURL), let img = Self.decode(data, targetWidth: targetWidth) {
            raw = img
        } else if let (host, data, img) = await fetchWithRace(path: path, targetWidth: targetWidth) {
            try? data.write(to: fileURL, options: .atomic)
            LineStore.shared.promoteImgHost(host)
            raw = img
        } else {
            raw = nil
        }
        guard let downloaded = raw else { return nil }
        if scrambleNum > 0 { return Self.descramble(downloaded, num: scrambleNum) }
        return await downloaded.byPreparingForDisplay() ?? downloaded
    }

    /// Single-page total cap: host racing must not run wave after wave
    /// past 18s on a hung connection; fail so the reader can retry.
    private func fetchWithRace(path: String, targetWidth: CGFloat) async -> (String, Data, UIImage)? {
        await withTaskGroup(of: (String, Data, UIImage)?.self) { group in
            group.addTask { await self.fetchWithRaceInner(path: path, targetWidth: targetWidth) }
            group.addTask {
                try? await Task.sleep(nanoseconds: 18_000_000_000)
                return nil
            }
            for await result in group {
                group.cancelAll()
                return result
            }
            return nil
        }
    }

    private func fetchWithRaceInner(path: String, targetWidth: CGFloat) async -> (String, Data, UIImage)? {
        let hosts = LineStore.shared.orderedImgHosts()
        guard let primary = hosts.first else { return nil }
        if hosts.count == 1 {
            if case let .success(h, data, img) = await fetchOne(host: primary, path: path, targetWidth: targetWidth) {
                return (h, data, img)
            }
            return nil
        }

        return await withTaskGroup(of: FetchEvent.self) { group in
            var queue = Array(hosts.dropFirst())
            var waveLaunched = false
            var currentWaveRemaining = 0

            func launchNextWave() {
                guard !queue.isEmpty else { return }
                waveLaunched = true
                let batch = Array(queue.prefix(3))
                queue.removeFirst(batch.count)
                currentWaveRemaining += batch.count
                for h in batch {
                    group.addTask { await self.fetchOne(host: h, path: path, targetWidth: targetWidth) }
                }
            }

            group.addTask { await self.fetchOne(host: primary, path: path, targetWidth: targetWidth) }
            group.addTask {
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                return .hedgeTick
            }

            for await event in group {
                switch event {
                case let .success(host, data, img):
                    group.cancelAll()
                    return (host, data, img)
                case let .failure(host, shouldCooldown):
                    if shouldCooldown { LineStore.shared.markImgBad(host) }
                    if host == primary {
                        if !waveLaunched { launchNextWave() }
                    } else {
                        currentWaveRemaining -= 1
                        if currentWaveRemaining == 0 { launchNextWave() }
                    }
                case .hedgeTick:
                    if !waveLaunched { launchNextWave() }
                }
            }
            return nil
        }
    }

    private func fetchOne(host: String, path: String, targetWidth: CGFloat) async -> FetchEvent {
        guard let url = URL(string: "https://\(host)\(path)") else {
            return .failure(host: host, shouldCooldown: false)
        }
        var req = URLRequest(url: url)
        req.timeoutInterval = 8
        req.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15", forHTTPHeaderField: "User-Agent")
        do {
            let (data, resp) = try await session.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? -1
            if code != 200 {
                return .failure(host: host, shouldCooldown: !(400..<500).contains(code))
            }
            guard let img = Self.decode(data, targetWidth: targetWidth) else {
                return .failure(host: host, shouldCooldown: true)
            }
            return .success(host: host, data: data, img: img)
        } catch is CancellationError {
            return .failure(host: host, shouldCooldown: false)
        } catch let err as URLError where err.code == .cancelled {
            return .failure(host: host, shouldCooldown: false)
        } catch {
            return .failure(host: host, shouldCooldown: !Task.isCancelled)
        }
    }

    /// Decode with optional ImageIO thumbnail downsampling (much cheaper than full-size decode).
    private static func decode(_ data: Data, targetWidth: CGFloat) -> UIImage? {
        guard targetWidth > 0,
              let src = CGImageSourceCreateWithData(data as CFData, nil) else {
            return UIImage(data: data)
        }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: Int(targetWidth),
        ]
        guard let cg = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else {
            return UIImage(data: data)
        }
        return UIImage(cgImage: cg)
    }

    func preload(path: String, scrambleNum: Int = 0) {
        Task.detached(priority: .utility) { _ = await self.load(path: path, scrambleNum: scrambleNum) }
    }

    // MARK: - de-scrambling (verified against the live site, 2026-11-01)

    /// Number of horizontal bands a page was shuffled into. `stem` is the file name without extension.
    static func splitNum(chapterId: String, stem: String) -> Int {
        let aid = Int(chapterId) ?? 0
        if aid < 220980 { return 0 }
        if aid < 268850 { return 10 }
        let x = aid < 421926 ? 10 : 8
        let hex = JMCrypto.md5Hex("\(aid)\(stem)")
        guard let last = hex.last, let scalar = last.unicodeScalars.first else { return 0 }
        return (Int(scalar.value) % x) * 2 + 2
    }

    /// The site shuffles pages by reversing the order of horizontal bands
    /// (the remainder rows ride with the bottom band). This restores the original.
    /// Final displayable image re-encoded as JPEG — used by the downloader so saved
    /// pages are ordinary files any app can open (descramble already applied).
    func loadJPEG(path: String, scrambleNum: Int) async -> Data? {
        guard let img = await load(path: path, scrambleNum: scrambleNum) else { return nil }
        return img.jpegData(compressionQuality: 0.97)
    }

    static func descramble(_ image: UIImage, num: Int) -> UIImage {
        guard num > 0, let cg = image.cgImage else { return image }
        let w = cg.width, h = cg.height
        guard h >= num else { return image }
        let over = h % num
        let base = h / num
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: w, height: h), format: format)
        return renderer.image { _ in
            for i in 0..<num {
                var move = base
                let ySrc = h - (move * (i + 1)) - over
                var yDst = move * i
                if i == 0 { move += over } else { yDst += over }
                guard move > 0,
                      let band = cg.cropping(to: CGRect(x: 0, y: ySrc, width: w, height: move)) else { continue }
                UIImage(cgImage: band, scale: 1, orientation: .up)
                    .draw(in: CGRect(x: 0, y: yDst, width: w, height: move))
            }
        }
    }
}

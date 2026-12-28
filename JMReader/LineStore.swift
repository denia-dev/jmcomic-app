import Foundation

/// One API line as published in JM's official domain file (host + display name).
struct APILine: Codable, Equatable {
    var host: String
    var name: String
}

/// Domain pools for the API and image CDNs, with three sources merged:
///  1. built-in snapshot of JM's official domain file (verified 2026-11-04),
///  2. JM's official domain-distribution file (bytepluses newsvr-2025.txt,
///     AES-encrypted; decrypted with the same public client key the whole
///     ecosystem uses), refreshed at most every 6 hours,
///  3. a fallback list hosted on the user's own Cloudflare (my-modules),
///     only consulted to merge in extra official hosts.
/// Only official JM domains ever enter the pool — no third-party mirrors,
/// so the login token is never sent anywhere else.
final class LineStore {
    static let shared = LineStore()

    // Synced 2026-12-24 to the official 5 lines, cdnbtd.cc kept at the tail.
    static let builtinAPI: [APILine] = [
        APILine(host: "www.cdnbtd.net", name: "线路1"),
        APILine(host: "www.cdnutc.cc", name: "线路2"),
        APILine(host: "www.cdngwc.net", name: "线路3"),
        APILine(host: "www.cdngwc.club", name: "线路4"),
        APILine(host: "www.cdnbtd.me", name: "线路5"),
        APILine(host: "www.cdnbtd.cc", name: "线路6"),
    ]

    static let builtinIMG: [String] = [
        "cdn-msp.jmdanjonproxy.vip",
        "cdn-msp2.jmdanjonproxy.vip",
        "cdn-msp.jmdanjonproxy.xyz",
        "cdn-msp12.jmdanjonproxy.xyz",
        "cdn-msp2.jmapiproxy1.cc",
        "cdn-msp3.jmapiproxy1.cc",
        "cdn-msp3.jmapiproxy3.cc",
        "cdn-msp.jmapiproxy1.cc",
        "cdn-msp.jmapiproxy2.cc",
        "cdn-msp2.jmapiproxy2.cc",
        "cdn-msp3.jmapiproxy2.cc",
        "cdn-msp.jmapinodeudzn.net",
        "cdn-msp3.jmapinodeudzn.net",
    ]

    private static let domainFileURLs = [
        "https://rup4a04-c01.tos-ap-southeast-1.bytepluses.com/newsvr-2025.txt",
        "https://rup4a04-c02.tos-cn-hongkong.bytepluses.com/newsvr-2025.txt",
        "https://rup4a04-c03.tos-cn-beijing.bytepluses.com.cn/newsvr-2025.txt",
    ]
    private static let fallbackListURL = "https://my-modules.peimingliang8.workers.dev/jm/domains.json"
    /// Public client key for JM's domain file (ships in every open client).
    private static let domainFileSecret = "diosfjckwpqpdfjkvnqQjsik"

    private let lock = NSLock()
    private var apiPool: [APILine]
    private var imgPool: [String]
    private var lastRefresh: Date?
    private var badImgUntil: [String: Date] = [:]

    private let d = UserDefaults.standard
    private enum K {
        static let apiPool = "line.apiPool.v1"
        static let imgPool = "line.imgPool.v1"
        static let apiManual = "line.apiManual.v1"
        static let imgManual = "line.imgManual.v1"
        static let lastRefresh = "line.lastRefresh.v1"
    }

    /// A plausible public host name: dot-separated labels of letters,
    /// digits and inner hyphens, alphabetic final label. Anything else
    /// (URLs, paths, IPs, whitespace, control characters) is rejected so
    /// a malformed remote list can never enter the pools.
    static func isValidHost(_ host: String) -> Bool {
        guard (4...253).contains(host.count), host == host.lowercased() else { return false }
        let labels = host.split(separator: ".", omittingEmptySubsequences: false)
        guard labels.count >= 2 else { return false }
        for label in labels {
            guard !label.isEmpty, label.count <= 63,
                  label.first != "-", label.last != "-",
                  label.allSatisfy({ $0.isASCII && ($0.isLowercase || $0.isNumber || $0 == "-") })
            else { return false }
        }
        let tld = labels[labels.count - 1]
        return tld.count >= 2 && tld.allSatisfy({ $0.isASCII && $0.isLowercase })
    }

    /// Validate a remote host list as a whole: every entry must be a
    /// string host name and the list must stay within a sane size.
    /// Returns the cleaned list, or nil when the shape is wrong.
    private static func validHostList(_ value: Any?, cap: Int) -> [String]? {
        guard let value else { return [] }
        guard let arr = value as? [Any], arr.count <= cap else { return nil }
        var out: [String] = []
        for entry in arr {
            guard let raw = entry as? String else { return nil }
            let host = raw.trimmingCharacters(in: .whitespaces).lowercased()
            guard isValidHost(host) else { return nil }
            if !out.contains(host) { out.append(host) }
        }
        return out
    }

    private init() {
        if let data = d.data(forKey: K.apiPool),
           let decoded = try? JSONDecoder().decode([APILine].self, from: data) {
            let saved = decoded.filter { Self.isValidHost($0.host) }
            if !saved.isEmpty {
            // Merge-only: pick up newly synced built-in lines.
            let missing = Self.builtinAPI.filter { b in !saved.contains(where: { $0.host == b.host }) }
            apiPool = saved + missing
            } else {
                apiPool = Self.builtinAPI
            }
        } else {
            apiPool = Self.builtinAPI
        }
        if let rawSaved = d.stringArray(forKey: K.imgPool) {
            let saved = rawSaved.filter { Self.isValidHost($0) }
            if !saved.isEmpty {
            let missing = Self.builtinIMG.filter { !saved.contains($0) }
            imgPool = saved + missing
            } else {
                imgPool = Self.builtinIMG
            }
        } else {
            imgPool = Self.builtinIMG
        }
        if let t = d.object(forKey: K.lastRefresh) as? Date { lastRefresh = t }
    }

    // MARK: - pools

    func apiLines() -> [APILine] { lock.lock(); defer { lock.unlock() }; return apiPool }
    func apiHosts() -> [String] { apiLines().map(\.host) }
    func imgHosts() -> [String] { lock.lock(); defer { lock.unlock() }; return imgPool }
    func refreshedAt() -> Date? { lock.lock(); defer { lock.unlock() }; return lastRefresh }

    /// Manual pin first (never duplicated), then healthy hosts, then cooling-down hosts at tail.
    func orderedImgHosts() -> [String] {
        let manual = manualIMGHost
        lock.lock()
        defer { lock.unlock() }
        let now = Date()
        badImgUntil = badImgUntil.filter { $0.value > now }
        let rest = manual == nil ? imgPool : imgPool.filter { $0 != manual }
        let healthy = rest.filter { badImgUntil[$0] == nil }
        let cooling = rest.filter { badImgUntil[$0] != nil }
        if let manual { return [manual] + healthy + cooling }
        return healthy + cooling
    }

    func markImgBad(_ host: String, cooldown: TimeInterval = 60) {
        lock.lock()
        badImgUntil[host] = Date().addingTimeInterval(cooldown)
        lock.unlock()
    }

    func promoteImgHost(_ host: String) {
        let isManual = manualIMGHost != nil
        lock.lock()
        defer { lock.unlock() }
        badImgUntil.removeValue(forKey: host)
        if isManual { return }
        guard imgPool.first != host else { return }
        imgPool.removeAll { $0 == host }
        imgPool.insert(host, at: 0)
        d.set(imgPool, forKey: K.imgPool)
    }

    func reorderAPIByLatency(_ latencies: [String: Int]) {
        guard manualAPIHost == nil, !latencies.isEmpty else { return }
        lock.lock()
        apiPool.sort { (latencies[$0.host] ?? Int.max) < (latencies[$1.host] ?? Int.max) }
        if let data = try? JSONEncoder().encode(apiPool) { d.set(data, forKey: K.apiPool) }
        lock.unlock()
    }

    func reorderIMGByLatency(_ latencies: [String: Int]) {
        guard manualIMGHost == nil, !latencies.isEmpty else { return }
        lock.lock()
        for host in latencies.keys { badImgUntil.removeValue(forKey: host) }
        imgPool.sort { (latencies[$0] ?? Int.max) < (latencies[$1] ?? Int.max) }
        d.set(imgPool, forKey: K.imgPool)
        lock.unlock()
    }

    // MARK: - manual selection (nil = automatic)

    var manualAPIHost: String? {
        get { let v = d.string(forKey: K.apiManual); return (v?.isEmpty == false) ? v : nil }
        set { d.set(newValue ?? "", forKey: K.apiManual) }
    }
    var manualIMGHost: String? {
        get { let v = d.string(forKey: K.imgManual); return (v?.isEmpty == false) ? v : nil }
        set { d.set(newValue ?? "", forKey: K.imgManual) }
    }

    // MARK: - remote refresh

    /// Refresh pools from the official domain file; the CF fallback only adds
    /// hosts, it never removes official ones. Throttled to once per 6 hours
    /// unless `force` is set (the settings page's manual refresh).
    func refreshIfStale(force: Bool = false) async {
        if !force, let last = refreshedAt(), Date().timeIntervalSince(last) < 6 * 3600 { return }
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 12
        let session = URLSession(configuration: cfg)

        var newAPI: [APILine]?
        for urlString in Self.domainFileURLs {
            guard let url = URL(string: urlString),
                  let (data, _) = try? await session.data(from: url),
                  let text = String(data: data, encoding: .utf8) else { continue }
            if let lines = Self.decryptDomainFile(text), !lines.isEmpty { newAPI = lines; break }
        }

        var extraAPI: [APILine] = []
        var extraIMG: [String] = []
        var fallbackOk = false
        if let url = URL(string: Self.fallbackListURL),
           let (data, _) = try? await session.data(from: url),
           let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
           // Validate the whole payload before touching the pools: a
           // malformed list keeps the cached pools exactly as they are.
           let apiHosts = Self.validHostList(obj["api"], cap: 64),
           let imgHosts = Self.validHostList(obj["img"], cap: 128) {
            fallbackOk = true
            extraAPI = apiHosts.map { APILine(host: $0, name: "") }
            extraIMG = imgHosts
        }

        lock.lock()
        if let newAPI {
            var merged = newAPI
            for line in extraAPI where !merged.contains(where: { $0.host == line.host }) {
                merged.append(line)
            }
            let byHost = Dictionary(merged.map { ($0.host, $0) }, uniquingKeysWith: { first, _ in first })
            var kept = apiPool.compactMap { byHost[$0.host] }
            for line in merged where !kept.contains(where: { $0.host == line.host }) {
                kept.append(line)
            }
            apiPool = kept
            if let data = try? JSONEncoder().encode(kept) { d.set(data, forKey: K.apiPool) }
        } else if !extraAPI.isEmpty {
            let fresh = extraAPI.filter { line in !apiPool.contains(where: { $0.host == line.host }) }
            apiPool = apiPool + fresh
            if let data = try? JSONEncoder().encode(apiPool) { d.set(data, forKey: K.apiPool) }
        }
        if !extraIMG.isEmpty {
            let fresh = extraIMG.filter { !imgPool.contains($0) }
            imgPool = imgPool + fresh
            d.set(imgPool, forKey: K.imgPool)
        }
        if newAPI != nil || fallbackOk {
            lastRefresh = Date()
            d.set(lastRefresh, forKey: K.lastRefresh)
        }
        lock.unlock()
    }

    /// The domain file is base64 AES-256-ECB, key = md5(secret) hex string —
    /// the same construction as the API response envelope.
    static func decryptDomainFile(_ raw: String) -> [APILine]? {
        let cleaned = raw.filter { $0.isASCII && !$0.isWhitespace }
        guard !cleaned.isEmpty else { return nil }
        let key = JMCrypto.md5Hex(domainFileSecret)
        guard let plain = JMCrypto.aesECBDecrypt(base64: cleaned, keyString: key),
              let obj = (try? JSONSerialization.jsonObject(with: plain)) as? [String: Any] else { return nil }
        if let pairs = obj["jm3_Server"] as? [[String]] {
            let lines = pairs.compactMap { p -> APILine? in
                guard p.count >= 2, isValidHost(p[0]) else { return nil }
                let name = String(p[1].unicodeScalars
                    .filter { !CharacterSet.controlCharacters.contains($0) }
                    .prefix(32))
                return APILine(host: p[0], name: name)
            }
            if !lines.isEmpty { return lines }
        }
        if let servers = obj["Server"] as? [String] {
            let lines = servers.enumerated().compactMap { pair -> APILine? in
                guard isValidHost(pair.element) else { return nil }
                return APILine(host: pair.element, name: "线路\(pair.offset + 1)")
            }
            if !lines.isEmpty { return lines }
        }
        return nil
    }

    // MARK: - speed test

    private static let probeSession: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 10
        cfg.timeoutIntervalForResource = 10
        return URLSession(configuration: cfg)
    }()

    /// Milliseconds for a /setting round trip, or nil when the host fails.
    static func measureAPI(host: String) async -> Int? {
        var comps = URLComponents(string: "https://\(host)/setting")!
        comps.queryItems = [URLQueryItem(name: "app_img_shunt", value: "1"),
                            URLQueryItem(name: "lang", value: "CN")]
        guard let url = comps.url else { return nil }
        var req = URLRequest(url: url)
        req.timeoutInterval = 10
        let start = Date()
        guard let (_, resp) = try? await probeSession.data(for: req),
              (resp as? HTTPURLResponse)?.statusCode == 200 else { return nil }
        return Int(Date().timeIntervalSince(start) * 1000)
    }

    /// Milliseconds to fetch one real cover image, or nil on failure.
    static func measureIMG(host: String) async -> Int? {
        guard let url = URL(string: "https://\(host)/media/albums/310311_3x4.jpg") else { return nil }
        var req = URLRequest(url: url)
        req.timeoutInterval = 10
        let start = Date()
        guard let (data, resp) = try? await probeSession.data(for: req),
              (resp as? HTTPURLResponse)?.statusCode == 200, !data.isEmpty else { return nil }
        return Int(Date().timeIntervalSince(start) * 1000)
    }
}

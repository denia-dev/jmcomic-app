import SwiftUI
import UIKit

// MARK: - 紳士漫畫 (wnacg) second source
//
// HTML-scraping source living inside the home tab.
// Layout mirrors the JM side: grid metrics match ComicGrid (user's
// gridColumns setting, 13/18 spacing, 14pt side margins), cells use a
// pinned 3:4 cover slot, detail follows DetailView's structure, reader is
// the black vertical-scroll surface with tap-to-toggle chrome.
//
// Parsing (verified 2026-12-13):
//   list   GET /albums-index-page-{N}.html
//   search GET /search/?q={keyword}  (pagination via &p={N}, best effort)
//   item   <li class="cate-N"><a class="ImgA" href="/photos-index-aid-{aid}.html">
//          <img src="//t4.qy0.ru/data/t/...webp"/></a><a class="txtA">标题</a>
//          <span class="info">26張圖片，創建於2026-12-13</span></li>
//   cate   GET /albums-index-cate-{id}[-page-{N}].html (same list markup)
//   tag    GET /albums-index-tag-{encoded}[-page-{N}].html (same markup)
//   detail GET /photos-index-aid-{aid}.html: category link
//          (/albums-index-cate-{id}.html "同人誌／漢化"), uploader
//          (/albums-user-uid-{uid}.html), tags
//          (<a class="dv-tag" href="/albums-index-tag-{encoded}.html">name</a>),
//          intro (<div class="dv-desc-text">, "暫無簡介" when empty)
//   pages  GET /photos-item-aid-{aid}.html (Referer slide page) returns JS
//          mReader.initData({"page_url":["http://img5.qy0.ru/.../001.webp?verify=..."]})
//          verify signatures expire, so page URLs are fetched on reader open.

// MARK: models

struct WnacgComic: Identifiable, Codable, Equatable {
    var aid: String
    var title: String
    var cover: String        // https URL string
    var pages: Int
    var date: String
    var id: String { aid }
    var coverURL: URL? { URL(string: cover) }
}

struct WnacgHistoryEntry: Codable, Identifiable {
    var aid: String
    var title: String
    var cover: String
    var pages: Int
    var page: Int            // last read page, 1-based
    var time: TimeInterval
    var id: String { aid }
    var comic: WnacgComic {
        WnacgComic(aid: aid, title: title, cover: cover, pages: pages, date: "")
    }
}

struct WnacgCategory: Identifiable, Equatable {
    var cateID: Int?         // nil = latest (全部), -1 = 排行榜
    var name: String
    var id: String { cateID.map(String.init) ?? "all" }
}

struct WnacgTag: Identifiable, Equatable {
    var name: String
    var path: String         // /albums-index-tag-{encoded}.html
    var id: String { path }
}

struct WnacgReply: Identifiable, Equatable {
    var cid: String
    var name: String
    var replyTo: String
    var text: String
    var time: String
    var up: Int
    var id: String { cid }
}

struct WnacgComment: Identifiable, Equatable {
    var cid: String
    var name: String
    var avatar: String
    var text: String
    var time: String
    var up: Int
    var down: Int
    var replies: [WnacgReply] = []
    var id: String { cid }
    var avatarURL: URL? { avatar.isEmpty ? nil : URL(string: avatar) }
}

struct WnacgDetailInfo {
    var categoryID: Int?
    var categoryName: String = ""
    var uploader: String = ""
    var uploaderID: String = ""
    var pages: Int = 0
    var favourites: Int = 0
    var tags: [WnacgTag] = []
    var intro: String = ""
    var related: [WnacgComic] = []
    var similar: [WnacgComic] = []
}

// MARK: local store (favourites + history)

enum WnacgStore {
    private static let favKey = "wnacg.favourites"
    private static let histKey = "wnacg.history"

    static func favourites() -> [WnacgComic] {
        guard let data = UserDefaults.standard.data(forKey: favKey),
              let list = try? JSONDecoder().decode([WnacgComic].self, from: data)
        else { return [] }
        return list
    }

    static func isFavourite(_ aid: String) -> Bool {
        favourites().contains { $0.aid == aid }
    }

    @discardableResult
    static func toggleFavourite(_ comic: WnacgComic) -> Bool {
        var list = favourites()
        if let i = list.firstIndex(where: { $0.aid == comic.aid }) {
            list.remove(at: i)
            save(list, key: favKey)
            return false
        }
        list.insert(comic, at: 0)
        save(list, key: favKey)
        return true
    }

    static func history() -> [WnacgHistoryEntry] {
        guard let data = UserDefaults.standard.data(forKey: histKey),
              let list = try? JSONDecoder().decode([WnacgHistoryEntry].self, from: data)
        else { return [] }
        return list.sorted { $0.time > $1.time }
    }

    static func record(comic: WnacgComic, page: Int) {
        var list = history().filter { $0.aid != comic.aid }
        list.insert(WnacgHistoryEntry(aid: comic.aid, title: comic.title,
                                      cover: comic.cover, pages: comic.pages,
                                      page: max(1, page),
                                      time: Date().timeIntervalSince1970), at: 0)
        save(Array(list.prefix(100)), key: histKey)
    }

    static func lastPage(aid: String) -> Int? {
        history().first { $0.aid == aid }?.page
    }

    private static func save<T: Encodable>(_ value: T, key: String) {
        if let data = try? JSONEncoder().encode(value) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }
}

// MARK: client (HTML scraping)

enum WnacgError: Error {
    case badResponse
    case parseFailed
}

final class WnacgClient {
    static let shared = WnacgClient()
    private let base = "https://www.wnacg.com"
    private let ua = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15"
    private static let builtinKeys = ["wnacg.com", "rM9#kL2$vP7!qX4", "wN5@cG8^tB3&zH6"]
    private var cachedKeys: [String]?
    private var keysFetchedAt: Date?

    private func fetch(_ urlString: String, referer: String? = nil,
                       timeout: TimeInterval = 25) async throws -> String {
        guard let url = URL(string: urlString) else { throw WnacgError.badResponse }
        var req = URLRequest(url: url)
        req.timeoutInterval = timeout
        req.setValue(ua, forHTTPHeaderField: "User-Agent")
        if let referer { req.setValue(referer, forHTTPHeaderField: "Referer") }
        let (data, resp) = try await URLSession.shared.data(for: req)
        if let http = resp as? HTTPURLResponse, http.statusCode != 200 {
            throw WnacgError.badResponse
        }
        return String(data: data, encoding: .utf8) ?? ""
    }

    func latest(page: Int) async throws -> [WnacgComic] {
        let html = try await fetch("\(base)/albums-index-page-\(page).html")
        return Self.parseList(html)
    }

    func ranking(page: Int) async throws -> [WnacgComic] {
        let suffix = page > 1 ? "-page-\(page)" : ""
        let html = try await fetch("\(base)/albums-favorite_ranking\(suffix).html")
        return Self.parseList(html)
    }

    func category(cateID: Int, page: Int) async throws -> [WnacgComic] {
        let suffix = page > 1 ? "-page-\(page)" : ""
        let html = try await fetch("\(base)/albums-index-cate-\(cateID)\(suffix).html")
        return Self.parseList(html)
    }

    func tag(path: String, page: Int) async throws -> [WnacgComic] {
        var p = path
        if page > 1, p.hasSuffix(".html") {
            p = String(p.dropLast(5)) + "-page-\(page).html"
        }
        let html = try await fetch(base + p)
        return Self.parseList(html)
    }

    func detail(aid: String) async throws -> WnacgDetailInfo {
        let html = try await fetch("\(base)/photos-index-aid-\(aid).html")
        return Self.parseDetail(html)
    }

    /// Read-only comments, 10 per page. sort: "hot" or "new".
    func comments(aid: String, sort: String, page: Int) async throws -> [WnacgComment] {
        let html = try await fetch(
            "\(base)/?ctl=comment&act=frag&aid=\(aid)&sort=\(sort)&page=\(page)",
            referer: "\(base)/photos-index-aid-\(aid).html", timeout: 15)
        return Self.parseComments(html)
    }

    /// Uploader works list; pagination is cursor-based on the site
    /// (/albums-user-uid-{uid}-cursor-{lastAid}.html), markup differs
    /// from the main list (gallary_item blocks).
    func uploaderWorks(uid: String, cursor: String? = nil) async throws -> [WnacgComic] {
        let suffix = cursor.map { "-cursor-\($0)" } ?? ""
        let html = try await fetch("\(base)/albums-user-uid-\(uid)\(suffix).html")
        return Self.parseUserList(html)
    }

    func search(keyword: String, page: Int) async throws -> [WnacgComic] {
        // ID search: detail pages show/copy "wnacg{aid}", but the site
        // search matches titles only, so resolve an ID straight to its
        // album instead of sending it to /search/.
        if let aid = Self.idSearchAid(keyword) {
            if page > 1 { return [] }
            let html = try await fetch("\(base)/photos-index-aid-\(aid).html", timeout: 15)
            return Self.parseDetailComic(html, aid: aid).map { [$0] } ?? []
        }
        let q = keyword.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? keyword
        var url = "\(base)/search/?q=\(q)"
        if page > 1 { url += "&p=\(page)" }
        let html = try await fetch(url, timeout: 15)
        return Self.parseList(html)
    }

    func pageURLs(aid: String) async throws -> [URL] {
        let html = try await fetch("\(base)/photos-item-aid-\(aid).html",
                                   referer: "\(base)/photos-slide-aid-\(aid).html")
        // Try generations newest-first: fresh candidate, stored,
        // built-in. Only a set that decodes this payload is persisted,
        // so a shape-valid but wrong remote value cannot overwrite the
        // last verified generation.
        var generations: [[String]] = []
        func addGeneration(_ keys: [String]?) {
            if let keys, !generations.contains(keys) { generations.append(keys) }
        }
        addGeneration(await currentKeys())
        addGeneration(storedKeys())
        addGeneration(Self.builtinKeys)
        var lastError: Error?
        for keys in generations {
            do {
                let urls = try Self.parsePageURLs(html, keys: keys)
                promoteKeys(keys)
                return urls
            } catch { lastError = error }
        }
        if let fresh = await fetchKeys(), !generations.contains(fresh) {
            let urls = try Self.parsePageURLs(html, keys: fresh)
            promoteKeys(fresh)
            return urls
        }
        throw lastError ?? WnacgError.parseFailed
    }

    /// Plausible shape for a remote key value: bounded length, no
    /// whitespace or control characters. The character set is
    /// deliberately permissive so a future rotation is not rejected
    /// for using new symbols; correctness is proven by actually
    /// decoding a payload, not by shape alone.
    private static func validKeys(_ value: Any?) -> [String]? {
        guard let arr = value as? [String], arr.count == 3,
              arr.allSatisfy({ key in
                  (1...128).contains(key.count) && !key.unicodeScalars.contains(where: {
                      CharacterSet.whitespacesAndNewlines.contains($0) ||
                      CharacterSet.controlCharacters.contains($0)
                  })
              })
        else { return nil }
        return arr
    }

    private func promoteKeys(_ keys: [String]) {
        cachedKeys = keys
        UserDefaults.standard.set(keys, forKey: "wn.pageKeys")
    }

    private func storedKeys() -> [String] {
        if let cachedKeys { return cachedKeys }
        if let stored = Self.validKeys(UserDefaults.standard.array(forKey: "wn.pageKeys")) {
            cachedKeys = stored
            return stored
        }
        return Self.builtinKeys
    }

    private func currentKeys() async -> [String] {
        if let keysFetchedAt, Date().timeIntervalSince(keysFetchedAt) < 300 {
            return storedKeys()
        }
        return await fetchKeys() ?? storedKeys()
    }

    /// Fetch a candidate key set. Candidates are not persisted here;
    /// promotion happens in promoteKeys after a payload decodes.
    private func fetchKeys() async -> [String]? {
        keysFetchedAt = Date()
        let stamp = Int(Date().timeIntervalSince1970 / 60)
        guard let url = URL(string:
            "https://my-modules.peimingliang8.workers.dev/jm/domains.json?t=\(stamp)")
        else { return nil }
        var req = URLRequest(url: url)
        req.timeoutInterval = 4
        req.cachePolicy = .reloadIgnoringLocalCacheData
        guard let (data, resp) = try? await URLSession.shared.data(for: req),
              (resp as? HTTPURLResponse)?.statusCode == 200,
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let keys = Self.validKeys(obj["w"])
        else { return nil }
        return keys
    }

    /// mReader.initData({...}): page_url holds only the first pages in
    /// plain text; the rest arrive as p_enc [hostIndex, base64] entries
    /// keyed to the site host (domain-bound anti-mirror scheme).
    static func parsePageURLs(_ html: String, keys: [String] = builtinKeys) throws -> [URL] {
        guard let obj = extractInitData(html) else { throw WnacgError.parseFailed }
        let plain = (obj["page_url"] as? [String]) ?? []
        var urls: [URL] = plain.compactMap { URL(string: httpsify($0)) }
        guard urls.count == plain.count else { throw WnacgError.parseFailed }
        let enc = (obj["p_enc"] as? [[Any]]) ?? []
        if !enc.isEmpty {
            let hosts = (obj["h_map"] as? [String]) ?? []
            let sig = obj["h_sig"] as? String ?? ""
            guard keys.count == 3,
                  String(format: "%08x", fnv32("\(keys[0])|\(keys[2])")) == sig.lowercased() else {
                throw WnacgError.parseFailed
            }
            let k1 = fnv32("\(keys[0])|\(keys[1])")
            for (j, pair) in enc.enumerated() {
                guard pair.count >= 2,
                      let hIdx = (pair[0] as? NSNumber)?.intValue,
                      hosts.indices.contains(hIdx),
                      let b64 = pair[1] as? String,
                      let path = decodePath(b64, k1: k1, idx: plain.count + j),
                      let u = URL(string: httpsify(hosts[hIdx] + path)) else {
                    throw WnacgError.parseFailed
                }
                urls.append(u)
            }
        }
        if let sizes = obj["page_size"] as? [Any], !sizes.isEmpty, sizes.count != urls.count {
            throw WnacgError.parseFailed
        }
        if urls.isEmpty { throw WnacgError.parseFailed }
        return urls
    }

    private static func httpsify(_ s: String) -> String {
        let t = s.replacingOccurrences(of: "\\/", with: "/")
        return t.hasPrefix("http://") ? "https://" + t.dropFirst(7) : t
    }

    private static func fnv32(_ s: String) -> UInt32 {
        var h: UInt32 = 2166136261
        for c in s.unicodeScalars { h = (h ^ c.value) &* 16777619 }
        return h
    }

    private static func decodePath(_ b64: String, k1: UInt32, idx: Int) -> String? {
        var t = b64
        while t.count % 4 != 0 { t += "=" }
        guard let data = Data(base64Encoded: t) else { return nil }
        var x = k1 ^ (UInt32(truncatingIfNeeded: idx) &* 2654435761)
        if x == 0 { x = 0x9E3779B9 }
        var out = [UInt8]()
        out.reserveCapacity(data.count)
        for byte in data {
            x ^= x << 13
            x ^= x >> 17
            x ^= x << 5
            out.append(byte ^ UInt8(truncatingIfNeeded: x))
        }
        return String(bytes: out, encoding: .utf8)
    }

    /// Balanced-brace extraction of the mReader.initData({...}) object.
    private static func extractInitData(_ html: String) -> [String: Any]? {
        guard let marker = html.range(of: "mReader.initData(") else { return nil }
        let rest = html[marker.upperBound...]
        guard let open = rest.firstIndex(of: "{") else { return nil }
        var depth = 0
        var inString = false
        var escaped = false
        var idx = open
        while idx < rest.endIndex {
            let ch = rest[idx]
            if inString {
                if escaped { escaped = false }
                else if ch == "\\" { escaped = true }
                else if ch == "\"" { inString = false }
            } else if ch == "\"" {
                inString = true
            } else if ch == "{" {
                depth += 1
            } else if ch == "}" {
                depth -= 1
                if depth == 0 {
                    let json = String(rest[open...idx])
                    guard let data = json.data(using: .utf8),
                          let obj = try? JSONSerialization.jsonObject(with: data),
                          let dict = obj as? [String: Any] else { return nil }
                    return dict
                }
            }
            idx = rest.index(after: idx)
        }
        return nil
    }

    /// "wnacg123456" (the ID shown/copied on detail pages) -> "123456".
    static func idSearchAid(_ keyword: String) -> String? {
        let kw = keyword.trimmingCharacters(in: .whitespaces).lowercased()
        guard kw.hasPrefix("wnacg") else { return nil }
        let digits = kw.dropFirst(5)
            .trimmingCharacters(in: CharacterSet(charactersIn: "-_ "))
        guard !digits.isEmpty, digits.allSatisfy({ $0.isNumber }) else { return nil }
        return String(digits)
    }

    /// Build a comic from a detail page (for ID search). Returns nil when
    /// the page is not that album (missing ID lands on a generic page).
    static func parseDetailComic(_ html: String, aid: String) -> WnacgComic? {
        var title = decodeEntities(
            firstMatch(#"<meta property="og:title" content="([^"]+)""#, in: html)
            ?? firstMatch(#"<title>([^<]+)</title>"#, in: html) ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        title = title.replacingOccurrences(
            of: #"\s*[-|]\s*紳士漫畫.*$"#, with: "",
            options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        // Mobile template has no "wnacg{aid}" text, self link or og:
        // tags; a missing ID lands on the site-title page with no
        // cover, so validate on title + cover instead.
        if title.isEmpty || title.hasPrefix("紳士漫畫") { return nil }
        var cover = firstMatch(#"<meta property="og:image" content="([^"]+)""#, in: html)
            ?? firstMatch(#"<img[^>]+src="([^"]*/data/t/[^"]+)""#, in: html) ?? ""
        while cover.hasPrefix("/") { cover = String(cover.dropFirst()) }
        if !cover.isEmpty && !cover.hasPrefix("http") { cover = "https://" + cover }
        if cover.isEmpty { return nil }
        let date = firstMatch(#"上傳於\s*(\d{4}-\d{2}-\d{2})"#, in: html) ?? ""
        return WnacgComic(aid: aid, title: title, cover: cover,
                          pages: parseDetail(html).pages, date: date)
    }

    static func parseList(_ html: String) -> [WnacgComic] {
        // One <li> per album; split first so fields stay paired.
        var out: [WnacgComic] = []
        var seen = Set<String>()
        for chunk in html.components(separatedBy: "<li class=\"cate-") {
            guard let aid = firstMatch(#"photos-index-aid-(\d+)\.html"#, in: chunk),
                  !seen.contains(aid) else { continue }
            let coverRaw = firstMatch(#"<img[^>]+src="([^"]+)""#, in: chunk) ?? ""
            var cover = coverRaw
            if cover.hasPrefix("//") { cover = "https:" + cover }
            // Search results have no txtA: title is the overlay span
            // inside the ImgA cover link.
            let title = decodeEntities(
                firstMatch(#"class="txtA"[^>]*>([^<]+)</a>"#, in: chunk)
                ?? firstMatch(#"class="ImgA[^>]*>[\s\S]*?<span[^>]*>([^<]+)</span>"#, in: chunk)
                ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let info = firstMatch(#"class="info">([^<]+)"#, in: chunk) ?? ""
            let pages = Int(firstMatch(#"(\d+)\s*[張张][圖图]片"#, in: info) ?? "") ?? 0
            let date = firstMatch(#"(\d{4}-\d{2}-\d{2})"#, in: info) ?? ""
            if title.isEmpty { continue }
            seen.insert(aid)
            out.append(WnacgComic(aid: aid, title: title, cover: cover,
                                  pages: pages, date: date))
        }
        if !out.isEmpty { return out }
        // Ranking page uses a different mobile template: itemBox blocks
        // with a.title, itemImg cover, 共N張 and a date.
        for chunk in html.components(separatedBy: "class=\"itemBox\"").dropFirst() {
            guard let aid = firstMatch(#"photos-index-aid-(\d+)\.html"#, in: chunk),
                  !seen.contains(aid) else { continue }
            let title = decodeEntities(
                firstMatch(#"class="title"[^>]*>([^<]+)</a>"#, in: chunk) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if title.isEmpty { continue }
            var cover = firstMatch(#"<img[^>]+src="([^"]+)""#, in: chunk) ?? ""
            if cover.hasPrefix("//") { cover = "https:" + cover }
            let pages = Int(firstMatch(#"共(\d+)\s*[張张]"#, in: chunk) ?? "") ?? 0
            let date = firstMatch(#"(\d{4}-\d{2}-\d{2})"#, in: chunk) ?? ""
            seen.insert(aid)
            out.append(WnacgComic(aid: aid, title: title, cover: cover,
                                  pages: pages, date: date))
        }
        return out
    }

    static func parseDetail(_ html: String) -> WnacgDetailInfo {
        var info = WnacgDetailInfo()
        // Category: <a class="pd" href="/albums-index-cate-1.html">同人誌／漢化</a>
        // (the iconRet back link to the same URL has no text, so require text)
        if let m = firstGroups(#"href="/albums-index-cate-(\d+)\.html">([^<]+)</a>"#, in: html) {
            info.categoryID = Int(m[0])
            info.categoryName = decodeEntities(m[1])
                .trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if let m = firstGroups(#"href="/albums-user-uid-(\d+)\.html">([^<]+)</a>"#, in: html) {
            info.uploaderID = m[0]
            info.uploader = decodeEntities(m[1])
                .trimmingCharacters(in: .whitespacesAndNewlines)
        }
        // Pages + favourite count: <span class="date">201P · 收藏 281</span>
        if let meta = firstMatch(#"class="date">([^<]+)</span>"#, in: html) {
            info.pages = Int(firstMatch(#"(\d+)\s*P"#, in: meta) ?? "") ?? 0
            info.favourites = Int(firstMatch(#"收藏\s*(\d+)"#, in: meta) ?? "") ?? 0
        }
        // Tags: <a class="dv-tag" href="/albums-index-tag-{encoded}.html">name</a>
        info.tags = allGroups(#"class="dv-tag"[^>]*href="(/albums-index-tag-[^"]+\.html)">([^<]+)</a>"#,
                              in: html).map {
            WnacgTag(name: decodeEntities($0[1])
                        .trimmingCharacters(in: .whitespacesAndNewlines),
                     path: $0[0])
        }.filter { !$0.name.isEmpty }
        // Intro: <div class="dv-desc-text" ...> ... </div> ("暫無簡介" = empty)
        if let raw = firstMatch(#"class="dv-desc-text"[^>]*>([\s\S]*?)</div>"#, in: html) {
            let text = stripTags(raw)
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if !text.contains("暫無簡介") { info.intro = text }
        }
        // Related blocks: dv-rec-item anchors under two section headings.
        let sections = html.components(separatedBy: "dv-section-hd")
        for section in sections.dropFirst() {
            let items = parseRelated(section)
            if items.isEmpty { continue }
            if section.contains("看過這本的人也看了") { info.related = items }
            else if section.contains("相似標籤推薦") { info.similar = items }
        }
        return info
    }

    private static func parseRelated(_ html: String) -> [WnacgComic] {
        allGroups(#"class="dv-rec-item" href="/photos-index-aid-(\d+)\.html">[\s\S]*?<img src="([^"]+)"[^>]*>[\s\S]*?class="dv-rec-title">([^<]+)</p>"#,
                  in: html).map { g in
            var cover = g[1]
            if cover.hasPrefix("//") { cover = "https:" + cover }
            return WnacgComic(aid: g[0],
                              title: decodeEntities(g[2])
                                  .trimmingCharacters(in: .whitespacesAndNewlines),
                              cover: cover, pages: 0, date: "")
        }.filter { !$0.title.isEmpty }
    }


    static func parseComments(_ html: String) -> [WnacgComment] {
        if html.contains("plEmpty") { return [] }
        var out: [WnacgComment] = []
        for chunk in html.components(separatedBy: "class=\"plItem\"").dropFirst() {
            guard let cid = firstMatch(#"data-id="(\d+)""#, in: chunk) else { continue }
            var avatar = firstMatch(#"class="plAv" src="([^"]+)""#, in: chunk) ?? ""
            if avatar.hasPrefix("//") { avatar = "https:" + avatar }
            else if !avatar.isEmpty && !avatar.hasPrefix("http") {
                avatar = "https://www.wnacg.com/"
                    + avatar.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            }
            let name = stripTags(firstMatch(#"class="plName">([\s\S]*?)</div>"#, in: chunk) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let text = stripTags(firstMatch(#"class="plText">([\s\S]*?)</div>"#, in: chunk) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if name.isEmpty && text.isEmpty { continue }
            let time = stripTags(firstMatch(#"class="plTime">([^<]+)</span>"#, in: chunk) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let up = Int(firstMatch(#"class="plUp"[\s\S]*?<i>(\d+)</i>"#, in: chunk) ?? "") ?? 0
            let down = Int(firstMatch(#"class="plDown"[\s\S]*?<i>(\d+)</i>"#, in: chunk) ?? "") ?? 0
            // Hot replies only; plReFull repeats them, so stop before it.
            var replies: [WnacgReply] = []
            if let hot = chunk.components(separatedBy: "plReHot").dropFirst().first {
                let scope = hot.components(separatedBy: "plReFull").first ?? hot
                for r in scope.components(separatedBy: "class=\"plRe\"").dropFirst() {
                    guard let rid = firstMatch(#"data-id="(\d+)""#, in: r) else { continue }
                    let rName = stripTags(firstMatch(#"class="plName">([\s\S]*?)</span>"#, in: r) ?? "")
                        .trimmingCharacters(in: .whitespacesAndNewlines)
                    let replyTo = stripTags(firstMatch(#"@([^<]+)</em>"#, in: r) ?? "")
                        .trimmingCharacters(in: .whitespacesAndNewlines)
                    var rText = r
                    if let meta = rText.range(of: "class=\"plMeta\"") {
                        rText = String(rText[..<meta.lowerBound])
                    }
                    rText = stripTags(rText)
                        .trimmingCharacters(in: .whitespacesAndNewlines)
                    // Strip leading "name 回覆 @x：" prefix.
                    if let colon = rText.range(of: "：") {
                        rText = String(rText[colon.upperBound...])
                            .trimmingCharacters(in: .whitespacesAndNewlines)
                    }
                    if rName.isEmpty && rText.isEmpty { continue }
                    let rTime = stripTags(firstMatch(#"class="plTime">([^<]+)</span>"#, in: r) ?? "")
                        .trimmingCharacters(in: .whitespacesAndNewlines)
                    let rUp = Int(firstMatch(#"class="plUp"[\s\S]*?<i>(\d+)</i>"#, in: r) ?? "") ?? 0
                    replies.append(WnacgReply(cid: rid, name: rName, replyTo: replyTo,
                                              text: rText, time: rTime, up: rUp))
                }
            }
            out.append(WnacgComment(cid: cid, name: name, avatar: avatar, text: text,
                                    time: time, up: up, down: down, replies: replies))
        }
        return out
    }

    static func parseUserList(_ html: String) -> [WnacgComic] {
        // The app's iPhone UA gets the mobile template, whose user page
        // uses the same cate- list markup as the main list; gallary_item
        // blocks only appear in the desktop template.
        if !html.contains("gallary_item") { return parseList(html) }
        var out: [WnacgComic] = []
        var seen = Set<String>()
        for chunk in html.components(separatedBy: "gallary_item") {
            guard let aid = firstMatch(#"photos-index-aid-(\d+)\.html"#, in: chunk),
                  !seen.contains(aid) else { continue }
            let title = decodeEntities(
                firstMatch(#"class="title">[\s\S]*?title="([^"]+)""#, in: chunk) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            if title.isEmpty { continue }
            var cover = firstMatch(#"<img[^>]+src="([^"]+)""#, in: chunk) ?? ""
            if cover.hasPrefix("//") { cover = "https:" + cover }
            let pages = Int(firstMatch(#"(\d+)\s*[張张][圖图]片"#, in: chunk) ?? "") ?? 0
            let date = firstMatch(#"(\d{4}-\d{2}-\d{2})"#, in: chunk) ?? ""
            seen.insert(aid)
            out.append(WnacgComic(aid: aid, title: title, cover: cover,
                                  pages: pages, date: date))
        }
        return out
    }

    private static func firstGroups(_ pattern: String, in text: String) -> [String]? {
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return nil }
        let ns = text as NSString
        guard let m = regex.firstMatch(in: text, range: NSRange(location: 0, length: ns.length)),
              m.numberOfRanges > 2 else { return nil }
        return (1..<m.numberOfRanges).map { ns.substring(with: m.range(at: $0)) }
    }

    private static func allGroups(_ pattern: String, in text: String) -> [[String]] {
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return [] }
        let ns = text as NSString
        return regex.matches(in: text, range: NSRange(location: 0, length: ns.length))
            .filter { $0.numberOfRanges > 2 }
            .map { m in (1..<m.numberOfRanges).map { ns.substring(with: m.range(at: $0)) } }
    }

    private static func stripTags(_ html: String) -> String {
        var s = html.replacingOccurrences(of: "<br />", with: "\n")
            .replacingOccurrences(of: "<br/>", with: "\n")
            .replacingOccurrences(of: "<br>", with: "\n")
        if let regex = try? NSRegularExpression(pattern: "<[^>]+>") {
            s = regex.stringByReplacingMatches(
                in: s, range: NSRange(location: 0, length: (s as NSString).length),
                withTemplate: "")
        }
        return decodeEntities(s)
    }

    private static func firstMatch(_ pattern: String, in text: String) -> String? {
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return nil }
        let ns = text as NSString
        guard let m = regex.firstMatch(in: text, range: NSRange(location: 0, length: ns.length)),
              m.numberOfRanges > 1 else { return nil }
        return ns.substring(with: m.range(at: 1))
    }

    private static func decodeEntities(_ s: String) -> String {
        s.replacingOccurrences(of: "&amp;", with: "&")
            .replacingOccurrences(of: "&quot;", with: "\"")
            .replacingOccurrences(of: "&#39;", with: "'")
            .replacingOccurrences(of: "&lt;", with: "<")
            .replacingOccurrences(of: "&gt;", with: ">")
            .replacingOccurrences(of: "&nbsp;", with: " ")
    }
}

// MARK: image loading (Referer + memory cache)

final class WnacgImageLoader {
    static let shared = WnacgImageLoader()
    private let cache = NSCache<NSURL, UIImage>()

    func load(_ url: URL) async -> UIImage? {
        if let hit = cache.object(forKey: url as NSURL) { return hit }
        var req = URLRequest(url: url)
        req.timeoutInterval = 30
        req.setValue("https://www.wnacg.com/", forHTTPHeaderField: "Referer")
        req.setValue("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15",
                     forHTTPHeaderField: "User-Agent")
        guard let (data, _) = try? await URLSession.shared.data(for: req),
              let image = UIImage(data: data) else { return nil }
        cache.setObject(image, forKey: url as NSURL)
        return image
    }

    /// Page image as JPEG data for the download pipeline (source pages
    /// are webp; the PDF writer wants a decodable still per page).
    func loadJPEGData(_ url: URL) async -> Data? {
        guard let image = await load(url) else { return nil }
        return image.jpegData(compressionQuality: 0.97)
    }
}

struct WnacgImage: View {
    let url: URL?
    @State private var image: UIImage?

    var body: some View {
        ZStack {
            if let image {
                Image(uiImage: image).resizable().aspectRatio(contentMode: .fill)
            } else {
                Rectangle().fill(Color.white.opacity(0.07))
                    .overlay(ProgressView().tint(.gray))
            }
        }
        .task(id: url) {
            guard let url else { return }
            image = await WnacgImageLoader.shared.load(url)
        }
    }
}

/// Fixed 3:4 cover slot: Color.clear pins the frame so the loaded image's
/// intrinsic size can't stretch the grid cell past the screen (build 97).
struct WnacgCover: View {
    let url: URL?
    var cornerRadius: CGFloat = 10
    var body: some View {
        Color.clear
            .aspectRatio(3 / 4, contentMode: .fit)
            .overlay(WnacgImage(url: url))
            .clipped()
            .cornerRadius(cornerRadius)
    }
}

// MARK: home (search + favourites/history + latest)

struct WnacgHomeView: View {
    @State private var searchText = ""
    @State private var searchRoute: String?
    @State private var showFavourites = false
    @State private var showHistory = false
    @State private var selectedCategory = WnacgHomeView.categories[0]
    @State private var startPage = 1
    @State private var shuffleSeed = 0

    // Verified cate ids (2026-12-13). The 6/9/13/17 and 7/10/14/18 groups
    // repeat these names under other sections; left out to avoid confusion.
    static let categories: [WnacgCategory] = [
        WnacgCategory(cateID: nil, name: "全部"),
        WnacgCategory(cateID: -1, name: "排行榜"),
        WnacgCategory(cateID: 1, name: "漢化"),
        WnacgCategory(cateID: 12, name: "日語"),
        WnacgCategory(cateID: 16, name: "English"),
        WnacgCategory(cateID: 2, name: "CG畫集"),
        WnacgCategory(cateID: 3, name: "Cosplay"),
        WnacgCategory(cateID: 22, name: "3D漫畫"),
        WnacgCategory(cateID: 37, name: "AI圖集"),
    ]

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                searchBar
                entryRow
                categoryChips
                WnacgPagedGrid(fetchPage: { page in
                    if selectedCategory.cateID == -1 {
                        return try await WnacgClient.shared.ranking(page: page)
                    }
                    if let cateID = selectedCategory.cateID {
                        return try await WnacgClient.shared.category(cateID: cateID, page: page)
                    }
                    return try await WnacgClient.shared.latest(page: page)
                }, startPage: startPage)
                .id("\(selectedCategory.id)-\(startPage)-\(shuffleSeed)")
            }
        }
        .navigationDestination(isPresented: Binding(
            get: { searchRoute != nil },
            set: { if !$0 { searchRoute = nil } })) {
            if let kw = searchRoute { WnacgSearchView(keyword: kw) }
        }
        .navigationDestination(isPresented: $showFavourites) {
            WnacgFavouritesView()
        }
        .navigationDestination(isPresented: $showHistory) {
            WnacgHistoryView()
        }
    }

    private var categoryChips: some View {
        HStack(spacing: 8) {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(Self.categories) { cate in
                    let selected = cate == selectedCategory
                    Button { selectedCategory = cate; startPage = 1 } label: {
                        Text(cate.name)
                            .font(.subheadline.weight(selected ? .semibold : .regular))
                            .foregroundColor(selected ? .white : .primary)
                            .padding(.horizontal, 14).padding(.vertical, 7)
                            .background(selected ? accentPink
                                                 : Color(.secondarySystemBackground))
                            .cornerRadius(999)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.leading, 14)
        }
        Button {
            startPage = Int.random(in: 2...200)
            shuffleSeed += 1
        } label: {
            Label("换一批", systemImage: "arrow.triangle.2.circlepath")
                .font(.subheadline.weight(.medium))
                .foregroundColor(accentPink)
                .padding(.horizontal, 12).padding(.vertical, 7)
                .background(accentPink.opacity(0.12))
                .cornerRadius(999)
        }
        .buttonStyle(.plain)
        .padding(.trailing, 14)
        }
        .padding(.bottom, 6)
    }

    private var searchBar: some View {
        HStack(spacing: 8) {
            Image(systemName: "magnifyingglass").foregroundColor(.secondary)
            TextField("搜索紳士漫畫", text: $searchText)
                .submitLabel(.search)
                .onSubmit {
                    let kw = searchText.trimmingCharacters(in: .whitespaces)
                    if !kw.isEmpty { searchRoute = kw }
                }
        }
        .padding(.horizontal, 12).padding(.vertical, 9)
        .background(Color(.secondarySystemBackground))
        .cornerRadius(10)
        .padding(.horizontal, 14).padding(.top, 4).padding(.bottom, 10)
    }

    private var entryRow: some View {
        HStack(spacing: 12) {
            Button { showFavourites = true } label: {
                Label("我的收藏", systemImage: "heart.fill")
                    .font(.subheadline.weight(.medium))
                    .frame(maxWidth: .infinity).padding(.vertical, 10)
                    .background(Color(.secondarySystemBackground))
                    .cornerRadius(10)
            }
            Button { showHistory = true } label: {
                Label("观看历史", systemImage: "clock.fill")
                    .font(.subheadline.weight(.medium))
                    .frame(maxWidth: .infinity).padding(.vertical, 10)
                    .background(Color(.secondarySystemBackground))
                    .cornerRadius(10)
            }
        }
        .foregroundColor(accentPink)
        .padding(.horizontal, 14).padding(.bottom, 12)
    }
}

struct WnacgSearchView: View {
    let keyword: String
    var body: some View {
        ScrollView {
            WnacgPagedGrid(fetchPage: { page in
                try await WnacgClient.shared.search(keyword: keyword, page: page)
            }, loadingText: "搜索中…", emptyText: "没有找到相关漫画",
               failText: "搜索失败，点击重试")
        }
        .navigationTitle(keyword)
        .navigationBarTitleDisplayMode(.inline)
    }
}

struct WnacgCategoryListView: View {
    let cateID: Int
    let title: String
    var body: some View {
        ScrollView {
            WnacgPagedGrid(fetchPage: { page in
                try await WnacgClient.shared.category(cateID: cateID, page: page)
            })
        }
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
    }
}

struct WnacgTagListView: View {
    let tag: WnacgTag
    var body: some View {
        ScrollView {
            WnacgPagedGrid(fetchPage: { page in
                try await WnacgClient.shared.tag(path: tag.path, page: page)
            })
        }
        .navigationTitle(tag.name)
        .navigationBarTitleDisplayMode(.inline)
    }
}

struct WnacgFavouritesView: View {
    @State private var items: [WnacgComic] = []
    var body: some View {
        ScrollView {
            if items.isEmpty {
                Text("还没有收藏").foregroundColor(.secondary)
                    .frame(maxWidth: .infinity).padding(.vertical, 60)
            } else {
                WnacgGrid(items: items)
            }
        }
        .navigationTitle("我的收藏")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { items = WnacgStore.favourites() }
    }
}

struct WnacgHistoryView: View {
    @State private var entries: [WnacgHistoryEntry] = []
    var body: some View {
        ScrollView {
            if entries.isEmpty {
                Text("还没有观看记录").foregroundColor(.secondary)
                    .frame(maxWidth: .infinity).padding(.vertical, 60)
            } else {
                LazyVStack(spacing: 0) {
                    ForEach(entries) { entry in
                        NavigationLink {
                            WnacgDetailView(comic: entry.comic)
                        } label: {
                            HStack(spacing: 12) {
                                WnacgCover(url: URL(string: entry.cover), cornerRadius: 6)
                                    .frame(width: 54)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(entry.title).font(.subheadline)
                                        .foregroundColor(.primary)
                                        .lineLimit(2)
                                    Text("读到第 \(entry.page) 页")
                                        .font(.caption).foregroundColor(.secondary)
                                }
                                Spacer()
                                Image(systemName: "chevron.right")
                                    .font(.caption).foregroundColor(.secondary)
                            }
                            .padding(.horizontal, 14).padding(.vertical, 8)
                        }
                        Divider().padding(.leading, 80)
                    }
                }
            }
        }
        .navigationTitle("观看历史")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { entries = WnacgStore.history() }
    }
}

// MARK: grid

struct WnacgPagedGrid: View {
    let fetchPage: (Int) async throws -> [WnacgComic]
    var startPage: Int = 1
    var loadingText: String = "加载中…"
    var emptyText: String = "没有找到相关漫画"
    var failText: String = "加载失败，点击重试"
    @State private var items: [WnacgComic] = []
    @State private var page: Int? = nil
    @State private var loading = false
    @State private var ended = false
    @State private var loadFailed = false

    var body: some View {
        Group {
            if loadFailed && items.isEmpty {
                Button { Task { await loadNext() } } label: {
                    Text(failText).font(.headline).foregroundColor(accentPink)
                }
                .frame(maxWidth: .infinity).padding(.vertical, 60)
            } else if items.isEmpty && ended {
                Text(emptyText).foregroundColor(.secondary)
                    .frame(maxWidth: .infinity).padding(.vertical, 60)
            } else if items.isEmpty {
                ProgressView(loadingText)
                    .frame(maxWidth: .infinity).padding(.vertical, 60)
            } else {
                WnacgGrid(items: items, onLastAppear: {
                    Task { await loadNext() }
                })
            }
        }
        .task { if items.isEmpty { await loadNext() } }
    }

    private func loadNext() async {
        if loading || ended { return }
        loading = true
        loadFailed = false
        let target = page.map { $0 + 1 } ?? startPage
        do {
            let next = try await fetchPage(target)
            let known = Set(items.map(\.aid))
            let fresh = next.filter { !known.contains($0.aid) }
            if fresh.isEmpty {
                // 换一批跳到不存在的页码：退到更小页码重试。
                if items.isEmpty && target > 1 {
                    page = max(1, target / 2) - 1
                    loading = false
                    await loadNext()
                    return
                }
                ended = true
            }
            items += fresh
            page = target
        } catch {
            if items.isEmpty && target > 1 {
                page = max(1, target / 2) - 1
                loading = false
                await loadNext()
                return
            }
            loadFailed = true
        }
        loading = false
    }
}

struct WnacgGrid: View {
    let items: [WnacgComic]
    var onLastAppear: (() -> Void)? = nil
    @EnvironmentObject var appState: AppState

    var body: some View {
        let cols = appState.gridColumns
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: cols >= 4 ? 8 : 13),
                                 count: cols),
                  spacing: cols >= 4 ? 12 : 18) {
            ForEach(items) { comic in
                NavigationLink {
                    WnacgDetailView(comic: comic)
                } label: {
                    WnacgCell(comic: comic)
                }
                .onAppear {
                    if comic.aid == items.last?.aid { onLastAppear?() }
                }
            }
        }
        .padding(.horizontal, 14).padding(.top, 6).padding(.bottom, 20)
    }
}

struct WnacgCell: View {
    let comic: WnacgComic

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            WnacgCover(url: comic.coverURL)
            Text(comic.title)
                .font(.subheadline.weight(.medium))
                .foregroundColor(.primary)
                .lineLimit(2, reservesSpace: true)
                .multilineTextAlignment(.leading)
            Text(comic.pages > 0 ? "\(comic.pages) 页" : " ")
                .font(.caption)
                .foregroundColor(.secondary)
                .lineLimit(1, reservesSpace: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

// MARK: detail

struct WnacgDetailView: View {
    let comic: WnacgComic
    @Environment(\.dismiss) private var dismiss
    @EnvironmentObject var downloads: DownloadManager
    @State private var favourited = false
    @State private var lastPage: Int?
    @State private var showReader = false
    @State private var showDownloaded = false
    @State private var info: WnacgDetailInfo?
    @State private var categoryRoute: WnacgCategory?
    @State private var tagRoute: WnacgTag?
    @State private var uploaderRoute: String?
    @State private var idCopied = false
    @State private var comments: [WnacgComment] = []
    @State private var commentSort = "hot"
    @State private var commentPage = 0
    @State private var commentsLoading = false
    @State private var commentsEnded = false
    @State private var commentsFailed = false
    @State private var commentGeneration = 0

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                header
                VStack(alignment: .leading, spacing: 12) {
                    Text(comic.title)
                        .font(.title3.weight(.bold))
                    metaRow
                    HStack(spacing: 12) {
                        Button { showReader = true } label: {
                            Text(lastPage.map { "继续阅读 第\($0)页" } ?? "开始阅读")
                                .font(.headline)
                                .foregroundColor(.white)
                                .frame(maxWidth: .infinity).padding(.vertical, 13)
                                .background(accentPink)
                                .cornerRadius(12)
                        }
                        Button {
                            favourited = WnacgStore.toggleFavourite(comic)
                        } label: {
                            Image(systemName: favourited ? "heart.fill" : "heart")
                                .font(.title3)
                                .foregroundColor(accentPink)
                                .frame(width: 50, height: 50)
                                .background(Color(.secondarySystemBackground))
                                .cornerRadius(12)
                        }
                    }
                    downloadButton
                    if let info { detailMeta(info) }
                    commentsSection
                }
                .padding(.horizontal, 16).padding(.vertical, 14)
            }
        }
        .navigationTitle("详情")
        .navigationBarTitleDisplayMode(.inline)
        .navigationDestination(isPresented: Binding(
            get: { uploaderRoute != nil },
            set: { if !$0 { uploaderRoute = nil } })) {
            if let uid = uploaderRoute {
                WnacgUploaderView(uid: uid, name: info?.uploader ?? "")
            }
        }
        .navigationDestination(isPresented: Binding(
            get: { categoryRoute != nil },
            set: { if !$0 { categoryRoute = nil } })) {
            if let cate = categoryRoute, let cateID = cate.cateID {
                WnacgCategoryListView(cateID: cateID, title: cate.name)
            }
        }
        .navigationDestination(isPresented: Binding(
            get: { tagRoute != nil },
            set: { if !$0 { tagRoute = nil } })) {
            if let tag = tagRoute { WnacgTagListView(tag: tag) }
        }
        .swipeAnywhereBack { dismiss() }
        .fullScreenCover(isPresented: $showReader) {
            WnacgReaderView(comic: comic, startPage: lastPage ?? 1)
        }
        .fullScreenCover(isPresented: $showDownloaded) {
            if let rec = downloads.store.record(
                for: DownloadManager.wnacgKey(aid: comic.aid)) {
                LocalPdfView(url: rec.fileURL, title: rec.title,
                             chapters: rec.chapterMarks ?? [], record: rec)
            }
        }
        .onAppear {
            favourited = WnacgStore.isFavourite(comic.aid)
            lastPage = WnacgStore.lastPage(aid: comic.aid)
        }
        .task {
            // Best effort: category/uploader/tags/intro fill in when the
            // detail HTML arrives; failure never blocks reading.
            if info == nil {
                info = try? await WnacgClient.shared.detail(aid: comic.aid)
            }
            if commentPage == 0 { await loadComments(reset: true) }
        }
    }


    @ViewBuilder
    private var commentsSection: some View {
        HStack {
            sectionHeader("评论")
            Spacer()
            Picker("", selection: $commentSort) {
                Text("热门").tag("hot")
                Text("最新").tag("new")
            }
            .pickerStyle(.segmented)
            .frame(width: 132)
            .onChange(of: commentSort) { _ in
                Task { await loadComments(reset: true) }
            }
        }
        if commentsLoading && comments.isEmpty {
            HStack(spacing: 8) {
                ProgressView()
                Text("加载评论中…").font(.subheadline).foregroundColor(.secondary)
            }
        } else if commentsFailed && comments.isEmpty {
            Button { Task { await loadComments(reset: true) } } label: {
                Text("评论加载失败，点此重试")
                    .font(.subheadline).foregroundColor(accentPink)
            }
            .buttonStyle(.plain)
        } else if comments.isEmpty {
            Text("还没有评论").font(.subheadline).foregroundColor(.secondary)
        } else {
            ForEach(comments) { c in commentRow(c) }
            if !commentsEnded {
                Button { Task { await loadComments(reset: false) } } label: {
                    if commentsLoading {
                        ProgressView()
                    } else {
                        Text("加载更多评论").font(.subheadline.weight(.medium))
                    }
                }
                .foregroundColor(accentPink)
                .frame(maxWidth: .infinity).padding(.vertical, 10)
                .background(Color(.secondarySystemBackground)).cornerRadius(12)
                .buttonStyle(.plain)
                .disabled(commentsLoading)
            }
        }
    }

    private func commentRow(_ c: WnacgComment) -> some View {
        HStack(alignment: .top, spacing: 10) {
            WnacgImage(url: c.avatarURL)
                .frame(width: 36, height: 36)
                .clipShape(Circle())
            VStack(alignment: .leading, spacing: 4) {
                HStack(spacing: 6) {
                    Text(c.name).font(.subheadline.weight(.semibold))
                    if !c.time.isEmpty {
                        Text(c.time).font(.caption).foregroundColor(.secondary)
                    }
                }
                if !c.text.isEmpty {
                    Text(c.text).font(.subheadline)
                        .fixedSize(horizontal: false, vertical: true)
                }
                HStack(spacing: 14) {
                    Label("\(c.up)", systemImage: "hand.thumbsup")
                    Label("\(c.down)", systemImage: "hand.thumbsdown")
                }
                .font(.caption).foregroundColor(.secondary)
                if !c.replies.isEmpty {
                    VStack(alignment: .leading, spacing: 6) {
                        ForEach(c.replies) { r in
                            VStack(alignment: .leading, spacing: 2) {
                                Text(r.replyTo.isEmpty ? r.name : "\(r.name) 回复 @\(r.replyTo)")
                                    .font(.caption.weight(.semibold))
                                if !r.text.isEmpty {
                                    Text(r.text).font(.caption)
                                        .fixedSize(horizontal: false, vertical: true)
                                }
                                HStack(spacing: 10) {
                                    if !r.time.isEmpty { Text(r.time) }
                                    Label("\(r.up)", systemImage: "hand.thumbsup")
                                }
                                .font(.caption2).foregroundColor(.secondary)
                            }
                        }
                    }
                    .padding(10)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Color(.secondarySystemBackground))
                    .cornerRadius(10)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.vertical, 4)
    }

    private func loadComments(reset: Bool) async {
        if commentsLoading && !reset { return }
        if reset { commentGeneration += 1 }
        let generation = commentGeneration
        commentsLoading = true
        commentsFailed = false
        defer { if generation == commentGeneration { commentsLoading = false } }
        let next = reset ? 1 : commentPage + 1
        do {
            let items = try await WnacgClient.shared.comments(
                aid: comic.aid, sort: commentSort, page: next)
            guard generation == commentGeneration else { return }
            if reset { comments = items } else {
                let seen = Set(comments.map(\.cid))
                comments += items.filter { !seen.contains($0.cid) }
            }
            commentPage = next
            commentsEnded = items.count < 10
        } catch {
            if generation == commentGeneration { commentsFailed = true }
        }
    }

    /// Same states and styling as the JM detail page download button.
    @ViewBuilder
    private var downloadButton: some View {
        let key = DownloadManager.wnacgKey(aid: comic.aid)
        if downloads.store.record(for: key) != nil {
            Button { showDownloaded = true } label: {
                Label("阅读已下载", systemImage: "checkmark.circle.fill")
                    .font(.headline).foregroundColor(.green)
                    .frame(maxWidth: .infinity).padding(.vertical, 12)
                    .background(Color(.secondarySystemBackground)).cornerRadius(12)
            }
            .buttonStyle(.plain)
        } else if let job = downloads.job(for: key) {
            DownloadProgressStrip(job: job)
        } else {
            Button {
                downloads.enqueueWnacg(aid: comic.aid, title: comic.title,
                                       cover: comic.cover,
                                       category: info?.categoryName ?? "")
            } label: {
                Label("下载全本", systemImage: "arrow.down.circle")
                    .font(.headline).foregroundColor(accentPink)
                    .frame(maxWidth: .infinity).padding(.vertical, 12)
                    .background(Color(.secondarySystemBackground)).cornerRadius(12)
            }
            .buttonStyle(.plain)
        }
    }

    private var displayPages: Int {
        if let info, info.pages > 0 { return info.pages }
        return comic.pages
    }

    private var metaRow: some View {
        HStack(spacing: 5) {
            Button {
                UIPasteboard.general.string = "wnacg\(comic.aid)"
                withAnimation { idCopied = true }
                Task {
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    withAnimation { idCopied = false }
                }
            } label: {
                HStack(spacing: 3) {
                    Text("ID wnacg\(comic.aid)")
                    Image(systemName: idCopied ? "checkmark" : "doc.on.doc")
                        .font(.system(size: 9))
                    if idCopied { Text("已复制") }
                }
                .font(.caption).foregroundColor(accentPink)
            }
            .buttonStyle(.plain)
            Text("· \(metaLine)").font(.caption).foregroundColor(.secondary)
        }
    }

    private var metaLine: String {
        var parts: [String] = []
        if let info, info.favourites > 0 { parts.append("收藏 \(info.favourites)") }
        if displayPages > 0 { parts.append("\(displayPages) 页") }
        if !comic.date.isEmpty { parts.append(comic.date) }
        return parts.joined(separator: " · ")
    }

    private func sectionHeader(_ title: String) -> some View {
        HStack(spacing: 6) {
            RoundedRectangle(cornerRadius: 2)
                .fill(accentPink).frame(width: 3, height: 14)
            Text(title).font(.subheadline.weight(.bold))
        }
        .padding(.top, 6)
    }

    @ViewBuilder
    private func detailMeta(_ info: WnacgDetailInfo) -> some View {
        if !info.categoryName.isEmpty || !info.uploader.isEmpty {
            HStack(spacing: 10) {
                if !info.categoryName.isEmpty {
                    Button {
                        if let cateID = info.categoryID {
                            categoryRoute = WnacgCategory(cateID: cateID,
                                                          name: info.categoryName)
                        }
                    } label: {
                        Text(info.categoryName)
                            .font(.caption.weight(.medium))
                            .padding(.horizontal, 10).padding(.vertical, 5)
                            .background(accentPink.opacity(0.15))
                            .foregroundColor(accentPink)
                            .cornerRadius(999)
                    }
                    .buttonStyle(.plain)
                }
                if !info.uploader.isEmpty {
                    Button {
                        if !info.uploaderID.isEmpty { uploaderRoute = info.uploaderID }
                    } label: {
                        HStack(spacing: 3) {
                            Image(systemName: "person.crop.circle")
                            Text("上傳者：\(info.uploader)")
                            if !info.uploaderID.isEmpty {
                                Image(systemName: "chevron.right")
                                    .font(.system(size: 9))
                            }
                        }
                        .font(.caption).foregroundColor(accentPink)
                    }
                    .buttonStyle(.plain)
                    .disabled(info.uploaderID.isEmpty)
                }
            }
        }
        if !info.tags.isEmpty {
            sectionHeader("标签")
            FlowChips(items: info.tags.map(\.name)) { name in
                tagRoute = info.tags.first { $0.name == name }
            }
        }
        sectionHeader("简介")
        Text(info.intro.isEmpty ? "暂无简介" : info.intro)
            .font(.subheadline).foregroundColor(.secondary)
        if !info.related.isEmpty {
            sectionHeader("看过这本的人也看了")
            relatedGrid(info.related)
        }
        if !info.similar.isEmpty {
            sectionHeader("相似标签推荐")
            relatedGrid(info.similar)
        }
    }

    private func relatedGrid(_ items: [WnacgComic]) -> some View {
        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10),
                                 count: 3), spacing: 14) {
            ForEach(items) { item in
                NavigationLink {
                    WnacgDetailView(comic: item)
                } label: {
                    VStack(alignment: .leading, spacing: 5) {
                        WnacgCover(url: item.coverURL, cornerRadius: 8)
                        Text(item.title)
                            .font(.caption.weight(.medium))
                            .foregroundColor(.primary)
                            .lineLimit(2, reservesSpace: true)
                            .multilineTextAlignment(.leading)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                }
                .buttonStyle(.plain)
            }
        }
    }

    private var header: some View {
        ZStack {
            WnacgImage(url: comic.coverURL)
                .frame(height: 250).clipped().blur(radius: 24).opacity(0.55)
            WnacgCover(url: comic.coverURL, cornerRadius: 8)
                .frame(width: 150)
                .shadow(radius: 8)
        }
        .frame(height: 250)
    }
}

struct WnacgUploaderView: View {
    let uid: String
    let name: String
    @State private var items: [WnacgComic] = []
    @State private var loading = false
    @State private var ended = false
    @State private var loadFailed = false

    var body: some View {
        ScrollView {
            if loadFailed && items.isEmpty {
                Button { Task { await loadMore() } } label: {
                    Text("加载失败，点击重试").font(.headline).foregroundColor(accentPink)
                }
                .frame(maxWidth: .infinity).padding(.vertical, 60)
            } else if items.isEmpty && ended {
                Text("没有作品").foregroundColor(.secondary)
                    .frame(maxWidth: .infinity).padding(.vertical, 60)
            } else if items.isEmpty {
                ProgressView("加载中…")
                    .frame(maxWidth: .infinity).padding(.vertical, 60)
            } else {
                WnacgGrid(items: items, onLastAppear: {
                    Task { await loadMore() }
                })
            }
        }
        .navigationTitle(name.isEmpty ? "上传者作品" : name)
        .navigationBarTitleDisplayMode(.inline)
        .task { if items.isEmpty { await loadMore() } }
    }

    private func loadMore() async {
        if loading || ended { return }
        loading = true
        loadFailed = false
        do {
            let next = try await WnacgClient.shared.uploaderWorks(
                uid: uid, cursor: items.last?.aid)
            let known = Set(items.map(\.aid))
            let fresh = next.filter { !known.contains($0.aid) }
            if fresh.isEmpty { ended = true }
            items += fresh
        } catch {
            loadFailed = true
        }
        loading = false
    }
}

// MARK: reader

struct WnacgReaderView: View {
    let comic: WnacgComic
    let startPage: Int
    @Environment(\.dismiss) private var dismiss
    @State private var urls: [URL] = []
    @State private var loadFailed = false
    @State private var chromeVisible = true
    @State private var showBrightness = false
    @State private var currentPage = 1
    @State private var displayIndex = 0
    @State private var sliderValue: Double = 0
    @State private var jumpTarget: Int?
    @State private var sliderEditing = false
    @State private var sliderEditEndedAt = Date.distantPast
    @State private var didJump = false
    /// 1-based page being restored; top pages appearing before the
    /// jump lands must not overwrite the saved page with page 1.
    @State private var restoreTargetPage: Int?
    // Shared with the JM reader so mode/brightness carry across sources.
    @AppStorage("reader.mode") private var readerMode = "scroll"
    @AppStorage("reader.rtl") private var readerRTL = false
    @AppStorage("reader.brightness") private var readerBrightness = 1.0

    private var paged: Bool { readerMode == "page" }
    private func displayIndex(forLogical page: Int) -> Int {
        readerRTL ? max(urls.count - 1 - page, 0) : page
    }
    private func logicalPage(forDisplay idx: Int) -> Int {
        readerRTL ? max(urls.count - 1 - idx, 0) : idx
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if loadFailed {
                VStack(spacing: 12) {
                    Text("加载失败").font(.headline).foregroundColor(.white)
                    Button("重试") { Task { await load() } }
                }
            } else if urls.isEmpty {
                ProgressView().tint(.white)
            } else {
                content
            }
            if readerBrightness < 1 {
                Color.black.opacity((1 - readerBrightness) * 0.85)
                    .ignoresSafeArea().allowsHitTesting(false)
            }
            if chromeVisible { chromeOverlay }
        }
        .statusBarHidden(!chromeVisible)
        .swipeAnywhereBack(enabled: !sliderEditing && !paged) {
            if Date().timeIntervalSince(sliderEditEndedAt) > 0.35 { dismiss() }
        }
        .onChange(of: chromeVisible) { if !$0 { showBrightness = false } }
        .onChange(of: readerMode) { _ in
            if paged { displayIndex = displayIndex(forLogical: currentPage - 1) }
        }
        .onChange(of: readerRTL) { _ in
            if paged { displayIndex = displayIndex(forLogical: currentPage - 1) }
        }
        .task { if urls.isEmpty { await load() } }
    }

    private var content: some View {
        ScrollViewReader { proxy in
            Group {
                if paged { pagedContent } else { scrollContent(proxy: proxy) }
            }
            .onChange(of: jumpTarget) { target in
                guard let target, urls.indices.contains(target) else { return }
                if target + 1 != restoreTargetPage {
                    restoreTargetPage = nil
                    currentPage = target + 1
                }
                if paged {
                    displayIndex = displayIndex(forLogical: target)
                } else {
                    withAnimation { proxy.scrollTo(target, anchor: .top) }
                }
                jumpTarget = nil
            }
        }
    }

    private func scrollContent(proxy: ScrollViewProxy) -> some View {
        ScrollView {
            LazyVStack(spacing: 0) {
                ForEach(Array(urls.enumerated()), id: \.offset) { index, url in
                    WnacgReaderPage(url: url)
                        .id(index)
                        .onAppear {
                            if let target = restoreTargetPage {
                                guard index + 1 == target else { return }
                                restoreTargetPage = nil
                            }
                            guard currentPage != index + 1 else {
                                WnacgStore.record(comic: comic, page: index + 1)
                                return
                            }
                            currentPage = index + 1
                            sliderValue = Double(index)
                            WnacgStore.record(comic: comic, page: index + 1)
                        }
                }
                Text("— 本话完 —")
                    .font(.caption).foregroundColor(.gray)
                    .padding(.vertical, 24)
            }
        }
        .onTapGesture {
            withAnimation(.easeInOut(duration: 0.2)) { chromeVisible.toggle() }
        }
        .onAppear {
            if !didJump, startPage > 1, startPage <= urls.count {
                didJump = true
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) {
                    proxy.scrollTo(startPage - 1, anchor: .top)
                }
            }
        }
    }

    private var pagedContent: some View {
        TabView(selection: $displayIndex) {
            ForEach(urls.indices, id: \.self) { dIdx in
                let logical = logicalPage(forDisplay: dIdx)
                ZStack {
                    WnacgReaderPage(url: urls[logical])
                    HStack(spacing: 0) {
                        tapZone { stepPage(displayDelta: readerRTL ? 1 : -1) }
                        tapZone {
                            withAnimation(.easeInOut(duration: 0.2)) { chromeVisible.toggle() }
                        }
                        tapZone { stepPage(displayDelta: readerRTL ? -1 : 1) }
                    }
                }
                .tag(dIdx)
            }
        }
        .tabViewStyle(.page(indexDisplayMode: .never))
        .onChange(of: displayIndex) { newValue in
            let logical = logicalPage(forDisplay: newValue)
            if currentPage != logical + 1 {
                restoreTargetPage = nil
                currentPage = logical + 1
                sliderValue = Double(logical)
                WnacgStore.record(comic: comic, page: logical + 1)
            }
        }
    }

    private func tapZone(action: @escaping () -> Void) -> some View {
        Color.clear
            .contentShape(Rectangle())
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .onTapGesture { action() }
    }

    private func stepPage(displayDelta: Int) {
        let next = displayIndex + displayDelta
        guard urls.indices.contains(next) else { return }
        withAnimation { displayIndex = next }
    }

    private var chromeOverlay: some View {
        VStack {
            HStack(spacing: 10) {
                Button { dismiss() } label: {
                    Image(systemName: "chevron.left").font(.headline)
                        .padding(9).glassSurface(Circle(), interactive: true)
                }
                Text(comic.title)
                    .font(.subheadline).lineLimit(1)
                    .padding(.horizontal, 10).padding(.vertical, 6)
                    .glassSurface(RoundedRectangle(cornerRadius: 10))
                Spacer()
                Button {
                    withAnimation(.easeInOut(duration: 0.2)) { showBrightness.toggle() }
                } label: {
                    Image(systemName: "sun.max").font(.subheadline)
                        .padding(9).glassSurface(Circle(), interactive: true)
                }
                Menu {
                    Button(paged ? "上下卷轴" : "✓ 上下卷轴") { readerMode = "scroll" }
                    Button(paged ? "✓ 横向翻页" : "横向翻页") { readerMode = "page" }
                    if paged {
                        Divider()
                        Button(readerRTL ? "从左往右" : "✓ 从左往右") { readerRTL = false }
                        Button(readerRTL ? "✓ 从右往左" : "从右往左") { readerRTL = true }
                    }
                } label: {
                    Image(systemName: "rectangle.split.2x1").font(.subheadline)
                        .padding(9).glassSurface(Circle(), interactive: true)
                }
                if !urls.isEmpty {
                    Text("\(currentPage) / \(urls.count)")
                        .font(.caption)
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .glassSurface(RoundedRectangle(cornerRadius: 10))
                }
            }
            .foregroundColor(.white)
            .padding(.horizontal, 12)
            Spacer()
            if showBrightness {
                HStack(spacing: 8) {
                    Image(systemName: "sun.min").font(.footnote)
                    Slider(value: $readerBrightness, in: 0.15...1) { editing in
                        sliderEditing = editing
                        if !editing { sliderEditEndedAt = Date() }
                    }
                    .tint(accentPink)
                    Image(systemName: "sun.max").font(.footnote)
                }
                .foregroundColor(.white)
                .padding(.horizontal, 14).padding(.vertical, 4)
                .frame(width: 260)
                .glassSurface(RoundedRectangle(cornerRadius: 24))
                .padding(.bottom, 8)
                .transition(.opacity)
            }
            if !urls.isEmpty {
                HStack(spacing: 10) {
                    Text("\(currentPage) / \(urls.count)")
                        .font(.footnote).foregroundColor(accentPink)
                        .fixedSize()
                    Slider(value: $sliderValue,
                           in: 0...Double(max(urls.count - 1, 1)), step: 1) { editing in
                        sliderEditing = editing
                        if !editing {
                            sliderEditEndedAt = Date()
                            jumpTarget = Int(sliderValue)
                        }
                    }
                    .tint(accentPink)
                }
                .font(.subheadline).foregroundColor(.white)
                .padding(.horizontal, 16).padding(.vertical, 10)
                .glassSurface(RoundedRectangle(cornerRadius: 30))
                .padding(.horizontal, 10).padding(.bottom, 8)
            }
        }
        .transition(.opacity)
    }

    private func load() async {
        loadFailed = false
        do {
            urls = try await WnacgClient.shared.pageURLs(aid: comic.aid)
            currentPage = min(max(1, startPage), max(1, urls.count))
            sliderValue = Double(currentPage - 1)
            displayIndex = displayIndex(forLogical: currentPage - 1)
            restoreTargetPage = currentPage > 1 ? currentPage : nil
            WnacgStore.record(comic: comic, page: currentPage)
            if let target = restoreTargetPage {
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
                    guard restoreTargetPage == target else { return }
                    restoreTargetPage = nil
                    currentPage = target
                    sliderValue = Double(target - 1)
                    WnacgStore.record(comic: comic, page: target)
                }
            }
        } catch {
            loadFailed = true
        }
    }
}

struct WnacgReaderPage: View {
    let url: URL
    @State private var image: UIImage?

    var body: some View {
        Group {
            if let image {
                Image(uiImage: image)
                    .resizable()
                    .aspectRatio(contentMode: .fit)
                    .frame(maxWidth: .infinity)
            } else {
                Rectangle().fill(Color.white.opacity(0.07))
                    .aspectRatio(3 / 4, contentMode: .fit)
                    .frame(maxWidth: .infinity)
                    .overlay(ProgressView().tint(.gray))
            }
        }
        .task(id: url) {
            image = await WnacgImageLoader.shared.load(url)
        }
    }
}

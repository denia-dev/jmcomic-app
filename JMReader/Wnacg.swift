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

    private func fetch(_ urlString: String, referer: String? = nil) async throws -> String {
        guard let url = URL(string: urlString) else { throw WnacgError.badResponse }
        var req = URLRequest(url: url)
        req.timeoutInterval = 25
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

    func search(keyword: String, page: Int) async throws -> [WnacgComic] {
        let q = keyword.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? keyword
        var url = "\(base)/search/?q=\(q)"
        if page > 1 { url += "&p=\(page)" }
        let html = try await fetch(url)
        return Self.parseList(html)
    }

    func pageURLs(aid: String) async throws -> [URL] {
        let html = try await fetch("\(base)/photos-item-aid-\(aid).html",
                                   referer: "\(base)/photos-slide-aid-\(aid).html")
        // mReader.initData({"page_url":["http://img5.qy0.ru/...?verify=...", ...]})
        guard let start = html.range(of: "\"page_url\"") else { throw WnacgError.parseFailed }
        let tail = html[start.upperBound...]
        let pattern = #"https?:\\?/\\?/[^"\\]+"#
        guard let regex = try? NSRegularExpression(pattern: pattern) else {
            throw WnacgError.parseFailed
        }
        let ns = tail as NSString
        var urls: [URL] = []
        for m in regex.matches(in: String(tail), range: NSRange(location: 0, length: ns.length)) {
            var s = ns.substring(with: m.range)
            s = s.replacingOccurrences(of: "\\/", with: "/")
            if s.hasPrefix("http://") { s = "https://" + s.dropFirst(7) }
            if let u = URL(string: s) { urls.append(u) }
        }
        if urls.isEmpty { throw WnacgError.parseFailed }
        return urls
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
            let title = decodeEntities(
                firstMatch(#"class="txtA"[^>]*>([^<]+)</a>"#, in: chunk) ?? "")
                .trimmingCharacters(in: .whitespacesAndNewlines)
            let info = firstMatch(#"class="info">([^<]+)"#, in: chunk) ?? ""
            let pages = Int(firstMatch(#"(\d+)\s*張圖片"#, in: info) ?? "") ?? 0
            let date = firstMatch(#"(\d{4}-\d{2}-\d{2})"#, in: info) ?? ""
            if title.isEmpty { continue }
            seen.insert(aid)
            out.append(WnacgComic(aid: aid, title: title, cover: cover,
                                  pages: pages, date: date))
        }
        return out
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

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                searchBar
                entryRow
                WnacgPagedGrid(fetchPage: { page in
                    try await WnacgClient.shared.latest(page: page)
                })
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
            })
        }
        .navigationTitle(keyword)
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
    @State private var items: [WnacgComic] = []
    @State private var page = 0
    @State private var loading = false
    @State private var ended = false
    @State private var loadFailed = false

    var body: some View {
        Group {
            if loadFailed && items.isEmpty {
                VStack(spacing: 12) {
                    Text("加载失败").font(.headline)
                    Button("重试") { Task { await loadNext() } }
                }
                .frame(maxWidth: .infinity).padding(.vertical, 60)
            } else if items.isEmpty {
                ProgressView("加载中…")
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
        do {
            let next = try await fetchPage(page + 1)
            let known = Set(items.map(\.aid))
            let fresh = next.filter { !known.contains($0.aid) }
            if fresh.isEmpty { ended = true }
            items += fresh
            page += 1
        } catch {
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
    @State private var favourited = false
    @State private var lastPage: Int?
    @State private var showReader = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                header
                VStack(alignment: .leading, spacing: 12) {
                    Text(comic.title)
                        .font(.title3.weight(.bold))
                    HStack(spacing: 10) {
                        if comic.pages > 0 {
                            Text("\(comic.pages) 页")
                                .font(.caption.weight(.medium))
                                .padding(.horizontal, 10).padding(.vertical, 5)
                                .background(accentPink.opacity(0.15))
                                .foregroundColor(accentPink)
                                .cornerRadius(999)
                        }
                        if !comic.date.isEmpty {
                            Text(comic.date).font(.caption).foregroundColor(.secondary)
                        }
                    }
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
                }
                .padding(.horizontal, 16).padding(.vertical, 14)
            }
        }
        .navigationBarTitleDisplayMode(.inline)
        .swipeAnywhereBack { dismiss() }
        .fullScreenCover(isPresented: $showReader) {
            WnacgReaderView(comic: comic, startPage: lastPage ?? 1)
        }
        .onAppear {
            favourited = WnacgStore.isFavourite(comic.aid)
            lastPage = WnacgStore.lastPage(aid: comic.aid)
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

// MARK: reader

struct WnacgReaderView: View {
    let comic: WnacgComic
    let startPage: Int
    @Environment(\.dismiss) private var dismiss
    @State private var urls: [URL] = []
    @State private var loadFailed = false
    @State private var chromeVisible = true
    @State private var currentPage = 1
    @State private var didJump = false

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
                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(spacing: 0) {
                            ForEach(Array(urls.enumerated()), id: \.offset) { index, url in
                                WnacgReaderPage(url: url)
                                    .id(index)
                                    .onAppear {
                                        currentPage = index + 1
                                        WnacgStore.record(comic: comic, page: index + 1)
                                    }
                            }
                            Text("— 本话完 —")
                                .font(.caption).foregroundColor(.gray)
                                .padding(.vertical, 24)
                        }
                    }
                    .onTapGesture { chromeVisible.toggle() }
                    .onAppear {
                        // Jump to the saved page once the list exists.
                        if !didJump, startPage > 1, startPage <= urls.count {
                            didJump = true
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) {
                                proxy.scrollTo(startPage - 1, anchor: .top)
                            }
                        }
                    }
                }
            }
            if chromeVisible {
                VStack {
                    HStack(spacing: 12) {
                        Button { dismiss() } label: {
                            Image(systemName: "xmark")
                                .font(.headline).foregroundColor(.white)
                        }
                        Text(comic.title)
                            .font(.subheadline).foregroundColor(.white)
                            .lineLimit(1)
                        Spacer()
                        if !urls.isEmpty {
                            Text("\(currentPage) / \(urls.count)")
                                .font(.caption).foregroundColor(.white)
                        }
                    }
                    .padding(.horizontal, 16).padding(.vertical, 10)
                    .background(Color.black.opacity(0.55))
                    Spacer()
                }
            }
        }
        .statusBarHidden(!chromeVisible)
        .task { if urls.isEmpty { await load() } }
    }

    private func load() async {
        loadFailed = false
        do {
            urls = try await WnacgClient.shared.pageURLs(aid: comic.aid)
            currentPage = min(max(1, startPage), max(1, urls.count))
            WnacgStore.record(comic: comic, page: currentPage)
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

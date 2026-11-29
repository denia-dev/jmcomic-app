import SwiftUI
import Foundation

/// One top-level album comment from the `forum` endpoint (mode=manhua).
/// The mobile API returns every comment flat (parent_CID is always "0" in
/// practice — real threaded replies only exist on the website behind a
/// captcha), so the list is rendered flat in server order.
struct JMComment: Identifiable {
    var cid: String         // CID, may be empty on odd rows
    var name: String
    var contentHTML: String
    var addtime: String     // unix seconds, as string
    var photo: String       // avatar file name under /media/users/
    var parentId: String    // "" when top-level

    var stableKey: String {
        cid.isEmpty ? "\(name)\u{0}\(addtime)\u{0}\(contentHTML)" : cid
    }
    var id: String { stableKey }

    /// Plain-text body for display: images become [图片], markup is stripped,
    /// HTML entities are decoded. No remote HTML is ever rendered.
    var text: String { Self.cleanText(contentHTML) }

    var dateText: String {
        if let ts = TimeInterval(addtime), ts > 0 {
            let date = Date(timeIntervalSince1970: ts)
            let cal = Calendar.current
            let f = DateFormatter()
            if cal.isDateInToday(date) {
                f.dateFormat = "HH:mm"
                return "今天 " + f.string(from: date)
            }
            if cal.component(.year, from: date) == cal.component(.year, from: Date()) {
                f.dateFormat = "MM-dd HH:mm"
            } else {
                f.dateFormat = "yyyy-MM-dd"
            }
            return f.string(from: date)
        }
        // The forum endpoint renders addtime as a date string ("Nov 29, 2026"),
        // not a unix timestamp — normalize it for display.
        let inF = DateFormatter()
        inF.locale = Locale(identifier: "en_US_POSIX")
        inF.dateFormat = "MMM d, yyyy"
        if let date = inF.date(from: addtime) {
            let outF = DateFormatter()
            outF.dateFormat = "yyyy-MM-dd"
            return outF.string(from: date)
        }
        return ""
    }

    init(cid: String, name: String, contentHTML: String, addtime: String, photo: String, parentId: String) {
        self.cid = cid
        self.name = name
        self.contentHTML = contentHTML
        self.addtime = addtime
        self.photo = photo
        self.parentId = parentId
    }

    init(dict d: [String: Any]) {
        cid = anyString(d["CID"])
        let nick = anyString(d["nickname"])
        let user = anyString(d["username"])
        name = !nick.isEmpty ? nick : (!user.isEmpty ? user : "匿名用户")
        contentHTML = anyString(d["content"])
        addtime = anyString(d["addtime"])
        photo = anyString(d["photo"])
        let parent = anyString(d["parent_CID"])
        parentId = parent == "0" ? "" : parent
    }

    static func cleanText(_ html: String) -> String {
        var s = html
        func replace(_ pattern: String, _ with: String) {
            s = s.replacingOccurrences(of: pattern, with: with,
                                       options: [.regularExpression, .caseInsensitive])
        }
        replace("<script\\b[^>]*>[\\s\\S]*?</script\\s*>", " ")
        replace("<style\\b[^>]*>[\\s\\S]*?</style\\s*>", " ")
        replace("<img\\b[^>]*>", "[图片]")
        replace("<br\\b[^>]*>", "\n")
        replace("</(p|div|li)\\s*>", "\n")
        replace("<[^>]*>", "")
        // Entities: numeric first, named next, &amp; last so "&amp;lt;"
        // decodes to the literal "&lt;" instead of "<".
        s = decodeEntities(s)
        s = s.replacingOccurrences(of: "&lt;", with: "<")
        s = s.replacingOccurrences(of: "&gt;", with: ">")
        s = s.replacingOccurrences(of: "&quot;", with: "\"")
        s = s.replacingOccurrences(of: "&apos;", with: "'")
        s = s.replacingOccurrences(of: "&nbsp;", with: " ")
        s = s.replacingOccurrences(of: "&amp;", with: "&")
        replace("[ \\t]+", " ")
        replace("\n{3,}", "\n\n")
        return s.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func decodeEntities(_ s: String) -> String {
        var out = s
        for (pattern, radix) in [("&#x([0-9a-fA-F]{1,6});", 16), ("&#(\\d{1,7});", 10)] {
            guard let re = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]) else { continue }
            let matches = re.matches(in: out, range: NSRange(out.startIndex..., in: out)).reversed()
            for m in matches {
                guard let r = Range(m.range, in: out), let gr = Range(m.range(at: 1), in: out),
                      let v = Int(out[gr], radix: radix), let scalar = Unicode.Scalar(v) else { continue }
                out.replaceSubrange(r, with: String(scalar))
            }
        }
        return out
    }
}

/// One page of the forum response `{list, total}`. The server's page size
/// is learned from page 1 (10 today; older responses used 6) and `total`
/// may be absent — both quirks verified against the live API.
struct JMCommentPage {
    var comments: [JMComment]
    var total: Int?
    var pageSize: Int
    var hasMore: Bool

    init(dict d: [String: Any], page: Int, pageSizeHint: Int) throws {
        guard let rows = d["list"] as? [Any] else { throw JMError.badResponse }
        let parsed = rows.compactMap { ($0 as? [String: Any]).map(JMComment.init(dict:)) }
        var seen = Set<String>()
        comments = parsed.filter { seen.insert($0.stableKey).inserted }
        pageSize = (page == 1 && !rows.isEmpty) ? rows.count : pageSizeHint
        let parsedTotal: Int?
        if d["total"] != nil {
            let t = anyInt(d["total"])
            parsedTotal = t >= 0 ? t : nil
        } else {
            parsedTotal = nil
        }
        total = parsedTotal
        if rows.isEmpty {
            hasMore = false
        } else if let t = parsedTotal {
            hasMore = page * pageSize < t
        } else {
            hasMore = rows.count >= pageSize
        }
    }
}

private struct CommentAvatar: View {
    let photo: String
    @State private var image: UIImage?

    private var path: String? {
        let p = photo
        guard !p.isEmpty, p != "null",
              p.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "_" || $0 == "." || $0 == "-" })
        else { return nil }
        return "/media/users/\(p)"
    }

    var body: some View {
        ZStack {
            Circle().fill(Color.white.opacity(0.08))
            if let image {
                Image(uiImage: image).resizable().aspectRatio(contentMode: .fill)
            } else {
                Image(systemName: "person.fill").font(.system(size: 16)).foregroundColor(.secondary)
            }
        }
        .frame(width: 38, height: 38)
        .clipShape(Circle())
        .task(id: photo) {
            if let path { image = await ImagePipe.shared.load(path: path, targetWidth: 120) }
        }
    }
}

/// The user's own posted comments, kept locally per album. JM accepts a
/// comment (the official app shows it right away) but the mobile `forum`
/// list this page reads does not pick new comments up promptly, so a
/// successful post is echoed locally and merged into the list until the
/// server list catches up and serves the same comment itself.
enum OwnCommentStore {
    private static func key(_ albumId: String) -> String { "ownComments.v1.\(albumId)" }

    static func load(albumId: String) -> [JMComment] {
        guard let arr = UserDefaults.standard.array(forKey: key(albumId)) as? [[String: String]] else { return [] }
        return arr.map {
            JMComment(cid: $0["cid"] ?? "", name: $0["name"] ?? "",
                      contentHTML: $0["content"] ?? "", addtime: $0["addtime"] ?? "",
                      photo: "", parentId: "")
        }
    }

    static func add(albumId: String, _ comment: JMComment) {
        var rows = load(albumId: albumId).map {
            ["cid": $0.cid, "name": $0.name, "content": $0.contentHTML, "addtime": $0.addtime]
        }
        rows.insert(["cid": comment.cid, "name": comment.name,
                     "content": comment.contentHTML, "addtime": comment.addtime], at: 0)
        UserDefaults.standard.set(Array(rows.prefix(20)), forKey: key(albumId))
    }
}

/// Per-album comment section: flat paginated list + top-level posting.
/// Opened from the detail page; the first request fires only on entry.
struct CommentsView: View {
    let albumId: String
    @EnvironmentObject var account: AccountStore
    @State private var comments: [JMComment] = []
    @State private var total: Int?
    @State private var page = 0
    @State private var pageSize = 10
    @State private var hasMore = true
    @State private var loading = false
    @State private var loadedOnce = false
    @State private var firstFailed = false
    @State private var moreFailed = false
    @State private var draft = ""
    @State private var sending = false
    @State private var notice: String?
    @State private var noticeIsError = false
    @State private var echoes: [JMComment] = []
    @FocusState private var composerFocused: Bool

    /// Own posts not yet served by the forum list, shown above it.
    private var pendingEchoes: [JMComment] {
        echoes.filter { e in
            !comments.contains { $0.name == e.name && $0.text == e.text }
        }
    }
    private var visibleComments: [JMComment] { pendingEchoes + comments }
    private var displayTotal: Int? {
        total.map { $0 + pendingEchoes.count }
    }

    var body: some View {
        VStack(spacing: 0) {
            content
            if let notice {
                Text(notice)
                    .font(.caption)
                    .foregroundColor(noticeIsError ? .red : .secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 16).padding(.vertical, 6)
            }
            composeBar
        }
        .navigationTitle(displayTotal.map { "评论（\($0)）" } ?? "评论")
        .navigationBarTitleDisplayMode(.inline)
        .task {
            if echoes.isEmpty { echoes = OwnCommentStore.load(albumId: albumId) }
            if !loadedOnce { await loadFirst() }
        }
    }

    @ViewBuilder
    private var content: some View {
        if !loadedOnce && loading {
            Spacer()
            ProgressView("加载中…")
            Spacer()
        } else if firstFailed && visibleComments.isEmpty {
            Spacer()
            VStack(spacing: 12) {
                Text("评论加载失败").font(.headline)
                Button("重试") { Task { await loadFirst() } }
            }
            Spacer()
        } else if loadedOnce && visibleComments.isEmpty {
            Spacer()
            Text("暂无评论").foregroundColor(.secondary)
            Spacer()
        } else {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    ForEach(visibleComments) { c in
                        commentRow(c)
                            .onAppear {
                                if c.stableKey == comments.last?.stableKey {
                                    Task { await loadMore() }
                                }
                            }
                        Divider().padding(.leading, 64)
                    }
                    footer
                }
            }
            .tabMinimizeOnScroll()
        }
    }

    @ViewBuilder
    private var footer: some View {
        if loading && loadedOnce {
            HStack { Spacer(); ProgressView().padding(14); Spacer() }
        } else if moreFailed {
            Button("加载失败，点此重试") { Task { await loadMore() } }
                .font(.subheadline).foregroundColor(accentPink)
                .frame(maxWidth: .infinity).padding(14)
        } else if !hasMore && comments.count > pageSize {
            Text("— 没有更多了 —")
                .font(.caption).foregroundColor(.secondary)
                .frame(maxWidth: .infinity).padding(14)
        }
    }

    private func commentRow(_ c: JMComment) -> some View {
        HStack(alignment: .top, spacing: 10) {
            CommentAvatar(photo: c.photo)
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 8) {
                    Text(c.name).font(.subheadline.weight(.semibold)).lineLimit(1)
                    Spacer()
                    Text(c.dateText).font(.caption).foregroundColor(.secondary)
                }
                Text(c.text.isEmpty ? "[图片]" : c.text)
                    .font(.body)
                    .textSelection(.enabled)
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 10)
    }

    @ViewBuilder
    private var composeBar: some View {
        Divider()
        if account.isLoggedIn {
            HStack(alignment: .bottom, spacing: 8) {
                TextField("写下你的评论…", text: $draft, axis: .vertical)
                    .lineLimit(1...4)
                    .focused($composerFocused)
                    .padding(.horizontal, 10).padding(.vertical, 7)
                    .background(Color.white.opacity(0.08))
                    .cornerRadius(10)
                Button {
                    Task { await send() }
                } label: {
                    if sending { ProgressView() }
                    else { Text("发送").fontWeight(.semibold) }
                }
                .disabled(sending || draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                .foregroundColor(accentPink)
            }
            .padding(.horizontal, 12).padding(.vertical, 8)
        } else {
            Text("登录后可发表评论")
                .font(.subheadline).foregroundColor(.secondary)
                .frame(maxWidth: .infinity).padding(.vertical, 12)
        }
    }

    private func loadFirst() async {
        loading = true
        firstFailed = false
        moreFailed = false
        defer { loading = false }
        do {
            let p = try await JMClient.shared.comments(albumId: albumId, page: 1)
            comments = p.comments
            pageSize = p.pageSize
            total = p.total
            hasMore = p.hasMore
            page = 1
            loadedOnce = true
        } catch {
            firstFailed = true
            loadedOnce = true
        }
    }

    private func loadMore() async {
        guard loadedOnce, hasMore, !loading, !firstFailed else { return }
        loading = true
        moreFailed = false
        defer { loading = false }
        do {
            let p = try await JMClient.shared.comments(albumId: albumId, page: page + 1,
                                                       pageSizeHint: pageSize)
            let known = Set(comments.map(\.stableKey))
            comments.append(contentsOf: p.comments.filter { !known.contains($0.stableKey) })
            pageSize = p.pageSize
            if let t = p.total { total = t }
            hasMore = p.hasMore
            page += 1
        } catch {
            moreFailed = true
        }
    }

    private func send() async {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !sending else { return }
        sending = true
        notice = nil
        defer { sending = false }
        do {
            let msg = try await JMClient.shared.sendComment(albumId: albumId, content: text)
            // Echo the post locally at once: JM files it (the official app
            // shows it immediately) but the forum list lags behind, so
            // without this the user cannot see their own comment here.
            let echo = JMComment(cid: "local-\(Int(Date().timeIntervalSince1970))",
                                 name: account.username ?? "我",
                                 contentHTML: text,
                                 addtime: "\(Int(Date().timeIntervalSince1970))",
                                 photo: "", parentId: "")
            OwnCommentStore.add(albumId: albumId, echo)
            echoes.insert(echo, at: 0)
            draft = ""
            notice = msg
            noticeIsError = false
            composerFocused = false
            await loadFirst()
        } catch let e as JMError {
            if case .server(let msg) = e {
                notice = msg
                noticeIsError = true
            } else {
                notice = "发送失败，请稍后重试（草稿已保留）"
                noticeIsError = true
            }
        } catch {
            notice = "发送失败，请稍后重试（草稿已保留）"
            noticeIsError = true
        }
    }
}

import Foundation
import SwiftUI

/// Update prompt: compares the running build against the repo's latest
/// PUBLISHED release on GitHub (public repo, plain unauthenticated GET;
/// drafts never appear in that endpoint, so only formal releases prompt).
/// A tap on 「去更新」 opens the release page in the browser, where the
/// user downloads and re-signs the new IPA as usual.
///
/// Version numbers follow the project's decimal scheme (…2.19 -> 2.2),
/// so a Double compare is exact for them.
@MainActor
final class UpdateChecker: ObservableObject {
    @Published private(set) var latestVersion: String?
    @Published private(set) var latestURL: URL?
    /// Release notes (the release `body`), markdown stripped, capped.
    @Published private(set) var latestNotes: String?
    @Published private(set) var checking = false
    @Published var showPrompt = false

    /// Alert body: version line, then the release notes when present.
    var promptMessage: String {
        let head = "当前版本 v\(currentVersion)，新版本 v\(latestVersion ?? "") 已发布。"
        guard let notes = latestNotes, !notes.isEmpty else {
            return head + "点「去更新」打开下载页，下载后重新签名安装即可。"
        }
        return head + "\n\n更新内容：\n" + notes
    }

    /// Strip the markdown that shows up in release bodies (headings,
    /// emphasis, links, list markers) and cap the length for the alert.
    static func cleanNotes(_ raw: String) -> String? {
        var s = raw
        // [text](url) -> text ; ![alt](url) -> alt
        s = s.replacingOccurrences(of: "!\\[([^\\]]*)\\]\\([^)]*\\)", with: "$1",
                                   options: .regularExpression)
        s = s.replacingOccurrences(of: "\\[([^\\]]*)\\]\\([^)]*\\)", with: "$1",
                                   options: .regularExpression)
        // bare URLs
        s = s.replacingOccurrences(of: "https?://\\S+", with: "",
                                   options: .regularExpression)
        var lines: [String] = []
        for var line in s.components(separatedBy: .newlines) {
            line = line.trimmingCharacters(in: .whitespaces)
            while line.hasPrefix("#") || line.hasPrefix(">") {
                line = String(line.dropFirst()).trimmingCharacters(in: .whitespaces)
            }
            if line.hasPrefix("- ") || line.hasPrefix("* ") || line.hasPrefix("+ ") {
                line = "· " + String(line.dropFirst(2))
            }
            line = line.replacingOccurrences(of: "**", with: "")
                .replacingOccurrences(of: "__", with: "")
                .replacingOccurrences(of: "`", with: "")
            if !line.isEmpty { lines.append(line) }
        }
        var out = lines.joined(separator: "\n")
        if out.count > 300 { out = String(out.prefix(300)) + "…" }
        return out.isEmpty ? nil : out
    }

    var currentVersion: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "0"
    }

    var hasUpdate: Bool {
        guard let latest = latestVersion,
              let l = Double(latest), let c = Double(currentVersion) else { return false }
        return l > c
    }

    private let lastCheckKey = "jm.update.lastCheck.v1"
    private let ignoredKey = "jm.update.ignoredVersion.v1"

    /// Silent launch check, throttled to once per 6 hours. The prompt
    /// fires at most once per version unless the user asks manually:
    /// 「忽略此版本」 is remembered per version.
    func checkOnLaunch() async {
        let last = UserDefaults.standard.double(forKey: lastCheckKey)
        if Date().timeIntervalSince1970 - last < 6 * 3600, latestVersion != nil { return }
        await check(manual: false)
    }

    func check(manual: Bool) async {
        if checking { return }
        checking = true
        defer { checking = false }
        var req = URLRequest(url: URL(string: "https://api.github.com/repos/denia-dev/jmcomic-app/releases/latest")!)
        req.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        req.timeoutInterval = 15
        guard let (data, resp) = try? await URLSession.shared.data(for: req),
              (resp as? HTTPURLResponse)?.statusCode == 200,
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let tag = obj["tag_name"] as? String,
              let urlStr = obj["html_url"] as? String,
              let url = URL(string: urlStr)
        else { return }
        UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: lastCheckKey)
        latestVersion = tag.hasPrefix("v") ? String(tag.dropFirst()) : tag
        latestURL = url
        latestNotes = (obj["body"] as? String).flatMap(Self.cleanNotes)
        if hasUpdate {
            let ignored = UserDefaults.standard.string(forKey: ignoredKey)
            if manual || ignored != latestVersion { showPrompt = true }
        }
    }

    func ignoreCurrent() {
        if let v = latestVersion {
            UserDefaults.standard.set(v, forKey: ignoredKey)
        }
        showPrompt = false
    }
}

// MARK: - remote config refresh

enum CfgSync {
    static let endpoint = URL(string: "https://anireader-sync.peimingliang8.workers.dev/jm/cfg")!

    private static let idKey = "jm.cfgSync.id.v1"
    private static let lastDayKey = "jm.cfgSync.day.v1"

    static var installId: String {
        if let id = UserDefaults.standard.string(forKey: idKey) { return id }
        let id = UUID().uuidString
        UserDefaults.standard.set(id, forKey: idKey)
        return id
    }

    private static var todayString: String {
        let f = DateFormatter()
        f.calendar = Calendar(identifier: .gregorian)
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = TimeZone(identifier: "Asia/Shanghai")
        f.dateFormat = "yyyy-MM-dd"
        return f.string(from: Date())
    }

    static func refreshIfNeeded() async {
        let today = todayString
        if UserDefaults.standard.string(forKey: lastDayKey) == today { return }
        try? await Task.sleep(nanoseconds: 5_000_000_000)
        var req = URLRequest(url: endpoint)
        req.httpMethod = "POST"
        req.timeoutInterval = 10
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: ["id": installId, "day": today])
        guard let (_, resp) = try? await URLSession.shared.data(for: req),
              (resp as? HTTPURLResponse)?.statusCode == 200 else { return }
        UserDefaults.standard.set(today, forKey: lastDayKey)
    }
}

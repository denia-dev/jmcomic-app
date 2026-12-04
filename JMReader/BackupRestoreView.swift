import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// Settings page for the user backup (see UserDataBackup): export /
/// import a JSON file, or push / pull the same file on the user's own
/// WebDAV server. Export goes through UIActivityViewController and the
/// import picker is a UIKit document picker with asCopy — the SwiftUI
/// fileExporter/fileImporter pair silently never fires on self-signed
/// installs (standing lesson, same as the bookshelf import).
struct BackupRestoreView: View {
    @EnvironmentObject var appState: AppState
    @EnvironmentObject var library: LibraryStore
    @EnvironmentObject var history: SearchHistory
    @EnvironmentObject var browseHistory: BrowseHistoryStore
    @EnvironmentObject var blockStore: BlockTagStore
    @EnvironmentObject var readingStats: ReadingStatsStore
    @EnvironmentObject var localBooks: LocalBookStore

    @State private var status: String?
    @State private var statusIsError = false
    @State private var busy = false
    @State private var shareURL: URL?
    @State private var showShare = false
    @State private var showPicker = false
    @State private var pendingRestore: UserBackupFile?
    @State private var showRestoreConfirm = false

    @State private var davURL: String = WebDAVConfig.baseURLString
    @State private var davUser: String = WebDAVConfig.username
    @State private var davPass: String = WebDAVConfig.password

    var body: some View {
        ScrollView {
            VStack(spacing: 14) {
                localCard
                webdavCard
                if let status {
                    Text(status)
                        .font(.subheadline)
                        .foregroundColor(statusIsError ? .red : accentPink)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 4)
                }
                Text("备份包含本地收藏、阅读进度、观看与浏览历史、搜索历史、屏蔽名单、阅读统计、设置与线路、本地书籍的阅读位置。不包含账号登录信息、书籍文件和已下载的图片。")
                    .font(.caption).foregroundColor(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 4)
            }
            .padding(16)
        }
        .navigationTitle("备份与恢复")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showShare) {
            if let shareURL { BackupShareSheet(url: shareURL) }
        }
        .sheet(isPresented: $showPicker) {
            BackupDocumentPicker { url in
                showPicker = false
                if let url { loadPickedFile(url) }
            }
        }
        .alert("恢复这份备份？", isPresented: $showRestoreConfirm) {
            Button("取消", role: .cancel) { pendingRestore = nil }
            Button("恢复") {
                if let b = pendingRestore { applyBackup(b) }
                pendingRestore = nil
            }
        } message: {
            Text(pendingRestore.map(restoreSummary) ?? "")
        }
    }

    // MARK: - cards

    private var localCard: some View {
        VStack(spacing: 0) {
            actionRow(icon: "square.and.arrow.up", title: "导出备份文件",
                      subtitle: "生成 JSON 备份，经分享存到「文件」或其它 App") {
                exportToFile()
            }
            Divider().padding(.leading, 52)
            actionRow(icon: "square.and.arrow.down", title: "导入备份文件",
                      subtitle: "选择之前导出的备份文件并恢复") {
                showPicker = true
            }
        }
        .padding(.vertical, 6)
        .glassSurface(RoundedRectangle(cornerRadius: 20, style: .continuous))
    }

    private var webdavCard: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 12) {
                Image(systemName: "server.rack")
                    .foregroundColor(accentPink)
                    .frame(width: 24)
                Text("WebDAV").font(.headline)
            }
            .padding(.horizontal, 16).padding(.top, 12).padding(.bottom, 4)
            VStack(spacing: 10) {
                TextField("服务器地址，如 https://dav.example.com/jm", text: $davURL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .textFieldStyle(.roundedBorder)
                TextField("账号", text: $davUser)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .textFieldStyle(.roundedBorder)
                SecureField("密码（只存本机钥匙串）", text: $davPass)
                    .textFieldStyle(.roundedBorder)
                Button {
                    saveWebDAVSettings()
                } label: {
                    HStack {
                        Spacer()
                        Text("保存 WebDAV 设置").font(.subheadline.weight(.semibold))
                        Spacer()
                    }
                }
                .buttonStyle(.bordered)
                .tint(accentPink)
            }
            .padding(.horizontal, 16).padding(.vertical, 8)
            Divider().padding(.leading, 52)
            actionRow(icon: "arrow.up.to.line", title: "备份到 WebDAV",
                      subtitle: "上传为 \(WebDAVConfig.fileName)") {
                Task { await uploadToWebDAV() }
            }
            Divider().padding(.leading, 52)
            actionRow(icon: "arrow.down.to.line", title: "从 WebDAV 恢复",
                      subtitle: "下载 \(WebDAVConfig.fileName) 并恢复") {
                Task { await downloadFromWebDAV() }
            }
        }
        .padding(.bottom, 6)
        .glassSurface(RoundedRectangle(cornerRadius: 20, style: .continuous))
    }

    private func actionRow(icon: String, title: String, subtitle: String,
                           action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 12) {
                Image(systemName: icon)
                    .foregroundColor(accentPink)
                    .frame(width: 24)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title).foregroundColor(.primary)
                    Text(subtitle).font(.caption).foregroundColor(.secondary)
                }
                Spacer()
                if busy { ProgressView() }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(busy)
    }

    // MARK: - local file export / import

    private func exportToFile() {
        do {
            let backup = UserDataBackup.collect(library: library, history: history,
                                                 browseHistory: browseHistory, blockStore: blockStore,
                                                 readingStats: readingStats, localBooks: localBooks,
                                                 appState: appState)
            let data = try UserDataBackup.encode(backup)
            let url = FileManager.default.temporaryDirectory
                .appendingPathComponent(UserDataBackup.exportFileName())
            try data.write(to: url, options: .atomic)
            shareURL = url
            showShare = true
            setStatus("备份已生成，选择要保存到的位置")
        } catch {
            setError("导出失败：\(error.localizedDescription)")
        }
    }

    private func loadPickedFile(_ url: URL) {
        do {
            let data = try Data(contentsOf: url)
            let backup = try UserDataBackup.decode(data)
            pendingRestore = backup
            showRestoreConfirm = true
        } catch let e as BackupError {
            setError(e.localizedDescription)
        } catch {
            setError("读取备份文件失败：\(error.localizedDescription)")
        }
    }

    // MARK: - WebDAV

    private func saveWebDAVSettings() {
        WebDAVConfig.baseURLString = davURL
        WebDAVConfig.username = davUser
        WebDAVConfig.password = davPass
        setStatus("WebDAV 设置已保存")
    }

    private func uploadToWebDAV() async {
        saveWebDAVSettings()
        busy = true
        defer { busy = false }
        do {
            let backup = UserDataBackup.collect(library: library, history: history,
                                                 browseHistory: browseHistory, blockStore: blockStore,
                                                 readingStats: readingStats, localBooks: localBooks,
                                                 appState: appState)
            let data = try UserDataBackup.encode(backup)
            try await WebDAVClient.upload(data: data)
            setStatus("已备份到 WebDAV")
        } catch let e as BackupError {
            setError(e.localizedDescription)
        } catch {
            setError("备份失败：\(error.localizedDescription)")
        }
    }

    private func downloadFromWebDAV() async {
        saveWebDAVSettings()
        busy = true
        defer { busy = false }
        do {
            let data = try await WebDAVClient.download()
            let backup = try UserDataBackup.decode(data)
            pendingRestore = backup
            showRestoreConfirm = true
        } catch let e as BackupError {
            setError(e.localizedDescription)
        } catch {
            setError("恢复失败：\(error.localizedDescription)")
        }
    }

    // MARK: - restore

    private func applyBackup(_ b: UserBackupFile) {
        UserDataBackup.apply(b, library: library, history: history,
                             browseHistory: browseHistory, blockStore: blockStore,
                             readingStats: readingStats, localBooks: localBooks,
                             appState: appState)
        setStatus("已恢复备份，收藏、进度与设置已更新")
    }

    private func restoreSummary(_ b: UserBackupFile) -> String {
        let f = DateFormatter()
        f.dateStyle = .medium
        f.timeStyle = .short
        let when = b.createdAt > 0 ? f.string(from: Date(timeIntervalSince1970: b.createdAt)) : "未知时间"
        return "备份时间：\(when)\n收藏 \(b.favorites.count) 本 · 阅读进度 \(b.progress.count) 条 · 浏览历史 \(b.browseHistory.count) 条\n收藏取并集、进度取较新的一份，其余数据按备份覆盖。"
    }

    private func setStatus(_ s: String) {
        status = s
        statusIsError = false
    }

    private func setError(_ s: String) {
        status = s
        statusIsError = true
    }
}

// MARK: - share sheet (export)

private struct BackupShareSheet: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [url], applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}

// MARK: - document picker (import)

/// UIKit picker, asCopy: true — the same construction as the bookshelf
/// import. asCopy: false (in-place) silently never calls back on
/// self-signed installs, and the SwiftUI fileImporter never fires.
private struct BackupDocumentPicker: UIViewControllerRepresentable {
    let onPick: (URL?) -> Void

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [UTType.data], asCopy: true)
        picker.delegate = context.coordinator
        picker.allowsMultipleSelection = false
        return picker
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(onPick: onPick) }

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let onPick: (URL?) -> Void
        init(onPick: @escaping (URL?) -> Void) { self.onPick = onPick }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            onPick(urls.first)
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            onPick(nil)
        }
    }
}

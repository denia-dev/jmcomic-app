import SwiftUI
import UIKit
import UniformTypeIdentifiers
import ImageIO

// MARK: - local image loading (downsampled, file-backed)

enum LocalImageLoader {
    static func thumbnail(_ url: URL, maxPixel: Int) -> UIImage? {
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixel,
            kCGImageSourceCreateThumbnailWithTransform: true,
        ]
        guard let src = CGImageSourceCreateWithURL(url as CFURL, nil),
              let cg = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else {
            return UIImage(contentsOfFile: url.path)
        }
        return UIImage(cgImage: cg)
    }
}

private struct LocalThumbView: View {
    let url: URL?
    var maxPixel: Int = 480
    @State private var image: UIImage?
    var body: some View {
        Group {
            if let image {
                Image(uiImage: image).resizable().aspectRatio(contentMode: .fill)
            } else {
                Rectangle().fill(Color.secondary.opacity(0.15))
            }
        }
        .task(id: url?.path) {
            guard let url else { return }
            let loaded = await Task.detached(priority: .utility) {
                LocalImageLoader.thumbnail(url, maxPixel: maxPixel)
            }.value
            if let loaded { image = loaded }
        }
    }
}

// MARK: - bookshelf: the books on THIS device
//
// Two independent axes, both requested by the owner:
//  - source: 全部 / JM下载 / 本地导入 (segmented control)
//  - type:   全部 / 漫画 / 小说 (chips) — imports are auto-classified by
//    format at import time (CBZ/ZIP/PDF -> 漫画, EPUB/TXT -> 小说);
//    JM downloads are always 漫画.
// Cloud favorites deliberately stay on the profile tab.

private enum ShelfItem: Identifiable {
    case download(DownloadedRecord)
    case local(LocalBook)
    var id: String {
        switch self {
        case .download(let r): return "dl-" + r.albumId
        case .local(let b): return "local-" + b.id
        }
    }
    var title: String {
        switch self {
        case .download(let r): return r.title
        case .local(let b): return b.title
        }
    }
    var isNovel: Bool {
        switch self {
        case .download: return false
        case .local(let b): return b.kind == .novel
        }
    }
}

/// Scroll-linked shrink/fade for the 最近阅读 rail cells (iOS 17+;
/// older systems just get the plain rail).
private struct RailCellEffect: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 17.0, *) {
            content.scrollTransition { cell, phase in
                cell.scaleEffect(phase.isIdentity ? 1 : 0.9)
                    .opacity(phase.isIdentity ? 1 : 0.45)
            }
        } else {
            content
        }
    }
}

private struct TargetLayoutIfAvailable: ViewModifier {
    func body(content: Content) -> some View {
        if #available(iOS 17.0, *) {
            content.scrollTargetLayout()
        } else {
            content
        }
    }
}

/// UIKit document picker (delegate-based), presented as a sheet.
/// Replaces SwiftUI's `.fileImporter`, whose completion never fired on
/// the owner's device (builds 61/62/64: picked a file, tapped Open,
/// zero reaction — no status line, no result alert, no log entry, and
/// the LocalBooks folder stayed empty, so the chain died before
/// `importFiles` was ever called). `asCopy: true` makes the system hand
/// us a plain copy inside the app container, so the import chain no
/// longer depends on security-scoped URLs at all.
private struct DocumentPickerView: UIViewControllerRepresentable {
    var onPick: ([URL]) -> Void
    var onCancel: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(parent: self) }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: [UTType.data], asCopy: true)
        picker.allowsMultipleSelection = true
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let parent: DocumentPickerView
        init(parent: DocumentPickerView) { self.parent = parent }

        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            parent.onPick(urls)
        }

        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
            parent.onCancel()
        }
    }
}

struct BookshelfView: View {
    @EnvironmentObject var shelf: LocalBookStore
    @EnvironmentObject var downloads: DownloadManager
    @EnvironmentObject var library: LibraryStore
    @State private var presentedItem: ShelfItem?
    @State private var segment = 0        // 0 全部 1 下载 2 导入
    @State private var typeFilter = 0     // 0 全部 1 漫画 2 小说 (全部/导入 segments)
    @State private var dlCategory = "__all__"   // downloads segment: JM category filter
    @State private var showImporter = false
    @State private var note: String?
    @State private var pendingDelete: LocalBook?
    @State private var selecting = false
    @State private var selection: Set<String> = []
    @State private var showBatchConfirm = false

    private let cols = Array(repeating: GridItem(.flexible(), spacing: 12), count: 3)

    private var visibleLocals: [LocalBook] {
        shelf.books.filter { b in
            switch typeFilter {
            case 1: return b.kind != .novel
            case 2: return b.kind == .novel
            default: return true
            }
        }
    }

    private var visibleDownloads: [DownloadedRecord] {
        if segment == 1 {
            switch dlCategory {
            case "__all__": return downloads.store.records
            case "__none__": return downloads.store.records.filter { downloads.store.category(for: $0.albumId).isEmpty }
            default: return downloads.store.records.filter { downloads.store.category(for: $0.albumId) == dlCategory }
            }
        }
        return typeFilter == 2 ? [] : downloads.store.records
    }

    private var downloadCategories: [String] {
        Array(Set(downloads.store.records.map { downloads.store.category(for: $0.albumId) }.filter { !$0.isEmpty })).sorted()
    }

    private var hasUncategorizedDownloads: Bool {
        downloads.store.records.contains { downloads.store.category(for: $0.albumId).isEmpty }
    }

    private var allItems: [ShelfItem] {
        let d = visibleDownloads.map(ShelfItem.download)
        let l = visibleLocals.map(ShelfItem.local)
        switch segment {
        case 1: return d
        case 2: return l
        default:
            return (d + l).sorted { activity($0) > activity($1) }
        }
    }

    private func activity(_ item: ShelfItem) -> Double {
        switch item {
        case .download(let r): return r.date
        case .local(let b): return shelf.lastActivity(b)
        }
    }

    private func toggleSelection(_ item: ShelfItem) {
        if selection.contains(item.id) { selection.remove(item.id) }
        else { selection.insert(item.id) }
    }

    private var batchConfirmText: String {
        let sel = allItems.filter { selection.contains($0.id) }
        let locals = sel.filter { if case .local = $0 { return true } else { return false } }.count
        let dls = sel.count - locals
        if locals > 0 && dls > 0 {
            return "包含 \(locals) 本导入书（文件删除后无法恢复）和 \(dls) 本下载（可重新下载）。"
        } else if locals > 0 {
            return "\(locals) 本导入书的文件将被删除，无法恢复。"
        }
        return "\(dls) 本下载将被删除，可重新下载。"
    }

    private func performBatchDelete() {
        for item in allItems where selection.contains(item.id) {
            switch item {
            case .download(let r): downloads.store.delete(r)
            case .local(let b): shelf.delete(b)
            }
        }
        selection.removeAll()
        selecting = false
    }

    private var batchBar: some View {
        HStack(spacing: 14) {
            Button("全选") { selection = Set(allItems.map(\.id)) }
            Spacer()
            Text("已选 \(selection.count) 本")
                .font(.subheadline).foregroundColor(.secondary)
            Spacer()
            Button(role: .destructive) { showBatchConfirm = true } label: {
                Text("删除").fontWeight(.semibold)
            }
            .disabled(selection.isEmpty)
        }
        .padding(.horizontal, 20).padding(.vertical, 12)
        .glassSurface(Capsule())
        .padding(.horizontal, 16).padding(.bottom, 10)
        .shadow(color: .black.opacity(0.15), radius: 8, y: 3)
    }

    /// Runs the import for files chosen in the document picker. The
    /// result note is set after a short delay on purpose: presenting
    /// the alert in the same moment the picker sheet dismisses can get
    /// the presentation dropped on iOS 27.
    private func handlePickedFiles(_ urls: [URL]) {
        guard !urls.isEmpty else {
            shelf.noteImport("选择器返回：空结果")
            return
        }
        shelf.noteImport("选择器返回成功：\(urls.count) 个文件")
        Task {
            let r = await shelf.importFiles(urls)
            var parts: [String] = []
            if !r.added.isEmpty { parts.append("已导入 \(r.added.count) 本") }
            if !r.failed.isEmpty { parts.append("失败：\n\(r.failed.joined(separator: "\n"))") }
            try? await Task.sleep(nanoseconds: 350_000_000)
            note = parts.isEmpty ? "没有导入任何文件" : parts.joined(separator: "\n")
        }
    }

    /// 最近阅读 merges both sources for display only: JM online history
    /// (LibraryStore.progress) and 紳士 history (WnacgStore.history),
    /// most recent first. Storage stays separate per source.
    private enum RecentRead: Identifiable {
        case jm(albumId: String, entry: LibraryStore.ProgressEntry)
        case wnacg(WnacgHistoryEntry)
        var id: String {
            switch self {
            case .jm(let albumId, _): return "jm-" + albumId
            case .wnacg(let entry): return "wnacg-" + entry.aid
            }
        }
        var time: Double {
            switch self {
            case .jm(_, let entry): return entry.updatedAt
            case .wnacg(let entry): return entry.time
            }
        }
    }

    private var recentReads: [RecentRead] {
        _ = library.progressTick   // refresh after a reader closes
        let jm = library.progress.map { RecentRead.jm(albumId: $0.key, entry: $0.value) }
        let wnacg = WnacgStore.history().map { RecentRead.wnacg($0) }
        return (jm + wnacg)
            .sorted { $0.time > $1.time }
            .prefix(10).map { $0 }
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                controls
                if !shelf.lastImportStatus.isEmpty {
                    Text(shelf.lastImportStatus)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(.horizontal, 16)
                        .padding(.vertical, 4)
                }
                content
            }
            .navigationTitle("书架")
            // Shelf readers present full-screen like the online reader:
            // pushing them kept the tab bar on screen over the pages.
            .fullScreenCover(item: $presentedItem) { item in
                ShelfPresentedReader(showClose: needsCloseButton(item)) {
                    destination(for: item)
                }
            }
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    if selecting {
                        Button("完成") {
                            selecting = false
                            selection.removeAll()
                        }
                    } else {
                        HStack(spacing: 14) {
                            Button { selecting = true } label: {
                                Label("多选", systemImage: "checkmark.circle")
                            }
                            .disabled(allItems.isEmpty)
                            Button { showImporter = true } label: { Label("导入", systemImage: "plus") }
                        }
                    }
                }
            }
            .overlay {
                if shelf.isImporting {
                    ZStack {
                        Color.black.opacity(0.25).ignoresSafeArea()
                        VStack(spacing: 10) {
                            ProgressView()
                            Text("导入中…").font(.subheadline)
                        }
                        .padding(22)
                        .glassSurface(RoundedRectangle(cornerRadius: 16))
                    }
                }
            }
            .overlay(alignment: .bottom) {
                if selecting { batchBar }
            }
            .alert("删除所选书籍？", isPresented: $showBatchConfirm) {
                Button("取消", role: .cancel) { }
                Button("删除", role: .destructive) { performBatchDelete() }
            } message: {
                Text(batchConfirmText)
            }
            .onChange(of: segment) { _ in selection.removeAll() }
            .onChange(of: typeFilter) { _ in selection.removeAll() }
            .onChange(of: dlCategory) { _ in selection.removeAll() }
            .sheet(isPresented: $showImporter) {
                DocumentPickerView { urls in
                    handlePickedFiles(urls)
                } onCancel: {
                    shelf.noteImport("选择器已取消")
                }
            }
            .alert("导入结果", isPresented: Binding(get: { note != nil }, set: { if !$0 { note = nil } })) {
                Button("好", role: .cancel) { note = nil }
            } message: {
                Text(note ?? "")
            }
            .confirmationDialog(
                pendingDelete.map { "删除《\($0.title)》？" } ?? "",
                isPresented: Binding(get: { pendingDelete != nil }, set: { if !$0 { pendingDelete = nil } }),
                titleVisibility: .visible
            ) {
                Button("删除文件", role: .destructive) {
                    if let b = pendingDelete { shelf.delete(b) }
                    pendingDelete = nil
                }
                Button("取消", role: .cancel) { pendingDelete = nil }
            } message: {
                Text("导入的文件删除后无法恢复。")
            }
        }
    }

    private func chip(_ title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.subheadline)
                .fontWeight(selected ? .bold : .regular)
                .foregroundColor(selected ? .white : .primary)
                .padding(.horizontal, 13).padding(.vertical, 6)
                .background { if selected { Capsule().fill(accentPink) } }
                .glassSurface(Capsule(), interactive: true)
        }
        .buttonStyle(.plain)
    }

    private var controls: some View {
        VStack(spacing: 8) {
            Picker("来源", selection: $segment) {
                Text("全部").tag(0)
                Text("下载").tag(1)
                Text("导入").tag(2)
            }
            .pickerStyle(.segmented)
            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    if segment == 1 {
                        chip("全部", selected: dlCategory == "__all__") { dlCategory = "__all__" }
                        ForEach(downloadCategories, id: \.self) { cat in
                            chip(cat, selected: dlCategory == cat) { dlCategory = cat }
                        }
                        if hasUncategorizedDownloads {
                            chip("未分类", selected: dlCategory == "__none__") { dlCategory = "__none__" }
                        }
                    } else {
                        chip("全部", selected: typeFilter == 0) { typeFilter = 0 }
                        chip("漫画", selected: typeFilter == 1) { typeFilter = 1 }
                        chip("小说", selected: typeFilter == 2) { typeFilter = 2 }
                    }
                }
            }
        }
        .padding(.horizontal, 14).padding(.top, 6).padding(.bottom, 8)
    }

    @ViewBuilder
    private var content: some View {
        let items = allItems
        let reads = (segment == 0 && typeFilter == 0) ? recentReads : []
        if items.isEmpty && reads.isEmpty {
            VStack(spacing: 14) {
                Image(systemName: "books.vertical")
                    .font(.system(size: 44)).foregroundColor(.secondary)
                Text(emptyTitle).font(.headline)
                Text(emptyHint)
                    .font(.subheadline).foregroundColor(.secondary)
                    .multilineTextAlignment(.center)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    if !reads.isEmpty {
                        Text("最近阅读").font(.headline)
                            .padding(.horizontal, 16).padding(.top, 10).padding(.bottom, 8)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(alignment: .top, spacing: 12) {
                                ForEach(reads) { read in
                                    // Shelf taps land on the detail page
                                    // first; reading starts from there.
                                    NavigationLink {
                                        recentDetail(read)
                                    } label: {
                                        recentReadCell(read)
                                    }
                                    .buttonStyle(.plain)
                                    .modifier(RailCellEffect())
                                }
                            }
                            .padding(.horizontal, 16)
                            .modifier(TargetLayoutIfAvailable())
                        }
                        .padding(.bottom, 10)
                    }
                    if items.isEmpty {
                        VStack(spacing: 10) {
                            Image(systemName: "tray.and.arrow.down")
                                .font(.system(size: 26)).foregroundColor(accentPink)
                            Text("书架上还没有本地的书").font(.subheadline).fontWeight(.semibold)
                            Text("下载的漫画会出现在这里\n也可以导入自己的漫画和小说文件")
                                .font(.caption).foregroundColor(.secondary)
                                .multilineTextAlignment(.center)
                            Button { showImporter = true } label: {
                                Text("导入文件")
                                    .font(.subheadline).fontWeight(.semibold)
                                    .foregroundColor(.white)
                                    .padding(.horizontal, 18).padding(.vertical, 8)
                                    .background(Capsule().fill(accentPink))
                            }
                            .buttonStyle(.plain)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 22).padding(.horizontal, 18)
                        .glassSurface(RoundedRectangle(cornerRadius: 16))
                        .padding(.horizontal, 16).padding(.top, 24)
                    }
                    LazyVGrid(columns: cols, spacing: 18) {
                        ForEach(items) { item in
                            Group {
                                if selecting {
                                    Button { toggleSelection(item) } label: {
                                        cell(item)
                                    }
                                    .buttonStyle(.plain)
                                } else {
                                    Group {
                                        switch item {
                                        case .download(let r):
                                            // Downloaded books also land on
                                            // the detail page first; the
                                            // local copy reads from there.
                                            NavigationLink {
                                                downloadDetail(r)
                                            } label: {
                                                cell(item)
                                            }
                                        case .local:
                                            // Imported files have no online
                                            // detail page; open directly.
                                            Button { presentedItem = item } label: {
                                                cell(item)
                                            }
                                        }
                                    }
                                    .buttonStyle(.plain)
                                    .contextMenu {
                                        switch item {
                                        case .download(let r):
                                            Button(role: .destructive) {
                                                downloads.store.delete(r)
                                            } label: { Label("删除下载", systemImage: "trash") }
                                        case .local(let b):
                                            Button(role: .destructive) {
                                                pendingDelete = b
                                            } label: { Label("删除文件", systemImage: "trash") }
                                        }
                                    }
                                }
                            }
                            .overlay(alignment: .topTrailing) {
                                if selecting {
                                    ZStack {
                                        Circle().fill(Color.white).frame(width: 22, height: 22)
                                        Image(systemName: selection.contains(item.id)
                                              ? "checkmark.circle.fill" : "circle")
                                            .font(.system(size: 22))
                                            .foregroundColor(selection.contains(item.id)
                                                             ? accentPink : .gray)
                                    }
                                    .padding(6)
                                    .shadow(color: .black.opacity(0.25), radius: 3, y: 1)
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 14).padding(.top, 12).padding(.bottom, 16)
                }
            }
            .tabMinimizeOnScroll()
        }
    }

    private var emptyTitle: String {
        switch segment {
        case 1: return "还没有下载的书"
        case 2: return "还没有导入的书"
        default: return "书架还是空的"
        }
    }

    private var emptyHint: String {
        switch segment {
        case 1: return "在漫画详情页下载的书会出现在这里"
        case 2: return "点右上角导入自己的漫画或小说\n支持 CBZ / ZIP / PDF / EPUB / TXT"
        default: return "下载的书和导入的漫画、小说都会放在这里"
        }
    }

    /// PDF readers carry their own back button in the chrome overlay;
    /// the comic/novel readers relied on the navigation bar's.
    private func needsCloseButton(_ item: ShelfItem) -> Bool {
        switch item {
        case .download: return false
        case .local(let b): return b.kind != .pdf
        }
    }

    @ViewBuilder
    private func recentDetail(_ read: RecentRead) -> some View {
        switch read {
        case .jm(let albumId, _):
            DetailView(albumId: albumId)
        case .wnacg(let entry):
            WnacgDetailView(comic: entry.comic)
        }
    }

    @ViewBuilder
    private func downloadDetail(_ record: DownloadedRecord) -> some View {
        if record.isWnacg {
            let aid = record.albumId.hasPrefix("wnacg-")
                ? String(record.albumId.dropFirst("wnacg-".count))
                : record.albumId
            WnacgDetailView(comic: WnacgComic(aid: aid, title: record.title,
                                              cover: record.cover ?? "",
                                              pages: record.pages, date: ""))
        } else {
            DetailView(albumId: record.albumId)
        }
    }

    @ViewBuilder
    private func destination(for item: ShelfItem) -> some View {
        switch item {
        case .download(let r):
            LocalPdfView(url: r.fileURL, title: r.title, chapters: r.chapterMarks ?? [], record: r)
        case .local(let b):
            localDestination(b)
        }
    }

    @ViewBuilder
    private func localDestination(_ book: LocalBook) -> some View {
        switch book.kind {
        case .comic: LocalComicReaderView(book: book)
        case .pdf: LocalPdfView(url: shelf.fileURL(book, book.sourceName), title: book.title)
        case .novel: NovelReaderView(book: book)
        }
    }

    @ViewBuilder
    private func cell(_ item: ShelfItem) -> some View {
        switch item {
        case .download(let r): DownloadCell(record: r)
        case .local(let b): LocalBookCell(book: b)
        }
    }

    @ViewBuilder
    private func recentReadCell(_ read: RecentRead) -> some View {
        switch read {
        case .jm(let albumId, _):
            RemoteImage(path: ImagePipe.coverPath(albumId: albumId))
                .aspectRatio(3 / 4, contentMode: .fill)
                .frame(width: 96, height: 128)
                .clipped()
                .cornerRadius(10)
                .shadow(color: .black.opacity(0.18), radius: 5, y: 2)
        case .wnacg(let entry):
            WnacgCover(url: URL(string: entry.cover), cornerRadius: 10)
                .frame(width: 96, height: 128)
                .overlay(alignment: .topLeading) {
                    Text("紳士")
                        .font(.system(size: 9, weight: .bold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 5).padding(.vertical, 2)
                        .background(Capsule().fill(accentPink))
                        .padding(5)
                }
                .shadow(color: .black.opacity(0.18), radius: 5, y: 2)
        }
    }

    @ViewBuilder
    private func cover(_ item: ShelfItem) -> some View {
        switch item {
        case .download(let r):
            DownloadedCover(record: r)
        case .local(let b):
            if let rel = b.coverRel {
                LocalThumbView(url: shelf.fileURL(b, rel))
            } else {
                ZStack {
                    Rectangle().fill(LinearGradient(colors: [accentPink.opacity(0.75), accentBlue.opacity(0.75)],
                                                    startPoint: .topLeading, endPoint: .bottomTrailing))
                    Image(systemName: b.kind == .novel ? "text.book.closed" : "photo")
                        .foregroundColor(.white)
                }
            }
        }
    }
}

private struct DownloadCell: View {
    let record: DownloadedRecord
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            DownloadedCover(record: record)
                .aspectRatio(3 / 4, contentMode: .fit)
                .clipShape(RoundedRectangle(cornerRadius: 8))
            Text(record.title).font(.caption).fontWeight(.medium).lineLimit(2)
            Text(record.isWnacg ? "紳士下载 · \(record.pages) 页"
                 : record.chapters > 1 ? "下载 · \(record.chapters) 章" : "下载 · \(record.pages) 页")
                .font(.caption2).foregroundColor(.secondary).lineLimit(1)
        }
    }
}

private struct LocalBookCell: View {
    let book: LocalBook
    @EnvironmentObject var shelf: LocalBookStore

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ZStack(alignment: .topLeading) {
                if let rel = book.coverRel {
                    LocalThumbView(url: shelf.fileURL(book, rel))
                } else {
                    ZStack {
                        Rectangle().fill(LinearGradient(colors: [accentPink.opacity(0.75), accentBlue.opacity(0.75)],
                                                        startPoint: .topLeading, endPoint: .bottomTrailing))
                        VStack(spacing: 6) {
                            Image(systemName: book.kind == .novel ? "text.book.closed" : "photo")
                                .font(.system(size: 22)).foregroundColor(.white)
                            Text(book.title).font(.caption2).foregroundColor(.white)
                                .lineLimit(3).multilineTextAlignment(.center).padding(.horizontal, 6)
                        }
                    }
                }
                Text(formatBadge)
                    .font(.system(size: 9, weight: .bold))
                    .foregroundColor(.white)
                    .padding(.horizontal, 5).padding(.vertical, 2)
                    .background(Capsule().fill(Color.black.opacity(0.55)))
                    .padding(5)
            }
            .aspectRatio(3 / 4, contentMode: .fit)
            .clipShape(RoundedRectangle(cornerRadius: 8))
            Text(book.title).font(.caption).fontWeight(.medium).lineLimit(2)
            Text(subtitle).font(.caption2).foregroundColor(.secondary).lineLimit(1)
        }
    }

    private var formatBadge: String {
        let ext = (book.sourceName as NSString).pathExtension.uppercased()
        if !ext.isEmpty { return ext }
        switch book.kind {
        case .comic: return "CBZ"
        case .pdf: return "PDF"
        case .novel: return "TXT"
        }
    }

    private var subtitle: String {
        _ = shelf.progressTick   // refresh progress text when a reader closes
        switch book.kind {
        case .comic:
            let p = shelf.lastPage(book)
            return p > 0 ? "看到第 \(p + 1) / \(book.pageFiles.count) 页" : "漫画 · \(book.pageFiles.count) 页"
        case .pdf:
            return book.pageCount > 0 ? "PDF · \(book.pageCount) 页" : "PDF"
        case .novel:
            let c = shelf.lastChapter(book)
            return c > 0 ? "看到第 \(c + 1) / \(book.chapterTitles.count) 章" : "小说 · \(book.chapterTitles.count) 章"
        }
    }
}

// MARK: - local comic reader (vertical continuous scroll over extracted pages)

struct LocalComicReaderView: View {
    let book: LocalBook
    @EnvironmentObject var shelf: LocalBookStore
    @State private var current = 0
    @State private var restored = false

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 2) {
                    ForEach(Array(book.pageFiles.enumerated()), id: \.offset) { idx, name in
                        LocalPageView(url: shelf.fileURL(book, "pages/\(name)"))
                            .id(idx)
                            .onAppear {
                                current = idx
                                shelf.saveProgress(bookId: book.id, page: idx)
                                if !restored {
                                    restored = true
                                    let target = shelf.lastPage(book)
                                    if target > 0 { proxy.scrollTo(target, anchor: .top) }
                                }
                            }
                    }
                }
            }
            .overlay(alignment: .bottom) {
                if !book.pageFiles.isEmpty {
                    Text("\(current + 1) / \(book.pageFiles.count)")
                        .font(.caption).fontWeight(.medium)
                        .padding(.horizontal, 10).padding(.vertical, 5)
                        .glassSurface(Capsule())
                        .padding(.bottom, 10)
                }
            }
        }
        .background(Color.black)
        .navigationTitle(book.title)
        .navigationBarTitleDisplayMode(.inline)
        .hideTabBar()
        .onDisappear { shelf.noteReaderClosed() }
    }
}

/// Full-screen wrapper for shelf readers: its own navigation stack so
/// titles/toolbars keep working, plus a close button for the readers
/// that have no chrome of their own.
private struct ShelfPresentedReader<Content: View>: View {
    let showClose: Bool
    @ViewBuilder var content: Content
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            if showClose {
                content
                    .toolbar {
                        ToolbarItem(placement: .topBarLeading) {
                            Button { dismiss() } label: {
                                Image(systemName: "xmark")
                            }
                        }
                    }
            } else {
                content
            }
        }
    }
}

private struct LocalPageView: View {
    let url: URL
    @State private var image: UIImage?
    var body: some View {
        Group {
            if let image {
                Image(uiImage: image).resizable().aspectRatio(contentMode: .fit)
            } else {
                Rectangle().fill(Color(white: 0.12))
                    .aspectRatio(3 / 4, contentMode: .fit)
                    .overlay(ProgressView().tint(.gray))
            }
        }
        .frame(maxWidth: .infinity)
        .task(id: url.path) {
            let loaded = await Task.detached(priority: .userInitiated) {
                LocalImageLoader.thumbnail(url, maxPixel: 1600)
            }.value
            if let loaded { image = loaded }
        }
    }
}

// MARK: - novel reader (scroll / paged modes, build 68)

struct NovelReaderView: View {
    let book: LocalBook
    @EnvironmentObject var shelf: LocalBookStore
    @State private var chapters: [NovelChapter] = []
    // paged mode
    @State private var layouts: [NovelChapterLayout] = []
    @State private var pages: [(chapter: Int, page: Int)] = []
    @State private var chapterStarts: [Int] = []
    @State private var current = 0
    @State private var generation = 0
    @State private var rebuildTask: Task<Void, Never>?
    // scroll mode
    @State private var scrollChapter = 0
    @State private var jumpChapter: Int? = nil
    @State private var jumpNonce = 0
    @StateObject private var metrics = NovelScrollMetrics()
    @State private var showToc = false
    @State private var chromeHidden = false
    @AppStorage("jm.novelFontSize") private var fontSize: Double = 18
    @AppStorage("jm.novelMode") private var mode: String = "scroll"

    private var isPaged: Bool { mode == "paged" }
    private var curChapter: Int {
        isPaged ? (pages.indices.contains(current) ? pages[current].chapter : 0) : scrollChapter
    }
    private var curPageInChapter: Int { pages.indices.contains(current) ? pages[current].page : 0 }
    private var curChapterPages: Int {
        layouts.indices.contains(curChapter) ? layouts[curChapter].ranges.count : 0
    }
    private var indicatorText: String {
        if isPaged {
            return "第 \(curChapter + 1) 章 · \(curPageInChapter + 1)/\(max(1, curChapterPages)) 页"
        }
        return "第 \(curChapter + 1) / \(max(1, chapters.count)) 章"
    }

    var body: some View {
        Group {
            if isPaged { pagedBody } else { scrollBody }
        }
        .navigationTitle(book.title)
        .navigationBarTitleDisplayMode(.inline)
        .hideTabBar()
        .toolbar(chromeHidden ? .hidden : .visible, for: .navigationBar)
        .statusBarHidden(chromeHidden)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Button { showToc = true } label: { Label("目录", systemImage: "list.bullet") }
                    Divider()
                    Picker("阅读模式", selection: $mode) {
                        Text("上下滚动").tag("scroll")
                        Text("左右翻页").tag("paged")
                    }
                    Divider()
                    Button { fontSize = max(14, fontSize - 1) } label: { Label("减小字号", systemImage: "textformat.size.smaller") }
                    Button { fontSize = min(26, fontSize + 1) } label: { Label("增大字号", systemImage: "textformat.size.larger") }
                } label: {
                    Image(systemName: "textformat.size")
                }
            }
        }
        .sheet(isPresented: $showToc) { tocSheet }
        .onDisappear { shelf.noteReaderClosed() }
    }

    private func toggleChrome() {
        withAnimation(.easeInOut(duration: 0.22)) { chromeHidden.toggle() }
    }

    // MARK: paged mode (UIPageViewController, build 67)

    private var pagedBody: some View {
        GeometryReader { geo in
            let pageSize = CGSize(width: max(80, geo.size.width - 40),
                                  height: max(80, geo.size.height - 84))
            ZStack(alignment: .top) {
                if layouts.isEmpty {
                    ProgressView("加载中…")
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                } else {
                    NovelPageHost(layouts: layouts, pages: pages,
                                  generation: generation, current: $current,
                                  onCenterTap: { toggleChrome() })
                        .frame(width: pageSize.width, height: pageSize.height)
                        .padding(.top, 10)
                }
                VStack {
                    Spacer()
                    HStack {
                        Spacer()
                        if !pages.isEmpty {
                            NovelPageBadge(text: "\(current + 1) / \(pages.count)")
                        }
                    }
                }
                .padding(.trailing, 14)
                .padding(.bottom, 12)
            }
            .onAppear {
                if chapters.isEmpty { chapters = shelf.novelChapters(book) }
                scheduleRebuild(pageSize: pageSize)
            }
            .onChange(of: geo.size) { _ in scheduleRebuild(pageSize: pageSize) }
            .onChange(of: fontSize) { _ in scheduleRebuild(pageSize: pageSize) }
            .onChange(of: chapters.count) { _ in scheduleRebuild(pageSize: pageSize) }
        }
        .onChange(of: current) { _ in saveProgress() }
    }

    // MARK: scroll mode (continuous, whole book)

    private var scrollBody: some View {
        ScrollViewReader { proxy in
            ZStack(alignment: .bottomTrailing) {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(chapters.indices, id: \.self) { ci in
                            chapterSection(ci).id(ci)
                        }
                        Color.clear.frame(height: 48)
                    }
                    .padding(.horizontal, 20)
                    .padding(.top, 10)
                    .background {
                        ScrollViewTracker { off, total, vp in
                            metrics.offset = off
                            metrics.contentHeight = total
                            metrics.update(viewport: vp)
                        }
                    }
                }
                NovelScrollIndicator(metrics: metrics)
                    .padding(.trailing, 14)
                    .padding(.bottom, 12)
            }
            .onTapGesture { toggleChrome() }
            .onAppear {
                if chapters.isEmpty { chapters = shelf.novelChapters(book) }
                scrollChapter = min(shelf.lastChapter(book), max(0, chapters.count - 1))
                let target = scrollChapter
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) {
                    proxy.scrollTo(target, anchor: .top)
                }
            }
            .onChange(of: jumpNonce) { _ in
                if let t = jumpChapter { proxy.scrollTo(t, anchor: .top) }
            }
        }
    }

    private func chapterSection(_ ci: Int) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(chapters[ci].title)
                .font(.system(size: fontSize + 5, weight: .bold))
                .padding(.top, ci == 0 ? 4 : 26)
            ForEach(chapters[ci].contentBlocks.indices, id: \.self) { bi in
                blockView(chapters[ci].contentBlocks[bi])
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .onAppear {
            scrollChapter = ci
            shelf.saveProgress(bookId: book.id, chapter: ci)
        }
    }

    @ViewBuilder
    private func blockView(_ block: NovelBlock) -> some View {
        if block.kind == "image", let rel = block.file {
            NovelBlockImage(url: shelf.dir(of: book).appendingPathComponent(rel))
                .padding(.vertical, 6)
        } else if let text = block.text {
            VStack(alignment: .leading, spacing: fontSize * 0.3) {
                ForEach(Array(text.components(separatedBy: "\n").enumerated()), id: \.offset) { _, line in
                    let p = line.trimmingCharacters(in: .whitespaces)
                    if p.isEmpty {
                        Spacer().frame(height: fontSize * 0.4)
                    } else {
                        Text("　　" + p)
                            .font(.system(size: fontSize))
                            .lineSpacing(fontSize * 0.45)
                    }
                }
            }
        }
    }

    // MARK: shared chrome

    private var tocSheet: some View {
        NavigationStack {
            List(Array(chapters.enumerated()), id: \.offset) { i, ch in
                Button {
                    goChapter(i)
                    showToc = false
                } label: {
                    HStack {
                        Text(ch.title).lineLimit(1)
                        Spacer()
                        if i == curChapter { Image(systemName: "checkmark").foregroundColor(accentPink) }
                    }
                }
                .foregroundColor(.primary)
            }
            .navigationTitle("目录")
            .navigationBarTitleDisplayMode(.inline)
        }
        .presentationDetents([.medium, .large])
    }

    private func goChapter(_ ch: Int) {
        guard ch >= 0, ch < chapters.count else { return }
        if isPaged {
            guard chapterStarts.indices.contains(ch) else { return }
            current = chapterStarts[ch]
        } else {
            jumpChapter = ch
            jumpNonce += 1
        }
    }

    private func saveProgress() {
        guard pages.indices.contains(current) else { return }
        shelf.saveProgress(bookId: book.id, chapter: pages[current].chapter,
                           novelPage: pages[current].page)
    }

    /// (Re)paginates the whole book for the current page size and
    /// font size (paged mode). The reading position is preserved by
    /// character offset; the first build restores the saved
    /// chapter/page.
    private func scheduleRebuild(pageSize: CGSize) {
        let chs = chapters
        guard !chs.isEmpty else { return }
        let initial = layouts.isEmpty
        var targetChapter = shelf.lastChapter(book)
        var targetOffset: Int? = nil
        var targetPage = shelf.lastNovelPage(book)
        if !initial, pages.indices.contains(current) {
            targetChapter = pages[current].chapter
            let lay = layouts[targetChapter]
            let pic = pages[current].page
            if lay.ranges.indices.contains(pic) { targetOffset = lay.ranges[pic].location }
        }
        let dir = shelf.dir(of: book)
        let fs = CGFloat(fontSize)
        rebuildTask?.cancel()
        rebuildTask = Task {
            try? await Task.sleep(nanoseconds: 120_000_000)
            if Task.isCancelled { return }
            let built = await Task.detached(priority: .userInitiated) {
                NovelPager.buildAll(chapters: chs, bookDir: dir, fontSize: fs, pageSize: pageSize)
            }.value
            if Task.isCancelled { return }
            layouts = built.layouts
            pages = built.pages
            chapterStarts = built.chapterStarts
            let ch = min(max(targetChapter, 0), max(0, built.layouts.count - 1))
            var flat = built.chapterStarts.indices.contains(ch) ? built.chapterStarts[ch] : 0
            if built.layouts.indices.contains(ch) {
                let ranges = built.layouts[ch].ranges
                if let off = targetOffset,
                   let pi = ranges.firstIndex(where: { off < $0.location + $0.length }) {
                    flat += pi
                } else if !ranges.isEmpty {
                    flat += min(targetPage, ranges.count - 1)
                }
            }
            current = flat
            generation += 1
        }
    }
}

import SwiftUI
import PDFKit

/// In-app viewer for downloaded PDF files (system PDFKit, vertical
/// continuous scroll). Chrome mirrors the online reader: the system
/// navigation bar stays hidden, a glass overlay (back / title / page
/// count on top, page slider at the bottom) toggles on tap.
struct LocalPdfView: View {
    let url: URL
    let title: String
    var chapters: [DownloadedChapterMark] = []
    /// Set for downloaded books: reading progress is shared with the
    /// online reader (same chapter+page entry), so either side
    /// resumes where the other stopped. Nil for imported PDFs.
    var record: DownloadedRecord? = nil
    @EnvironmentObject var library: LibraryStore
    @Environment(\.dismiss) private var dismiss

    @State private var showChrome = true
    @State private var showBrightness = false
    @State private var showChapters = false
    @State private var currentPage = 0
    @State private var pageCount = 0
    @State private var sliderValue: Double = 0
    @State private var jumpTarget: Int?
    @State private var sliderEditing = false
    @State private var sliderEditEndedAt = Date.distantPast
    @State private var didRestore = false
    @State private var lastSavedPage = -1
    @State private var restoreGuardUntil = Date.distantPast
    @AppStorage("reader.mode") private var readerMode = "scroll"   // scroll | page
    @AppStorage("reader.brightness") private var readerBrightness = 1.0
    private var paged: Bool { readerMode == "page" }

    private var validChapters: [DownloadedChapterMark] {
        guard chapters.count > 1 else { return [] }
        if pageCount > 0 {
            let filtered = chapters.filter { $0.startPage >= 0 && $0.startPage < pageCount }
            return filtered.count > 1 ? filtered : []
        }
        return chapters
    }

    private var currentChapterIndex: Int? {
        guard !validChapters.isEmpty else { return nil }
        return validChapters.lastIndex { $0.startPage <= currentPage } ?? 0
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            PdfKitView(url: url,
                       paged: paged,
                       currentPage: $currentPage,
                       pageCount: $pageCount,
                       jumpTarget: $jumpTarget) {
                withAnimation(.easeInOut(duration: 0.2)) { showChrome.toggle() }
            }
            .ignoresSafeArea()
            if readerBrightness < 1 {
                Color.black.opacity((1 - readerBrightness) * 0.85)
                    .ignoresSafeArea().allowsHitTesting(false)
            }
            if showChrome { chromeOverlay }
        }
        .toolbar(.hidden, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        // Same as the online reader: page mode owns sideways drags,
        // so both back gestures stay off while paging horizontally.
        .restoreSwipeBack(enabled: !paged)
        .swipeAnywhereBack(enabled: !sliderEditing && !paged) {
            if Date().timeIntervalSince(sliderEditEndedAt) > 0.35 { dismiss() }
        }
        .sheet(isPresented: $showChapters) {
            let list = validChapters
            ReaderChapterSheet(
                title: "目录 · 共 \(list.count) 话",
                items: list.enumerated().map { idx, ch in
                    let start = ch.startPage + 1
                    let end: Int
                    if ch.pageCount > 0 {
                        end = pageCount > 0 ? min(ch.startPage + ch.pageCount, pageCount) : ch.startPage + ch.pageCount
                    } else if idx < list.count - 1 {
                        end = list[idx + 1].startPage
                    } else {
                        end = max(pageCount, start)
                    }
                    return ReaderChapterItem(id: ch.id, title: ch.title, subtitle: "第 \(start)-\(end) 页")
                },
                currentIndex: currentChapterIndex
            ) { idx in
                showChapters = false
                guard list.indices.contains(idx) else { return }
                let target = pageCount > 0
                    ? min(max(list[idx].startPage, 0), pageCount - 1)
                    : max(list[idx].startPage, 0)
                sliderValue = Double(target)
                jumpTarget = target
            }
        }
        .onChange(of: currentPage) { page in
            if !sliderEditing { sliderValue = Double(page) }
            saveProgress(page: page)
        }
        .onChange(of: pageCount) { count in
            guard count > 0, !didRestore else { return }
            didRestore = true
            if let start = resumePage(), start > 0 {
                // PDFView may briefly report page 0 before the jump
                // lands; don't let that overwrite the saved progress.
                restoreGuardUntil = Date().addingTimeInterval(1.5)
                currentPage = start
                sliderValue = Double(start)
                jumpTarget = start
            }
        }
        .onDisappear {
            saveProgress(page: currentPage)
            library.noteProgressChanged()
        }
        .onChange(of: showChrome) { if !$0 { showBrightness = false } }
    }

    /// Absolute PDF page to resume at, from the shared progress:
    /// wnacg history page, else the downloaded page if reading last
    /// happened here, else the online chapter+page mapped through
    /// the chapter marks (matched by chapter id, list position, or
    /// title, so older downloads without chapter ids still sync).
    private func resumePage() -> Int? {
        guard let record, pageCount > 0 else { return nil }
        if record.isWnacg {
            let aid = String(record.albumId.dropFirst("wnacg-".count))
            guard let page = WnacgStore.lastPage(aid: aid) else { return nil }
            return min(max(page - 1, 0), pageCount - 1)
        }
        guard let prog = library.progressFor(albumId: record.albumId) else { return nil }
        if let pdfPage = prog.pdfPage {
            return min(max(pdfPage, 0), pageCount - 1)
        }
        let marks = chapters.filter { $0.startPage >= 0 && $0.startPage < pageCount }
        if let idx = marks.firstIndex(where: { $0.chapterId != nil && $0.chapterId == prog.chapterId })
            ?? prog.chapterIndex.flatMap({ marks.indices.contains($0) ? $0 : nil })
            ?? marks.firstIndex(where: { $0.title == prog.chapterName }) {
            let mark = marks[idx]
            let within = min(max(prog.page, 0), max(mark.pageCount - 1, 0))
            return min(mark.startPage + within, pageCount - 1)
        }
        // Single-chapter book without marks: online page is absolute.
        if record.chapters <= 1 {
            return min(max(prog.page, 0), pageCount - 1)
        }
        return nil
    }

    private func saveProgress(page: Int) {
        guard let record, didRestore, pageCount > 0, page != lastSavedPage else { return }
        if page == 0, Date() < restoreGuardUntil { return }
        lastSavedPage = page
        if record.isWnacg {
            let aid = String(record.albumId.dropFirst("wnacg-".count))
            WnacgStore.record(comic: WnacgComic(aid: aid, title: record.title,
                                                cover: record.cover ?? "",
                                                pages: record.pages, date: ""),
                              page: page + 1)
            return
        }
        let marks = chapters.filter { $0.startPage >= 0 && $0.startPage < pageCount }
        if let idx = marks.lastIndex(where: { $0.startPage <= page }) {
            let mark = marks[idx]
            let existing = library.progressFor(albumId: record.albumId)
            // Older downloads carry no chapter id: keep the online one
            // when it points at this same chapter, so online resume
            // stays exact; position+title still sync the rest.
            let chapterId = mark.chapterId
                ?? ((existing?.chapterIndex == idx || existing?.chapterName == mark.title)
                    ? (existing?.chapterId ?? "") : "")
            library.saveProgress(albumId: record.albumId, chapterId: chapterId,
                                 chapterName: mark.title, page: page - mark.startPage,
                                 albumName: record.title, chapterIndex: idx, pdfPage: page)
        } else if record.chapters <= 1 {
            let existing = library.progressFor(albumId: record.albumId)
            library.saveProgress(albumId: record.albumId,
                                 chapterId: existing?.chapterId ?? record.albumId,
                                 chapterName: existing?.chapterName ?? record.title,
                                 page: page, albumName: record.title,
                                 chapterIndex: 0, pdfPage: page)
        } else {
            // Multi-chapter download from before chapter marks existed:
            // remember the downloaded page; chapter sync needs a
            // re-download to learn the boundaries.
            let existing = library.progressFor(albumId: record.albumId)
            library.saveProgress(albumId: record.albumId,
                                 chapterId: existing?.chapterId ?? "",
                                 chapterName: existing?.chapterName ?? record.title,
                                 page: existing?.page ?? 0, albumName: record.title,
                                 chapterIndex: existing?.chapterIndex, pdfPage: page)
        }
    }

    private var chromeOverlay: some View {
        VStack {
            HStack(spacing: 10) {
                Button { dismiss() } label: {
                    Image(systemName: "chevron.left").font(.headline)
                        .padding(9).glassSurface(Circle(), interactive: true)
                }
                VStack(alignment: .leading, spacing: 1) {
                    Text(title)
                        .font(.subheadline).lineLimit(1)
                    if let idx = currentChapterIndex, validChapters.indices.contains(idx) {
                        Text(validChapters[idx].title)
                            .font(.caption2).foregroundColor(.white.opacity(0.7)).lineLimit(1)
                    }
                }
                .padding(.horizontal, 10).padding(.vertical, 6)
                .glassSurface(RoundedRectangle(cornerRadius: 10))
                Spacer()
                if validChapters.count > 1 {
                    Button { showChapters = true } label: {
                        Image(systemName: "list.bullet")
                            .font(.subheadline)
                            .padding(9)
                            .glassSurface(Circle(), interactive: true)
                    }
                }
                Button { withAnimation(.easeInOut(duration: 0.2)) { showBrightness.toggle() } } label: {
                    Image(systemName: "sun.max")
                        .font(.subheadline)
                        .padding(9)
                        .glassSurface(Circle(), interactive: true)
                }
                Menu {
                    Button(paged ? "上下卷轴" : "✓ 上下卷轴") { readerMode = "scroll" }
                    Button(paged ? "✓ 横向翻页" : "横向翻页") { readerMode = "page" }
                } label: {
                    Image(systemName: "rectangle.split.2x1")
                        .font(.subheadline)
                        .padding(9)
                        .glassSurface(Circle(), interactive: true)
                }
                Text(pageCount == 0 ? "" : "\(currentPage + 1) / \(pageCount)")
                    .font(.caption)
                    .padding(.horizontal, 10).padding(.vertical, 6)
                    .glassSurface(RoundedRectangle(cornerRadius: 10))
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
            if pageCount > 0 {
                HStack(spacing: 10) {
                    Text("\(currentPage + 1) / \(pageCount)")
                        .font(.footnote).foregroundColor(accentPink)
                        .fixedSize()
                    Slider(value: $sliderValue,
                           in: 0...Double(max(pageCount - 1, 1)), step: 1) { editing in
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
}

private struct PdfKitView: UIViewRepresentable {
    let url: URL
    var paged: Bool
    @Binding var currentPage: Int
    @Binding var pageCount: Int
    @Binding var jumpTarget: Int?
    var onTap: () -> Void

    func makeCoordinator() -> Coordinator { Coordinator(parent: self) }

    func makeUIView(context: Context) -> PDFView {
        let view = PDFView()
        view.autoScales = true
        view.displayMode = paged ? .singlePage : .singlePageContinuous
        view.displayDirection = paged ? .horizontal : .vertical
        context.coordinator.lastPaged = paged
        view.backgroundColor = .black
        view.document = PDFDocument(url: url)
        let count = view.document?.pageCount ?? 0
        DispatchQueue.main.async { pageCount = count }

        let tap = UITapGestureRecognizer(target: context.coordinator,
                                         action: #selector(Coordinator.handleTap(_:)))
        // Don't steal touches from PDFView's own scroll/zoom gestures;
        // the tap only toggles the chrome overlay.
        tap.cancelsTouchesInView = false
        tap.delegate = context.coordinator
        view.addGestureRecognizer(tap)

        NotificationCenter.default.addObserver(
            context.coordinator,
            selector: #selector(Coordinator.pageChanged(_:)),
            name: .PDFViewPageChanged, object: view)
        return view
    }

    func updateUIView(_ uiView: PDFView, context: Context) {
        context.coordinator.parent = self
        if context.coordinator.lastPaged != paged {
            context.coordinator.lastPaged = paged
            let page = uiView.currentPage
            uiView.displayMode = paged ? .singlePage : .singlePageContinuous
            uiView.displayDirection = paged ? .horizontal : .vertical
            if let page { uiView.go(to: page) }
        }
        if let target = jumpTarget,
           let document = uiView.document,
           target >= 0, target < document.pageCount,
           let page = document.page(at: target) {
            uiView.go(to: page)
            DispatchQueue.main.async { jumpTarget = nil }
        }
    }

    static func dismantleUIView(_ uiView: PDFView, coordinator: Coordinator) {
        NotificationCenter.default.removeObserver(coordinator)
    }

    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        var parent: PdfKitView
        var lastPaged = false

        init(parent: PdfKitView) { self.parent = parent }

        @objc func handleTap(_ sender: UITapGestureRecognizer) {
            // Scroll mode: only the center area toggles chrome, taps
            // elsewhere were too easy to trigger by accident.
            if !parent.paged, let view = sender.view {
                let p = sender.location(in: view)
                let x = p.x / max(view.bounds.width, 1)
                let y = p.y / max(view.bounds.height, 1)
                guard (0.3...0.7).contains(x),
                      (1.0 / 3.0...2.0 / 3.0).contains(y) else { return }
            }
            parent.onTap()
        }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                               shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool {
            true
        }

        @objc func pageChanged(_ note: Notification) {
            guard let view = note.object as? PDFView,
                  let document = view.document,
                  let page = view.currentPage else { return }
            let index = document.index(for: page)
            if index != parent.currentPage {
                DispatchQueue.main.async { self.parent.currentPage = index }
            }
        }
    }
}

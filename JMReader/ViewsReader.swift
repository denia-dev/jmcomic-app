import SwiftUI

struct ReaderRoute: Hashable, Identifiable {
    var albumId: String
    var albumName: String
    var chapters: [ChapterRef]
    var startChapterId: String
    var startPage: Int
    var id: String { albumId + "|" + startChapterId + "|" + String(startPage) }
}

struct ReaderView: View {
    let route: ReaderRoute
    @EnvironmentObject var library: LibraryStore
    @EnvironmentObject var appState: AppState
    @EnvironmentObject var readingStats: ReadingStatsStore
    @Environment(\.dismiss) private var dismiss

    @State private var chapterId: String = ""
    @State private var chapterName: String = ""
    @State private var pages: [String] = []
    @State private var seriesFromAPI: [ChapterRef] = []
    @State private var currentPage: Int = 0
    @State private var showChrome = true
    @State private var showBrightness = false
    @State private var showChapters = false
    @State private var loading = true
    @State private var loadFailed = false
    @State private var jumpTarget: Int?
    @State private var sliderValue: Double = 0
    /// Slider interaction state: swipeAnywhereBack is a simultaneous
    /// gesture, so a long rightward slider drag also reads as a back
    /// swipe and pops the reader. While the slider is being dragged —
    /// and for a beat after it ends, to cover callback ordering — the
    /// back gesture is suppressed.
    @State private var sliderEditing = false
    @State private var sliderEditEndedAt = Date.distantPast
    @State private var didInit = false
    @State private var displayIndex: Int = 0
    /// Page being restored on chapter open. While set, the first pages
    /// appearing at the top of the scroll view must not overwrite the
    /// saved progress with page 0 before the jump to this page lands.
    @State private var restoreTarget: Int?
    @State private var restoreChapterId: String = ""
    /// Scroll mode pull-to-next-chapter transition: the live overscroll
    /// distance driving the next chapter's preview strip, the cover /
    /// reveal flags for the release transition, the chapter being
    /// transitioned to, its preloaded first-page preview, and the
    /// instant scroll-reset counter.
    @State private var pullOver: CGFloat = 0
    @State private var coverFull = false
    @State private var coverHidden = false
    @State private var transitioning = false
    @State private var transitionTargetId: String?
    @State private var nextPreview: UIImage?
    @State private var resetNonce = 0
    /// Chapters fetched ahead of time (the next-chapter preload fills this),
    /// so stepping to the next chapter doesn't wait on the network.
    @State private var chapterCache: [String: ChapterData] = [:]
    @State private var preloadTask: Task<Void, Never>?
    @AppStorage("reader.mode") private var readerMode = "scroll"   // scroll | page
    @AppStorage("reader.rtl") private var readerRTL = false
    /// In-reader brightness (0.15...1): a black overlay dims the page
    /// only, system brightness untouched.
    @AppStorage("reader.brightness") private var readerBrightness = 1.0

    private var paged: Bool { readerMode == "page" }

    private var chapters: [ChapterRef] {
        !route.chapters.isEmpty ? route.chapters : seriesFromAPI
    }
    private var chapterIndex: Int? { chapters.firstIndex { $0.id == chapterId } }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            content
            if readerBrightness < 1 {
                Color.black.opacity((1 - readerBrightness) * 0.85)
                    .ignoresSafeArea().allowsHitTesting(false)
            }
            if showChrome { chromeOverlay }
            if pullOver > 0 || coverFull { pullOverlay }
            if loading { ProgressView().tint(.white) }
        }
        .toolbar(.hidden, for: .navigationBar)
        // Horizontal paging owns sideways drags: both the edge pop
        // gesture and swipe-anywhere-back stay off in page mode, or
        // turning back a page pops the reader instead.
        .restoreSwipeBack(enabled: !paged)
        .swipeAnywhereBack(enabled: !sliderEditing && !paged) {
            if Date().timeIntervalSince(sliderEditEndedAt) > 0.35 { dismiss() }
        }
        .sheet(isPresented: $showChapters) {
            ReaderChapterSheet(
                title: "目录 · 共 \(chapters.count) 话",
                items: chapters.map { ReaderChapterItem(id: $0.id, title: $0.name, subtitle: nil) },
                currentIndex: chapterIndex
            ) { idx in
                showChapters = false
                if chapters.indices.contains(idx) {
                    selectChapter(chapters[idx])
                }
            }
        }
        .onChange(of: readerRTL) { _ in
            if paged { displayIndex = displayIndex(forLogical: currentPage) }
        }
        .onChange(of: readerMode) { _ in
            if paged { displayIndex = displayIndex(forLogical: currentPage) }
        }
        .onChange(of: currentPage) { newPage in
            // Reading stats: count pages as they are actually reached, in
            // both scroll and paged modes (both funnel through currentPage).
            readingStats.recordPage(episodeId: chapterId, pageIndex: newPage, chapterPages: pages.count)
        }
        .onChange(of: chapterId) { _ in pullOver = 0 }
        .onChange(of: showChrome) { if !$0 { showBrightness = false } }
        .task(id: chapterId) { await loadNextPreview() }
                        .task {
            if !didInit {
                didInit = true
                await openChapter(id: route.startChapterId, page: route.startPage)
            }
        }
        .task {
            // Reading-time statistics: accrue 10 s at a time while the
            // reader is on screen; the task dies with the view.
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 10_000_000_000)
                if Task.isCancelled { break }
                readingStats.addSeconds(10)
            }
        }
        .onDisappear {
            preloadTask?.cancel()
            // Final progress save (per-page saves are silent now), then one
            // refresh signal so the detail view's resume label is current.
            saveProgress()
            library.noteProgressChanged()
            // Stats were recorded silently while reading; publish them now
            // that the reader is gone (publishing mid-push popped it back).
            readingStats.flushPublishes()
        }
    }

    private var content: some View {
        ScrollViewReader { proxy in
            Group {
                if paged {
                    pagedContent
                } else {
                    scrollContent
                }
            }
            .onChange(of: jumpTarget) { target in
                if let target {
                    if target != restoreTarget {
                        // A manual slider jump supersedes the restore.
                        restoreTarget = nil
                        currentPage = target
                    }
                    if paged {
                        displayIndex = displayIndex(forLogical: target)
                    } else {
                        withAnimation { proxy.scrollTo(target, anchor: .top) }
                    }
                    jumpTarget = nil
                }
            }
            .onChange(of: resetNonce) { _ in
                // Chapter switches land on the first page instantly; the
                // animated jumpTarget path stays for slider scrubs.
                proxy.scrollTo(0, anchor: .top)
            }
        }
    }

    private var scrollContent: some View {
        GeometryReader { geo in
        ScrollView {
            LazyVStack(spacing: 0) {
                ForEach(Array(pages.enumerated()), id: \.offset) { idx, file in
                    ReaderPageView(chapterId: chapterId, file: file)
                        .id(idx)
                        .onAppear {
                            if let target = restoreTarget, restoreChapterId == chapterId {
                                // Restoring: only the target page landing
                                // ends the restore. Pages appearing at
                                // the top before the jump are not where
                                // the user is reading.
                                guard idx == target else {
                                    prefetch(after: idx)
                                    return
                                }
                                restoreTarget = nil
                            }
                            currentPage = idx
                            sliderValue = Double(idx)
                            saveProgress()
                            prefetch(after: idx)
                        }
                }
                if loadFailed {
                    Text("这一话加载失败，下拉或重进试试").foregroundColor(.gray)
                        .padding(.vertical, 60)
                } else if !pages.isEmpty {
                    Text("— 本话完 —")
                        .foregroundColor(.gray).font(.footnote)
                        .padding(.vertical, 34)
                }
            }
            .background {
                ScrollViewTracker(onDragging: { dragging in
                    handleDragState(dragging)
                }) { off, total, vp in
                    handleScrollOffset(off, total: total, viewport: vp)
                }
            }
        }
        .simultaneousGesture(SpatialTapGesture(coordinateSpace: .local).onEnded { value in
            // Only the center area toggles chrome; taps elsewhere in
            // scroll mode were too easy to trigger by accident.
            let x = value.location.x / max(geo.size.width, 1)
            let y = value.location.y / max(geo.size.height, 1)
            guard (0.3...0.7).contains(x), (1.0 / 3.0...2.0 / 3.0).contains(y) else { return }
            withAnimation(.easeInOut(duration: 0.2)) { showChrome.toggle() }
        })
        }
    }

    // MARK: - paged (horizontal) mode

    private func displayIndex(forLogical page: Int) -> Int {
        readerRTL ? max(pages.count - 1 - page, 0) : page
    }
    private func logicalPage(forDisplay idx: Int) -> Int {
        readerRTL ? max(pages.count - 1 - idx, 0) : idx
    }

    private var pagedContent: some View {
        TabView(selection: $displayIndex) {
            ForEach(pages.indices, id: \.self) { dIdx in
                let logical = logicalPage(forDisplay: dIdx)
                ZStack {
                    ReaderPageView(chapterId: chapterId, file: pages[logical])
                    HStack(spacing: 0) {
                        tapZone { stepPage(displayDelta: readerRTL ? 1 : -1) }
                        tapZone {
                            withAnimation(.easeInOut(duration: 0.2)) { showChrome.toggle() }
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
            if logical != currentPage {
                // A real page turn ends any pending restore.
                restoreTarget = nil
                currentPage = logical
                sliderValue = Double(logical)
                saveProgress()
                prefetch(after: logical)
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
        guard pages.indices.contains(next) else { return }
        withAnimation { displayIndex = next }
    }

    private var chromeOverlay: some View {
        VStack {
            HStack(spacing: 10) {
                Button { dismiss() } label: {
                    Image(systemName: "chevron.left").font(.headline)
                        .padding(9).glassSurface(Circle(), interactive: true)
                }
                Text(chapterName.isEmpty ? route.albumName : chapterName)
                    .font(.subheadline).lineLimit(1)
                    .padding(.horizontal, 10).padding(.vertical, 6)
                    .glassSurface(RoundedRectangle(cornerRadius: 10))
                Spacer()
                if chapters.count > 1 {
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
                    if paged {
                        Divider()
                        Button(readerRTL ? "从左往右" : "✓ 从左往右") { readerRTL = false }
                        Button(readerRTL ? "✓ 从右往左" : "从右往左") { readerRTL = true }
                    }
                } label: {
                    Image(systemName: "rectangle.split.2x1")
                        .font(.subheadline)
                        .padding(9)
                        .glassSurface(Circle(), interactive: true)
                }
                Text(pages.isEmpty ? "" : "\(currentPage + 1) / \(pages.count)")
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
            // Single slim row, about as tall as the round chrome buttons:
            // prev / page count / slider / next (user-approved mock, 2026-11-03).
            HStack(spacing: 10) {
                Button("‹ 上一话") { stepChapter(-1) }
                    .disabled(chapterIndex == nil || chapterIndex == 0)
                if !pages.isEmpty {
                    Text("\(currentPage + 1) / \(pages.count)")
                        .font(.footnote).foregroundColor(accentPink)
                        .fixedSize()
                    Slider(value: $sliderValue, in: 0...Double(max(pages.count - 1, 1)), step: 1) { editing in
                        sliderEditing = editing
                        if !editing {
                            sliderEditEndedAt = Date()
                            jumpTarget = Int(sliderValue)
                        }
                    }
                    .tint(accentPink)
                }
                Button("下一话 ›") { stepChapter(1) }
                    .disabled(chapterIndex == nil || chapterIndex == chapters.count - 1)
            }
            .font(.subheadline).foregroundColor(.white)
            .padding(.horizontal, 16).padding(.vertical, 10)
            .glassSurface(RoundedRectangle(cornerRadius: 30))
            .padding(.horizontal, 10).padding(.bottom, 8)
        }
        .transition(.opacity)
    }

    // MARK: - actions

    private func openChapter(id: String, page: Int) async {
        if let cached = chapterCache[id] {
            applyChapter(cached, id: id, page: page)
            return
        }
        loading = true
        loadFailed = false
        do {
            let ch = try await JMClient.shared.chapter(id: id)
            chapterCache[id] = ch
            applyChapter(ch, id: id, page: page)
        } catch {
            loading = false
            loadFailed = true
        }
    }

    private func applyChapter(_ ch: ChapterData, id: String, page: Int) {
        chapterId = id
        chapterName = ch.name
        pages = ch.images
        if !ch.series.isEmpty { seriesFromAPI = ch.series }
        let restorePage = (page > 0 && page < ch.images.count) ? page : nil
        restoreTarget = restorePage
        restoreChapterId = id
        currentPage = restorePage ?? 0
        sliderValue = Double(restorePage ?? 0)
        displayIndex = displayIndex(forLogical: restorePage ?? 0)
        loading = false
        loadFailed = false
        readingStats.recordChapter(albumId: route.albumId, episodeId: id)
        readingStats.recordPage(episodeId: id, pageIndex: page, chapterPages: ch.images.count)
        if let restorePage {
            // give layout a beat, then jump
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) {
                guard chapterId == id, restoreTarget == restorePage else { return }
                currentPage = restorePage
                sliderValue = Double(restorePage)
                jumpTarget = restorePage
            }
            // If the jump never lands (layout hiccup), end the restore
            // keeping the restored page as the saved progress instead
            // of letting the top pages overwrite it with page 0.
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) {
                guard chapterId == id, restoreTarget == restorePage else { return }
                restoreTarget = nil
                currentPage = restorePage
                sliderValue = Double(restorePage)
                saveProgress()
            }
        }
        if !ch.images.isEmpty { prefetch(after: -1) }
        preloadNextChapter()
    }

    /// Fetch the next chapter's data and warm the image cache for its first
    /// pages while the user reads the current one, so "下一话" opens
    /// instantly. Only the first pages, loaded one at a time: warming the
    /// whole chapter at once flooded the network and the image cache and
    /// made the current chapter stutter (v2.18 build 40; throttled in 41).
    private func preloadNextChapter() {
        guard let idx = chapterIndex else { return }
        let nextIdx = idx + 1
        guard chapters.indices.contains(nextIdx) else { return }
        let nextId = chapters[nextIdx].id
        guard chapterCache[nextId] == nil else { return }
        preloadTask?.cancel()
        preloadTask = Task {
            guard let ch = try? await JMClient.shared.chapter(id: nextId) else { return }
            chapterCache[nextId] = ch
            for file in ch.images.prefix(6) {
                if Task.isCancelled { return }
                let stem = (file as NSString).deletingPathExtension
                _ = await ImagePipe.shared.load(path: ImagePipe.pagePath(chapterId: nextId, file: file),
                                                scrambleNum: ImagePipe.splitNum(chapterId: nextId, stem: stem))
            }
        }
    }

    private func selectChapter(_ target: ChapterRef) {
        guard target.id != chapterId else { return }
        Task {
            await openChapter(id: target.id, page: 0)
            resetNonce += 1
        }
    }

    private func stepChapter(_ delta: Int) {
        guard let idx = chapterIndex else { return }
        let next = idx + delta
        guard chapters.indices.contains(next) else { return }
        selectChapter(chapters[next])
    }

    private var hasNextChapter: Bool {
        guard let idx = chapterIndex else { return false }
        return idx < chapters.count - 1
    }

    private var nextChapterRef: ChapterRef? {
        guard let idx = chapterIndex, chapters.indices.contains(idx + 1) else { return nil }
        return chapters[idx + 1]
    }

    /// The pull-transition overlay: the next chapter's first page rises
    /// from the bottom edge in step with the overscroll pull; on a
    /// committed release it expands to cover the screen, the chapter
    /// swaps underneath, and the cover crossfades away — the overlay's
    /// page and the new chapter's first page are the same image in the
    /// same layout, so the reveal is seamless.
    private var pullOverlay: some View {
        GeometryReader { geo in
            let h = coverFull ? geo.size.height : min(pullOver, 340)
            ZStack(alignment: .top) {
                Color.black
                if let nextPreview {
                    Image(uiImage: nextPreview)
                        .resizable()
                        .aspectRatio(contentMode: .fit)
                        .frame(width: geo.size.width, alignment: .top)
                }
                if let next = nextChapterRef, h > 60 || coverFull {
                    Text("下一话 · \(next.name)")
                        .font(.footnote).foregroundColor(.white)
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .glassSurface(RoundedRectangle(cornerRadius: 10))
                        .padding(.top, coverFull ? 54 : 10)
                }
                if coverFull, let target = transitionTargetId, chapterId != target {
                    ProgressView().tint(.white)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            }
            .frame(width: geo.size.width, height: h)
            .clipped()
            .opacity(coverHidden ? 0 : 1)
            .offset(y: geo.size.height - h)
        }
        .ignoresSafeArea()
        .allowsHitTesting(false)
    }

    /// Loads the next chapter's first page as the pull preview. Waits
    /// for the next-chapter preload to land the chapter data in
    /// chapterCache instead of fetching it a second time; the image
    /// itself comes through ImagePipe, which the preload also warms.
    private func loadNextPreview() async {
        nextPreview = nil
        guard let next = nextChapterRef else { return }
        var data = chapterCache[next.id]
        for _ in 0..<40 where data == nil {
            try? await Task.sleep(nanoseconds: 300_000_000)
            if Task.isCancelled { return }
            data = chapterCache[next.id]
        }
        guard let data, let file = data.images.first else { return }
        let stem = (file as NSString).deletingPathExtension
        nextPreview = await ImagePipe.shared.load(
            path: ImagePipe.pagePath(chapterId: next.id, file: file),
            scrambleNum: ImagePipe.splitNum(chapterId: next.id, stem: stem))
    }

    /// Scroll mode: publish the live overscroll distance so the pull
    /// overlay follows the finger. Quantized — the tracker reports
    /// every offset tick, and only visible changes should re-render.
    /// Short chapters (content barely taller than the viewport) are
    /// excluded so a pull can't start on a chapter that doesn't scroll.
    private func handleScrollOffset(_ off: CGFloat, total: CGFloat, viewport: CGFloat) {
        guard !transitioning else { return }
        guard !paged, !pages.isEmpty, viewport > 0, total > viewport + 50, hasNextChapter else {
            if pullOver != 0 { pullOver = 0 }
            return
        }
        let over = off - (total - viewport)
        let v = over > 0 ? over : 0
        if abs(v - pullOver) >= 2 || (v == 0) != (pullOver == 0) { pullOver = v }
    }

    /// On release past the pull threshold, run the cover transition:
    /// the preview expands to full screen, the chapter swaps underneath
    /// (invisible), then the cover crossfades away onto the new
    /// chapter's first page. Below the threshold nothing happens — the
    /// rubber band pulls the preview back down on its own.
    private func handleDragState(_ dragging: Bool) {
        guard !dragging, !paged, !transitioning, pullOver >= 70,
              let target = nextChapterRef else { return }
        transitioning = true
        transitionTargetId = target.id
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        withAnimation(.easeOut(duration: 0.22)) { coverFull = true }
        Task {
            try? await Task.sleep(nanoseconds: 230_000_000)
            await openChapter(id: target.id, page: 0)
            resetNonce += 1
            withAnimation(.easeInOut(duration: 0.25)) { coverHidden = true }
            try? await Task.sleep(nanoseconds: 260_000_000)
            coverFull = false
            coverHidden = false
            transitionTargetId = nil
            transitioning = false
            pullOver = 0
        }
    }

    private func saveProgress() {
        guard !chapterId.isEmpty else { return }
        // Closing the reader mid-restore keeps the restored page.
        let page = (restoreChapterId == chapterId ? restoreTarget : nil) ?? currentPage
        library.saveProgress(albumId: route.albumId, chapterId: chapterId,
                             chapterName: chapterName, page: page,
                             albumName: route.albumName, chapterIndex: chapterIndex)
    }

    private func prefetch(after idx: Int) {
        for j in (idx + 1)...(idx + 3) {
            guard pages.indices.contains(j) else { return }
            let file = pages[j]
            let stem = (file as NSString).deletingPathExtension
            ImagePipe.shared.preload(path: ImagePipe.pagePath(chapterId: chapterId, file: file),
                                     scrambleNum: ImagePipe.splitNum(chapterId: chapterId, stem: stem))
        }
    }
}

private struct ReaderPageView: View {
    let chapterId: String
    let file: String
    @State private var image: UIImage?
    @State private var failed = false
    @State private var retryNonce = 0

    private var stem: String { (file as NSString).deletingPathExtension }

    var body: some View {
        ZStack {
            if let image {
                Image(uiImage: image).resizable().aspectRatio(contentMode: .fit)
            } else if failed {
                Color.white.opacity(0.05)
                    .aspectRatio(0.72, contentMode: .fit)
                    .overlay(
                        VStack(spacing: 8) {
                            Image(systemName: "arrow.clockwise").font(.title3)
                            Text("加载失败，点此重试").font(.caption)
                        }
                        .foregroundColor(.gray)
                    )
                    .contentShape(Rectangle())
                    .onTapGesture { retryNonce += 1 }
            } else {
                Color.white.opacity(0.05)
                    .aspectRatio(0.72, contentMode: .fit)
                    .overlay(ProgressView().tint(.gray))
            }
        }
        .task(id: "\(chapterId)#\(file)#\(retryNonce)") {
            failed = false
            if retryNonce > 0 { image = nil }
            let loaded = await ImagePipe.shared.load(
                path: ImagePipe.pagePath(chapterId: chapterId, file: file),
                scrambleNum: ImagePipe.splitNum(chapterId: chapterId, stem: stem))
            if Task.isCancelled { return }
            if let loaded {
                image = loaded
            } else {
                failed = true
            }
        }
    }
}

struct ReaderChapterItem: Identifiable {
    let id: String
    let title: String
    let subtitle: String?
}

/// Shared chapter directory sheet used by both the online reader and
/// the downloaded PDF viewer.
struct ReaderChapterSheet: View {
    let title: String
    let items: [ReaderChapterItem]
    let currentIndex: Int?
    let onSelect: (Int) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollViewReader { proxy in
                List(Array(items.enumerated()), id: \.offset) { idx, item in
                    let isCurrent = idx == currentIndex
                    Button {
                        onSelect(idx)
                    } label: {
                        HStack(spacing: 10) {
                            Text(item.title)
                                .font(.subheadline)
                                .fontWeight(isCurrent ? .semibold : .regular)
                                .foregroundColor(isCurrent ? accentPink : .primary)
                                .lineLimit(1)
                            Spacer()
                            if let subtitle = item.subtitle, !subtitle.isEmpty {
                                Text(subtitle)
                                    .font(.caption)
                                    .foregroundColor(isCurrent ? accentPink : .secondary)
                            }
                            if isCurrent {
                                Image(systemName: "checkmark")
                                    .font(.caption)
                                    .foregroundColor(accentPink)
                            }
                        }
                    }
                    .id(idx)
                }
                .onAppear {
                    if let currentIndex, items.indices.contains(currentIndex) {
                        proxy.scrollTo(currentIndex, anchor: .center)
                    }
                }
            }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("关闭") { dismiss() }
                        .foregroundColor(accentPink)
                }
            }
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
    }
}

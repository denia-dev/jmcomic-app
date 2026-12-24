import SwiftUI
import PDFKit

/// In-app viewer for downloaded PDF files (system PDFKit, vertical
/// continuous scroll). Chrome mirrors the online reader: the system
/// navigation bar stays hidden, a glass overlay (back / title / page
/// count on top, page slider at the bottom) toggles on tap.
struct LocalPdfView: View {
    let url: URL
    let title: String
    @Environment(\.dismiss) private var dismiss

    @State private var showChrome = true
    @State private var currentPage = 0
    @State private var pageCount = 0
    @State private var sliderValue: Double = 0
    @State private var jumpTarget: Int?
    @State private var sliderEditing = false
    @State private var sliderEditEndedAt = Date.distantPast
    @AppStorage("reader.mode") private var readerMode = "scroll"   // scroll | page
    @AppStorage("reader.brightness") private var readerBrightness = 1.0
    private var paged: Bool { readerMode == "page" }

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
        .restoreSwipeBack()
        .swipeAnywhereBack(enabled: !sliderEditing) {
            if Date().timeIntervalSince(sliderEditEndedAt) > 0.35 { dismiss() }
        }
        .onChange(of: currentPage) { page in
            if !sliderEditing { sliderValue = Double(page) }
        }
    }

    private var chromeOverlay: some View {
        VStack {
            HStack(spacing: 10) {
                Button { dismiss() } label: {
                    Image(systemName: "chevron.left").font(.headline)
                        .padding(9).glassSurface(Circle(), interactive: true)
                }
                Text(title)
                    .font(.subheadline).lineLimit(1)
                    .padding(.horizontal, 10).padding(.vertical, 6)
                    .glassSurface(RoundedRectangle(cornerRadius: 10))
                Spacer()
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
            HStack(spacing: 10) {
                Image(systemName: "sun.min").font(.footnote)
                Slider(value: $readerBrightness, in: 0.15...1) { editing in
                    sliderEditing = editing
                    if !editing { sliderEditEndedAt = Date() }
                }
                .tint(accentPink)
                Image(systemName: "sun.max").font(.footnote)
            }
            .foregroundColor(.white)
            .padding(.horizontal, 16).padding(.vertical, 6)
            .glassSurface(RoundedRectangle(cornerRadius: 30))
            .padding(.horizontal, 10).padding(.bottom, 8)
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
                                         action: #selector(Coordinator.handleTap))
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

        @objc func handleTap() { parent.onTap() }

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

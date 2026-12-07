import SwiftUI

/// Home-channel ranking board （日榜/周榜/月榜）. Data comes from
/// JMClient.ranking (categories/filter with the period encoded in `o`),
/// re-fetched from the API on every period switch — never a local
/// re-sort. The list payload carries no view/like counts, so each row's
/// numbers are filled in from album details in small batches (the same
/// learn-in-background pattern BlockTagStore uses for tags).
struct RankingView: View {
    @EnvironmentObject var blockStore: BlockTagStore
    @State private var period: RankingPeriod = .week
    @State private var items: [Comic] = []
    @State private var page = 0
    @State private var total = Int.max
    @State private var loading = false
    @State private var reachedEnd = false
    @State private var loadFailed = false
    @State private var stats: [String: (views: String, likes: String)] = [:]
    @State private var statsInFlight: Set<String> = []

    var body: some View {
        VStack(spacing: 0) {
            Picker("排行榜", selection: $period) {
                ForEach(RankingPeriod.allCases) { p in
                    Text(p.title).tag(p)
                }
            }
            .pickerStyle(.segmented)
            .padding(.horizontal, 16).padding(.top, 8).padding(.bottom, 4)
            content
        }
        .task(id: period) { await reload() }
    }

    private var content: some View {
        Group {
            if items.isEmpty && loading {
                ProgressView("加载中…").frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if items.isEmpty && loadFailed {
                VStack(spacing: 12) {
                    Text("加载失败").font(.headline)
                    Button("重试") { Task { await reload() } }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                let rows = rankedRows
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(rows) { entry in
                            row(rank: entry.rank, comic: entry.comic)
                            if entry.comic.id != rows.last?.comic.id {
                                Divider().padding(.leading, 58)
                            }
                        }
                        if loading && !items.isEmpty { ProgressView().padding() }
                        if !loading && items.isEmpty {
                            VStack(spacing: 12) {
                                Text("暂时没内容").foregroundColor(.secondary)
                                Button("重试") { Task { await reload() } }
                            }
                            .padding(.top, 40)
                        }
                    }
                    .padding(.bottom, 12)
                }
                .tabMinimizeOnScroll()
                .refreshable { await reload() }
            }
        }
    }

    private struct RankedRow: Identifiable {
        var rank: Int
        var comic: Comic
        var id: String { comic.id }
    }

    /// Board positions are the API's own order; blocked albums are
    /// hidden by the usual filter and their numbers simply skip.
    private var rankedRows: [RankedRow] {
        items.enumerated()
            .map { RankedRow(rank: $0.offset + 1, comic: $0.element) }
            .filter { !blockStore.isBlocked($0.comic) }
    }

    private func row(rank: Int, comic: Comic) -> some View {
        NavigationLink(value: comic.id) {
            HStack(spacing: 12) {
                Text("\(rank)")
                    .font(.headline).monospacedDigit()
                    .foregroundColor(rank <= 3 ? accentPink : .secondary)
                    .frame(width: 30)
                RemoteImage(path: ImagePipe.coverPath(albumId: comic.id), targetWidth: 200)
                    .frame(width: 45, height: 60)
                    .clipped()
                    .cornerRadius(6)
                VStack(alignment: .leading, spacing: 3) {
                    Text(comic.name)
                        .font(.subheadline).fontWeight(.semibold)
                        .lineLimit(2)
                    if !comic.author.isEmpty {
                        Text(comic.author)
                            .font(.caption).foregroundColor(.secondary)
                            .lineLimit(1)
                    }
                    if let s = stats[comic.id] {
                        Text("浏览 \(s.views) · 点赞 \(s.likes)")
                            .font(.caption2).foregroundColor(.secondary)
                    } else if !comic.categoryTitle.isEmpty {
                        Text(comic.categoryTitle)
                            .font(.caption2).foregroundColor(.secondary)
                    }
                }
                Spacer()
            }
            .padding(.horizontal, 16).padding(.vertical, 8)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .onAppear {
            if comic.id == items.last?.id { Task { await loadMore() } }
        }
    }

    // MARK: - loading

    /// Bumped on every period switch; in-flight loads from an older
    /// generation must not mutate the new board's state (the .task(id:)
    /// cancellation alone does not stop a raced request from returning).
    @State private var generation = 0

    private func reload() async {
        generation += 1
        let gen = generation
        page = 0
        total = Int.max
        reachedEnd = false
        loadFailed = false
        items = []
        loading = false
        await loadMore(generation: gen)
    }

    private func loadMore(generation gen: Int? = nil) async {
        let gen = gen ?? generation
        guard !loading, !reachedEnd else { return }
        if !items.isEmpty && items.count >= total { reachedEnd = true; return }
        loading = true
        defer { if gen == generation { loading = false } }
        // Pages pass the block gate before publishing (see
        // BlockTagStore.gatedVisible); rankedRows' render-time
        // isBlocked filter stays as the safety net. A page the gate
        // empties keeps this call paging — bounded like the feeds.
        var hops = 0
        while hops < 10 && !reachedEnd {
            hops += 1
            do {
                let res = try await JMClient.shared.ranking(period: period, page: page + 1)
                guard gen == generation else { return }
                total = res.total
                if res.items.isEmpty { reachedEnd = true; return }
                page += 1
                let known = Set(items.map(\.id))
                let fresh = res.items.filter { !known.contains($0.id) }
                let gated = await blockStore.gatedVisible(fresh)
                guard gen == generation else { return }
                items += gated
                prefetchStats(for: gated)
                if !gated.isEmpty { return }
                if items.count >= total { reachedEnd = true; return }
            } catch {
                guard gen == generation else { return }
                if items.isEmpty { loadFailed = true }
                reachedEnd = true
                return
            }
        }
    }

    /// Fill in view/like counts from album details, three at a time —
    /// the ranking list payload itself has no counts.
    private func prefetchStats(for comics: [Comic]) {
        let wanted = comics.map(\.id).filter { stats[$0] == nil && !statsInFlight.contains($0) }
        guard !wanted.isEmpty else { return }
        wanted.forEach { statsInFlight.insert($0) }
        Task {
            for chunkStart in stride(from: 0, to: wanted.count, by: 3) {
                let chunk = Array(wanted[chunkStart..<min(chunkStart + 3, wanted.count)])
                let results = await withTaskGroup(of: (String, String, String)?.self) { group in
                    for id in chunk {
                        group.addTask {
                            guard let d = try? await JMClient.shared.album(id: id) else { return nil }
                            return (id, d.totalViews, d.likes)
                        }
                    }
                    var out: [(String, String, String)] = []
                    for await r in group { if let r { out.append(r) } }
                    return out
                }
                for (id, views, likes) in results {
                    stats[id] = (views: views, likes: likes)
                }
            }
            wanted.forEach { statsInFlight.remove($0) }
        }
    }
}

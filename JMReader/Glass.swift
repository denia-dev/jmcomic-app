import SwiftUI

extension View {
    /// Liquid Glass surface on iOS 26 (CI builds with Xcode 26.3, verified
    /// 2026-11-02), frosted-material imitation on older systems.
    /// Apply AFTER padding — the glass fills the shape behind the content.
    @ViewBuilder
    func glassSurface<S: Shape>(_ shape: S, interactive: Bool = false) -> some View {
        if #available(iOS 26.0, *) {
            self.glassEffect(interactive ? Glass.regular.interactive() : Glass.regular, in: shape)
        } else {
            self.background(.ultraThinMaterial, in: shape)
                .overlay(shape.stroke(Color.white.opacity(0.15), lineWidth: 1))
                .shadow(color: .black.opacity(0.22), radius: 10, x: 0, y: 4)
        }
    }

    /// iOS 26 tab bars can shrink away while scrolling down.
    @ViewBuilder
    func tabMinimizeOnScroll() -> some View {
        if #available(iOS 26.0, *) {
            self.tabBarMinimizeBehavior(.onScrollDown)
        } else {
            self
        }
    }

    /// Hide the tab bar in readers. iOS 26 replaced the toolbar
    /// visibility spelling; the old one stopped taking effect for
    /// pushed readers on iOS 27 (shelf downloads kept the tab bar).
    @ViewBuilder
    func hideTabBar() -> some View {
        if #available(iOS 26.0, *) {
            self.toolbarVisibility(.hidden, for: .tabBar)
        } else {
            self.toolbar(.hidden, for: .tabBar)
        }
    }
}

// MARK: - swipe back

/// When the navigation bar is hidden (reader), UIKit disables the system's
/// interactive pop gesture. This restores it on the enclosing nav controller.
/// In horizontal paging mode the reader passes enabled=false: the edge pop
/// gesture would fight page turns, so it stays off until the mode switches
/// back to scrolling or the reader disappears (restored on the way out so
/// the page underneath keeps its swipe back).
struct PopGestureRestorer: UIViewControllerRepresentable {
    var enabled: Bool = true

    func makeUIViewController(context: Context) -> UIViewController {
        let vc = RestorerVC()
        vc.popEnabled = enabled
        return vc
    }
    func updateUIViewController(_ vc: UIViewController, context: Context) {
        (vc as? RestorerVC)?.setPopEnabled(enabled)
    }

    final class RestorerVC: UIViewController {
        var popEnabled = true

        func setPopEnabled(_ enabled: Bool) {
            popEnabled = enabled
            apply()
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            apply()
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            navigationController?.interactivePopGestureRecognizer?.isEnabled = true
        }

        private func apply() {
            guard let nav = navigationController else { return }
            nav.interactivePopGestureRecognizer?.isEnabled = popEnabled
            if popEnabled {
                nav.interactivePopGestureRecognizer?.delegate = nil
            }
        }
    }
}

extension View {
    func restoreSwipeBack(enabled: Bool = true) -> some View {
        background(PopGestureRestorer(enabled: enabled))
    }

    /// Swipe rightwards from anywhere on screen (not just the edge) to go
    /// back. Only fires on clearly horizontal drags, so vertical scrolling
    /// is untouched.
    func swipeAnywhereBack(enabled: Bool = true, action: @escaping () -> Void) -> some View {
        simultaneousGesture(
            DragGesture(minimumDistance: 30, coordinateSpace: .local)
                .onEnded { v in
                    guard enabled else { return }
                    if v.translation.width > 90, abs(v.translation.height) < 70 {
                        action()
                    }
                }
        )
    }
}

import UIKit
import Capacitor
import WebKit

final class DictionaryBridgeViewController: CAPBridgeViewController {
    override func webView(with frame: CGRect, configuration: WKWebViewConfiguration) -> WKWebView {
        if #available(iOS 27.1, *) {
            return ReservedToolbarWebView(frame: frame, configuration: configuration)
        }
        return super.webView(with: frame, configuration: configuration)
    }
}

@available(iOS 27.1, *)
private final class ReservedToolbarWebView: WKWebView {
    private static let toolbarHeight: CGFloat = 50
    private var lastInsets: UIEdgeInsets?
    private var lastLayoutSize: CGSize?
    private var loadingObservation: NSKeyValueObservation?

    override func didMoveToWindow() {
        super.didMoveToWindow()
        loadingObservation = nil
        lastInsets = nil
        if window != nil {
            loadingObservation = observe(\.isLoading, options: [.new]) { [weak self] _, change in
                guard change.newValue == false else { return }
                DispatchQueue.main.async {
                    self?.lastInsets = nil
                    self?.setNeedsUpdateConstraints()
                }
            }
            setNeedsUpdateConstraints()
        }
    }

    override func safeAreaInsetsDidChange() {
        super.safeAreaInsetsDidChange()
        setNeedsUpdateConstraints()
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard bounds.size != lastLayoutSize else { return }
        lastLayoutSize = bounds.size
        setNeedsUpdateConstraints()
    }

    override func updateConstraints() {
        super.updateConstraints()
        guard window != nil, !bounds.isEmpty else { return }

        // UIKit re-runs this pass when a reserved region changes, including
        // when the status bar moves to the opposite side on rotation.
        let viewport = CGRect(origin: .zero, size: bounds.size)
        let regions = reservedRegions(kind: .occlusion).map {
            $0.frame.offsetBy(dx: -bounds.minX, dy: -bounds.minY).intersection(viewport)
        }.filter { !$0.isEmpty }
        var insets = UIEdgeInsets.zero
        let center = viewport.midX
        var toolbar = CGRect(x: 0, y: safeAreaInsets.top, width: viewport.width, height: Self.toolbarHeight)

        for region in regions.sorted(by: { $0.minY < $1.minY })
        where region.minX < center && region.maxX > center && region.intersects(toolbar) {
            insets.top = ceil(region.maxY)
            toolbar.origin.y = insets.top
        }
        for region in regions where region.intersects(toolbar) {
            if region.maxX <= center {
                insets.left = max(insets.left, ceil(region.maxX))
            } else if region.minX >= center {
                insets.right = max(insets.right, ceil(viewport.maxX - region.minX))
            }
        }
        guard insets != lastInsets else { return }
        lastInsets = insets
        updateToolbar(insets)
    }

    private func updateToolbar(_ insets: UIEdgeInsets) {
        // Use the same exclusions for the compact fixed search bar and its
        // suggestions, which otherwise extend behind the side status strip.
        let css = insets == .zero ? "" : """
        html:root {
            --moe-safe-area-top: max(env(safe-area-inset-top, 0px), \(insets.top)px);
            --moe-ios-controls-left: max(env(safe-area-inset-left, 0px), \(insets.left)px);
            --moe-ios-controls-right: max(env(safe-area-inset-right, 0px), \(insets.right)px);
        }
        html .navbar.navbar-fixed-top {
            left: var(--moe-ios-controls-left);
            right: var(--moe-ios-controls-right);
            width: auto;
        }
        @media (max-width: 767px) {
            html #query-box.query-box {
                left: var(--moe-ios-controls-left) !important;
                right: var(--moe-ios-controls-right) !important;
                width: auto !important;
            }
            html .query-box .ui-autocomplete.search-results {
                left: calc(15px + var(--moe-ios-controls-left)) !important;
                right: calc(15px + var(--moe-ios-controls-right)) !important;
                top: calc(145px + var(--moe-safe-area-top)) !important;
            }
        }
        """
        callAsyncJavaScript(
            """
            if (location.hostname !== "localhost" || !document.head) return;
            const id = "moe-ios-reserved-toolbar";
            const current = document.getElementById(id);
            if (!css) { current?.remove(); return; }
            const style = current ?? document.createElement("style");
            style.id = id;
            style.textContent = css;
            if (!current) document.head.append(style);
            """,
            arguments: ["css": css],
            in: nil,
            in: .defaultClient
        ) { result in
            if case let .failure(error) = result {
                NSLog("Unable to apply dictionary toolbar insets: %@", error.localizedDescription)
            }
        }
    }
}

class SceneDelegate: UIResponder, UIWindowSceneDelegate {

    var window: UIWindow?

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options connectionOptions: UIScene.ConnectionOptions) {
        // The window and its root CAPBridgeViewController are instantiated
        // from Main.storyboard via UISceneStoryboardFile in Info.plist.
        // iOS 26+ traps at launch (___UIApplicationEvaluateRuntimeIssueForNoSceneLifecycleAdoption)
        // for apps without a scene delegate, so this class must exist even
        // though no manual wiring is needed here.
        guard let _ = (scene as? UIWindowScene) else { return }
        // Cold launch from a URL or activity delivers it in the connection
        // options — the openURLContexts/continue callbacks below only fire
        // for already-connected scenes. Forward both so the App API sees
        // the launch link exactly once.
        for context in connectionOptions.urlContexts {
            _ = ApplicationDelegateProxy.shared.application(UIApplication.shared, open: context.url, options: [:])
        }
        for activity in connectionOptions.userActivities {
            _ = ApplicationDelegateProxy.shared.application(UIApplication.shared, continue: activity, restorationHandler: { _ in })
        }
    }

    func sceneDidBecomeActive(_ scene: UIScene) {
        // iOS has no system back button, and Capacitor leaves WKWebView's
        // edge-swipe history gesture off, so after following a cross-ref,
        // radical or category link there was no way back except the search
        // chevron. Enable swipe-back/forward over the SPA history stack
        // (the iOS counterpart of Android's back handling in MainActivity).
        (window?.rootViewController as? CAPBridgeViewController)?
            .webView?.allowsBackForwardNavigationGestures = true
    }

    func scene(_ scene: UIScene, openURLContexts URLContexts: Set<UIOpenURLContext>) {
        // Preserve the App API's URL-open tracking under the scene lifecycle
        // (application(_:open:options:) is not called for scene-based apps).
        guard let url = URLContexts.first?.url else { return }
        _ = ApplicationDelegateProxy.shared.application(UIApplication.shared, open: url, options: [:])
    }

    func scene(_ scene: UIScene, continue userActivity: NSUserActivity) {
        // Same forwarding as AppDelegate for Universal Links / Handoff.
        _ = ApplicationDelegateProxy.shared.application(UIApplication.shared, continue: userActivity, restorationHandler: { _ in })
    }

}

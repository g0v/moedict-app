package tw.moedict.app;

import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.view.ViewTreeObserver;
import android.webkit.WebSettings;
import android.webkit.WebView;
import androidx.activity.OnBackPressedCallback;
import androidx.core.content.ContextCompat;
import androidx.core.util.Consumer;
import androidx.window.java.layout.WindowInfoTrackerCallbackAdapter;
import androidx.window.layout.DisplayFeature;
import androidx.window.layout.FoldingFeature;
import androidx.window.layout.WindowInfoTracker;
import androidx.window.layout.WindowLayoutInfo;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.WebViewListener;
import org.json.JSONObject;

public class MainActivity extends BridgeActivity {
    private WindowInfoTrackerCallbackAdapter windowTracker;
    private WindowLayoutInfo windowLayout;
    private boolean hingeStarted;
    private boolean hingePageLoaded;
    private String lastHingeScript;
    private ViewTreeObserver hingeObserver;
    private final Consumer<WindowLayoutInfo> hingeListener = info -> {
        if (hingeStarted) {
            windowLayout = info;
            publishHinge();
        }
    };
    private final ViewTreeObserver.OnPreDrawListener hingeLayoutListener = () -> {
        publishHinge();
        return true;
    };
    private final WebViewListener hingePageListener = new WebViewListener() {
        @Override
        public void onPageStarted(WebView webView) {
            hingePageLoaded = false;
            lastHingeScript = null;
        }

        @Override
        public void onPageLoaded(WebView webView) {
            // An early layout callback may have run against about:blank or the old document.
            hingePageLoaded = true;
            lastHingeScript = null;
            publishHinge();
        }
    };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 鎖定 WebView 字級縮放為 100%，防止 Android 系統字級設定壓板導航列 (fixes #114)
        WebSettings settings = this.bridge.getWebView().getSettings();
        settings.setTextZoom(100);
        windowTracker = new WindowInfoTrackerCallbackAdapter(WindowInfoTracker.getOrCreate(this));
        bridge.addWebViewListener(hingePageListener);

        // Android 返回鍵／邊緣返回手勢：有上一頁時返回，無上一頁時結束 Activity
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (bridge != null && bridge.getWebView() != null && bridge.getWebView().canGoBack()) {
                    bridge.getWebView().goBack();
                } else {
                    finish();
                }
            }
        });
    }

    @Override
    public void onStart() {
        super.onStart();
        hingeStarted = true;
        lastHingeScript = null;
        hingeObserver = bridge.getWebView().getViewTreeObserver();
        hingeObserver.addOnPreDrawListener(hingeLayoutListener);
        windowTracker.addWindowLayoutInfoListener(this, ContextCompat.getMainExecutor(this), hingeListener);
        publishHinge();
    }

    @Override
    public void onStop() {
        hingeStarted = false;
        windowTracker.removeWindowLayoutInfoListener(hingeListener);
        if (hingeObserver.isAlive()) {
            hingeObserver.removeOnPreDrawListener(hingeLayoutListener);
        }
        hingeObserver = null;
        windowLayout = null;
        lastHingeScript = null;
        publishHinge();
        super.onStop();
    }

    @Override
    public void onDestroy() {
        bridge.removeWebViewListener(hingePageListener);
        super.onDestroy();
    }

    private void publishHinge() {
        // WebView.getUrl() can describe the next navigation while JS still runs in the old document.
        if (!hingePageLoaded) {
            return;
        }
        WebView webView = bridge.getWebView();
        String url = webView.getUrl();
        if (url == null) {
            return;
        }
        Uri local = Uri.parse(bridge.getLocalUrl());
        Uri current = Uri.parse(url);
        if (!local.getScheme().equals(current.getScheme())
                || !local.getAuthority().equals(current.getAuthority())) {
            return;
        }

        int[] location = new int[2];
        webView.getLocationInWindow(location);
        Rect viewport = new Rect(
                location[0] + webView.getPaddingLeft(), location[1] + webView.getPaddingTop(),
                location[0] + webView.getWidth() - webView.getPaddingRight(),
                location[1] + webView.getHeight() - webView.getPaddingBottom());
        String axis = "";
        int start = 0;
        int end = 0;
        int extent = 0;
        if (hingeStarted && windowLayout != null && !viewport.isEmpty()) {
            for (DisplayFeature feature : windowLayout.getDisplayFeatures()) {
                if (!(feature instanceof FoldingFeature)) {
                    continue;
                }
                FoldingFeature fold = (FoldingFeature) feature;
                if (fold.getOcclusionType() != FoldingFeature.OcclusionType.FULL) {
                    continue;
                }
                Rect overlap = new Rect(fold.getBounds());
                // Bounds are in window pixels, not screen pixels or density-independent units.
                // A zero-width crease must never become an artificial gap.
                if (!overlap.intersect(viewport) || overlap.isEmpty()) {
                    continue;
                }
                if (fold.getOrientation() == FoldingFeature.Orientation.VERTICAL) {
                    axis = "vertical";
                    start = overlap.left - viewport.left;
                    end = overlap.right - viewport.left;
                    extent = viewport.width();
                } else if (fold.getOrientation() == FoldingFeature.Orientation.HORIZONTAL) {
                    axis = "horizontal";
                    start = overlap.top - viewport.top;
                    end = overlap.bottom - viewport.top;
                    extent = viewport.height();
                }
                if (end > start) {
                    break;
                }
            }
        }

        // Only native supplies geometry. Resize handlers below recalculate CSS units locally;
        // they cannot call Java. The controller belongs to this document, not a Java interface.
        String script = "(() => {"
                + "if(location.origin!==" + JSONObject.quote(local.getScheme() + "://" + local.getAuthority())
                + "||!document.documentElement)return;"
                + "const root=document.documentElement,key=Symbol.for('moe.nativeHinge');"
                + "root[key]?.abort();delete root[key];"
                + "const clear=()=>{delete root.dataset.moeHinge;"
                + "root.style.removeProperty('--moe-hinge-start');"
                + "root.style.removeProperty('--moe-hinge-end');};"
                + "const axis=" + JSONObject.quote(axis) + ",start=" + start + ",end=" + end + ",extent=" + extent + ";"
                + "if(!axis||extent<=0||end<=start){clear();return;}"
                + "const controller=new AbortController();root[key]=controller;"
                + "const apply=()=>{"
                + "const size=axis==='vertical'?window.innerWidth:window.innerHeight;"
                + "if(typeof size!=='number'||!Number.isFinite(size)||size<=0){clear();return;}"
                + "const scale=size/extent,a=start*scale,b=end*scale;"
                + "if(!Number.isFinite(scale)||scale<=0||!Number.isFinite(a)||!Number.isFinite(b)||b<=a){clear();return;}"
                + "root.style.setProperty('--moe-hinge-start',a+'px');"
                + "root.style.setProperty('--moe-hinge-end',b+'px');root.dataset.moeHinge=axis;};"
                + "window.addEventListener('resize',apply,{signal:controller.signal});"
                + "apply();})();";
        if (!script.equals(lastHingeScript)) {
            lastHingeScript = script;
            webView.evaluateJavascript(script, null);
        }
    }
}

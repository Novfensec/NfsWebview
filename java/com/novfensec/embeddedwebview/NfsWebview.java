package com.novfensec.embeddedwebview;

import android.Manifest;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Fragment;
import android.app.FragmentManager;
import android.app.Presentation;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.net.http.SslError;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import android.text.InputType;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

import android.app.DownloadManager;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.util.Log;
import android.webkit.URLUtil;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import android.graphics.Bitmap;

public class NfsWebview {
    private static final String TAG = "NfsWebview";

    private Activity mainActivity;
    private WebView webView;
    private SurfaceTexture surfaceTexture;
    private Surface surface;
    private int width;
    private int height;
    private int densityDpi;
    private boolean isUpdated = false;
    private File lastIconFile = null;

    private VirtualDisplay virtualDisplay;
    private Presentation presentation;
    private KeyboardProxyView keyboardProxy;
    private volatile boolean keyboardActive = false;
    private int activeFileChooserRequestCode = -1;

    private View customView;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private FrameLayout fullscreenContainer;
    private int originalOrientation;
    private int originalSystemUiVisibility;

    private static class PendingWebPermission {
        final int requestId;
        final String origin;
        final PermissionRequest permissionRequest;
        final GeolocationPermissions.Callback geoCallback;
        final String[] requestedRawResources;
        boolean inFlight = false;
        boolean canceled = false;

        PendingWebPermission(int requestId, String origin, PermissionRequest permissionRequest) {
            this.requestId = requestId;
            this.origin = origin;
            this.permissionRequest = permissionRequest;
            this.geoCallback = null;
            this.requestedRawResources = permissionRequest.getResources();
        }

        PendingWebPermission(int requestId, String origin, GeolocationPermissions.Callback geoCallback) {
            this.requestId = requestId;
            this.origin = origin;
            this.permissionRequest = null;
            this.geoCallback = geoCallback;
            this.requestedRawResources = null;
        }

        boolean isGeolocation() {
            return geoCallback != null;
        }
    }

    private final AtomicInteger nextPermissionRequestId = new AtomicInteger(1);
    private final Object pendingPermissionsLock = new Object();
    private final Map<Integer, PendingWebPermission> pendingWebPermissions = new HashMap<>();
    private final Map<PermissionRequest, Integer> permissionRequestIndex = new HashMap<>();
    private final List<Integer> activeGeolocationRequestIds = new ArrayList<>();

    public NfsWebview(final Context context, final int width, final int height) {
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);
        this.mainActivity = (Activity) context;

        surfaceTexture = new SurfaceTexture(0);
        surfaceTexture.detachFromGLContext();
        surfaceTexture.setDefaultBufferSize(this.width, this.height);
        surface = new Surface(surfaceTexture);

        surfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override
            public void onFrameAvailable(SurfaceTexture st) {
                synchronized (NfsWebview.this) {
                    isUpdated = true;
                }
                OnFrameReadyListener listener = frameReadyListener;
                if (listener != null) {
                    listener.onFrameReady();
                }
            }
        });

        DisplayManager displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        this.densityDpi = context.getResources().getDisplayMetrics().densityDpi;

        virtualDisplay = displayManager.createVirtualDisplay("NfsWebViewDisplay",
                this.width, this.height, this.densityDpi, surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);

        Activity activity = (Activity) context;
        presentation = new Presentation(activity, virtualDisplay.getDisplay()) {
            @Override
            protected void onCreate(Bundle savedInstanceState) {
                super.onCreate(savedInstanceState);
                webView = new WebView(getContext());
                configureWebView();
                webView.setBackgroundColor(0xFFFFFFFF);
                setContentView(webView, new FrameLayout.LayoutParams(NfsWebview.this.width, NfsWebview.this.height));
            }
        };

        activity.getWindow().getDecorView().post(new Runnable() {
            @Override
            public void run() {
                try {
                    presentation.show();
                } catch (Exception e) {
                    Log.e(TAG, "Failed to show presentation: " + e.getMessage());
                }
            }
        });

        keyboardProxy = new KeyboardProxyView(context);
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                activity.addContentView(keyboardProxy, new ViewGroup.LayoutParams(1, 1));
            }
        });
    }

    public void attachGL(int textureId) {
        try {
            surfaceTexture.attachToGLContext(textureId);
        } catch (Exception e) {
            Log.e(TAG, "Failed to attach GL: " + e.getMessage());
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setGeolocationEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setSupportMultipleWindows(true);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }

        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(false);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookieManager.setAcceptThirdPartyCookies(webView, true);
        }

        webView.setWebViewClient(new NfsWebViewClient());
        webView.setWebChromeClient(new NfsWebChromeClient());
        webView.setDownloadListener(new NfsDownloadListener());
        webView.addJavascriptInterface(new NfsJSBridge(), "NfsBridge");

        webView.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                WebView.HitTestResult result = webView.getHitTestResult();

                if (result != null && result.getExtra() != null) {
                    int type = result.getType();
                    String extra = result.getExtra();

                    if (type == WebView.HitTestResult.IMAGE_TYPE ||
                            type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                            type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {

                        if (contextMenuListener != null) {
                            contextMenuListener.onContextMenuRequested(type, extra);
                        }
                        return true;
                    }
                }
                return false;
            }
        });

    }

    public void loadUrl(final String url) {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    webView.loadUrl(url);
                }
            });
        }
    }

    public String getCurrentUrl() {
        return webView != null ? webView.getUrl() : "";
    }

    public void reload() {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    webView.reload();
                }
            });
        }
    }

    public boolean canGoBack() {
        if (webView == null)
            return false;

        java.util.concurrent.FutureTask<Boolean> task = new java.util.concurrent.FutureTask<>(
                new java.util.concurrent.Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return webView.canGoBack();
                    }
                });

        webView.post(task);

        try {
            return task.get();
        } catch (Exception e) {
            Log.e(TAG, "Failed to check canGoBack: " + e.getMessage());
            return false;
        }
    }

    public void goBack() {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    if (webView.canGoBack()) {
                        webView.goBack();
                    }
                }
            });
        }
    }

    public boolean canGoForward() {
        if (webView == null)
            return false;

        java.util.concurrent.FutureTask<Boolean> task = new java.util.concurrent.FutureTask<>(
                new java.util.concurrent.Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return webView.canGoForward();
                    }
                });

        webView.post(task);

        try {
            return task.get();
        } catch (Exception e) {
            Log.e(TAG, "Failed to check canGoForward: " + e.getMessage());
            return false;
        }
    }

    public void goForward() {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    if (webView.canGoForward()) {
                        webView.goForward();
                    }
                }
            });
        }
    }

    private String escapeJSString(String text) {
        if (text == null)
            return "";
        return text.replace("\\", "\\\\").replace("'", "\\'").replace("\"", "\\\"").replace("\n", "\\n").replace("\r",
                "");
    }

    public void evaluateJavascript(final String script) {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    webView.evaluateJavascript(script, null);
                }
            });
        }
    }

    private void replaceTextAtomic(String text, int backspaces) {
        if (backspaces == 0 && (text == null || text.isEmpty()))
            return;

        String safeText = escapeJSString(text);
        StringBuilder js = new StringBuilder("javascript:(function(){");

        for (int i = 0; i < backspaces; i++) {
            js.append("document.execCommand('delete', false, null);");
        }

        if (text != null && !text.isEmpty()) {
            js.append("document.execCommand('insertText', false, '").append(safeText).append("');");
        }

        js.append("})();");
        evaluateJavascript(js.toString());
    }

    public boolean updateTexImage() {
        boolean updated = false;
        synchronized (this) {
            if (isUpdated) {
                isUpdated = false;
                updated = true;
            }
        }
        if (updated) {
            try {
                surfaceTexture.updateTexImage();
            } catch (Exception e) {
                synchronized (this) {
                    isUpdated = true;
                }
                Log.w(TAG, "updateTexImage failed: " + e.getMessage());
                return false;
            }
        }
        return updated;
    }

    public void refreshAfterResume() {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    webView.onResume();
                    webView.resumeTimers();
                    webView.invalidate();
                    webView.postInvalidateOnAnimation();
                }
            });
        }
        boolean pending;
        synchronized (this) {
            pending = isUpdated;
        }
        OnFrameReadyListener listener = frameReadyListener;
        if (pending && listener != null) {
            listener.onFrameReady();
        }
    }

    public void injectTouchEvent(int action, float x, float y) {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    if (action == MotionEvent.ACTION_DOWN) {
                        webView.requestFocus();
                    }
                    long time = SystemClock.uptimeMillis();
                    MotionEvent event = MotionEvent.obtain(time, time, action, x, y, 0);
                    webView.dispatchTouchEvent(event);
                    event.recycle();
                }
            });
        }
    }

    public void scrollBy(int x, int y) {
        if (webView != null)
            webView.scrollBy(x, y);
    }

    public void resize(final int width, final int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        this.width = width;
        this.height = height;
        surfaceTexture.setDefaultBufferSize(width, height);
        if (virtualDisplay != null) {
            virtualDisplay.resize(width, height, this.densityDpi);
        }
        mainActivity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView != null) {
                    webView.setLayoutParams(new FrameLayout.LayoutParams(width, height));
                    webView.requestLayout();
                }
            }
        });
    }

    public void destroy() {
        clearPendingPermissions();
        clearPendingFileChooser();
        if (presentation != null)
            presentation.dismiss();
        if (virtualDisplay != null)
            virtualDisplay.release();
        if (surface != null)
            surface.release();
        if (surfaceTexture != null)
            surfaceTexture.release();
        if (webView != null) {
            webView.clearHistory();
            webView.loadUrl("about:blank");
            webView.onPause();
            webView.removeAllViews();
            webView.destroy();
        }
    }

    public void pause() {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    webView.onPause();
                    webView.pauseTimers();
                }
            });
        }
    }

    public void resume() {
        if (webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    webView.onResume();
                    webView.resumeTimers();
                }
            });
        }
    }

    public boolean isFullScreen() {
        return customView != null;
    }

    public void exitFullScreen() {
        if (customView != null && webView != null) {
            webView.post(new Runnable() {
                @Override
                public void run() {
                    WebChromeClient client = webView.getWebChromeClient();
                    if (client != null) {
                        client.onHideCustomView();
                    }
                }
            });
        }
    }

    private void dispatchBypassEvent(KeyEvent event) {
        if (webView != null) {
            int flags = KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE;
            KeyEvent bypassEvent = new KeyEvent(
                    event.getDownTime(), event.getEventTime(), event.getAction(), event.getKeyCode(),
                    event.getRepeatCount(), event.getMetaState(), KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags);
            webView.dispatchKeyEvent(bypassEvent);
        }
    }

    public void injectKey(int androidKeyCode, int action) {
        if (webView != null) {
            long time = SystemClock.uptimeMillis();
            int flags = KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE;
            int motionAction = action == 0 ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP;
            webView.dispatchKeyEvent(new KeyEvent(time, time, motionAction, androidKeyCode, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags));
        }
    }

    public void hideKeyboardNative() {
        keyboardActive = false;
        Activity activity = (Activity) keyboardProxy.getContext();
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null && keyboardProxy.getWindowToken() != null) {
                    imm.hideSoftInputFromWindow(keyboardProxy.getWindowToken(), 0);
                }
                keyboardProxy.setFocusableInTouchMode(false);
                keyboardProxy.setFocusable(false);
                if (keyboardProxy.hasFocus()) {
                    keyboardProxy.clearFocus();
                    View content = activity.findViewById(android.R.id.content);
                    if (content != null) {
                        content.requestFocus();
                    }
                }
            }
        });
    }

    private class KeyboardProxyView extends View {
        public KeyboardProxyView(Context context) {
            super(context);
            setFocusable(false);
            setFocusableInTouchMode(false);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return keyboardActive;
        }

        @Override
        protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
            if (!gainFocus) {
                keyboardActive = false;
                setFocusableInTouchMode(false);
                setFocusable(false);
            }
        }

        @Override
        public boolean onKeyPreIme(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP && keyboardActive) {
                keyboardActive = false;
                post(new Runnable() {
                    @Override
                    public void run() {
                        hideKeyboardNative();
                    }
                });
            }
            return super.onKeyPreIme(keyCode, event);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                keyboardActive = false;
                setFocusableInTouchMode(false);
                setFocusable(false);
                if (hasFocus()) {
                    clearFocus();
                }
                Activity activity = (Activity) getContext();
                View content = activity.findViewById(android.R.id.content);
                if (content != null) {
                    content.requestFocus();
                    if (!hasFocus()) {
                        return content.dispatchKeyEvent(event);
                    }
                }
            }
            return super.dispatchKeyEvent(event);
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            if (!keyboardActive) {
                return null;
            }
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
            outAttrs.imeOptions = EditorInfo.IME_ACTION_SEARCH;

            return new BaseInputConnection(this, false) {
                private int composingLength = 0;

                @Override
                public boolean finishComposingText() {
                    composingLength = 0;
                    return super.finishComposingText();
                }

                @Override
                public boolean setComposingRegion(int start, int end) {
                    composingLength = Math.abs(end - start);
                    return super.setComposingRegion(start, end);
                }

                @Override
                public boolean performEditorAction(int editorAction) {
                    if (editorAction == EditorInfo.IME_ACTION_SEARCH || editorAction == EditorInfo.IME_ACTION_DONE ||
                            editorAction == EditorInfo.IME_ACTION_GO || editorAction == EditorInfo.IME_ACTION_SEND ||
                            editorAction == EditorInfo.IME_ACTION_UNSPECIFIED
                            || editorAction == EditorInfo.IME_ACTION_NEXT) {

                        injectKey(KeyEvent.KEYCODE_ENTER, 0);
                        injectKey(KeyEvent.KEYCODE_ENTER, 1);
                        hideKeyboardNative();
                        return true;
                    }
                    return false;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN && event.getKeyCode() == KeyEvent.KEYCODE_DEL) {
                        if (composingLength > 0)
                            composingLength--;
                    }
                    dispatchBypassEvent(event);
                    return true;
                }

                @Override
                public boolean setComposingText(CharSequence text, int newCursorPosition) {
                    String newText = text.toString();
                    replaceTextAtomic(newText, composingLength);
                    composingLength = newText.length();
                    return true;
                }

                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    String newText = text.toString();
                    replaceTextAtomic(newText, composingLength);
                    composingLength = 0;
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    if (beforeLength > 0 && afterLength == 0) {
                        replaceTextAtomic("", beforeLength);
                        return true;
                    }
                    return super.deleteSurroundingText(beforeLength, afterLength);
                }
            };
        }
    }

    private class NfsWebViewClient extends WebViewClient {
        private boolean handleCustomUrl(String url) {
            if (url.startsWith("http://") || url.startsWith("https://")) {
                return false;
            }

            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                mainActivity.startActivity(intent);
                return true;
            } catch (Exception e) {
                Log.e(TAG, "App not installed to handle URL: " + url);
                return true;
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            String url = request.getUrl().toString();
            if (handleCustomUrl(url)) {
                return true;
            }
            return super.shouldOverrideUrlLoading(view, request);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            if (handleCustomUrl(url)) {
                return true;
            }
            return super.shouldOverrideUrlLoading(view, url);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            view.evaluateJavascript(
                    "(function() {" +
                            "  if (window.__nfsKeyboardHooksInstalled) return;" +
                            "  window.__nfsKeyboardHooksInstalled = true;" +
                            "  var textInputTypes = {" +
                            "    'text': true, 'search': true, 'url': true, 'tel': true," +
                            "    'email': true, 'password': true, 'number': true" +
                            "  };" +
                            "  function isTextField(el) {" +
                            "    if (!el || el.nodeType !== 1) return false;" +
                            "    if (el.isContentEditable) return true;" +
                            "    var tag = (el.tagName || '').toUpperCase();" +
                            "    if (tag === 'TEXTAREA') return !el.readOnly && !el.disabled;" +
                            "    if (tag === 'INPUT') {" +
                            "      if (el.readOnly || el.disabled) return false;" +
                            "      var type = (el.type || 'text').toLowerCase();" +
                            "      return !!textInputTypes[type];" +
                            "    }" +
                            "    return false;" +
                            "  }" +
                            "  function isFileInput(el) {" +
                            "    return !!(el && el.nodeType === 1 && (el.tagName || '').toUpperCase() === 'INPUT' && (el.type || '').toLowerCase() === 'file');" +
                            "  }" +
                            "  document.addEventListener('focusin', function(e) {" +
                            "    if (isTextField(e.target)) {" +
                            "      NfsBridge.requestKeyboard();" +
                            "    } else {" +
                            "      NfsBridge.hideKeyboard();" +
                            "    }" +
                            "  }, true);" +
                            "  document.addEventListener('click', function(e) {" +
                            "    if (isTextField(e.target)) {" +
                            "      NfsBridge.requestKeyboard();" +
                            "    } else if (isFileInput(e.target)) {" +
                            "      NfsBridge.hideKeyboard();" +
                            "    }" +
                            "  }, true);" +
                            "  document.addEventListener('focusout', function(e) {" +
                            "    if (isTextField(e.target)) {" +
                            "      NfsBridge.hideKeyboard();" +
                            "    }" +
                            "  }, true);" +
                            "})();",
                    null);
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
            handler.cancel();
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            super.onPageStarted(view, url, favicon);

            if (pageInfoListener != null) {
                pageInfoListener.onPageUrlChanged(url);
            }

            String domain = getDomainName(url);
            File cachedIcon = new File(mainActivity.getCacheDir(), "fav_" + domain + ".png");

            if (cachedIcon.exists()) {
                cachedIcon.setLastModified(System.currentTimeMillis());

                if (pageInfoListener != null) {
                    pageInfoListener.onPageIconChanged(cachedIcon.getAbsolutePath());
                }
            }
        }

        @Override
        public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
            super.doUpdateVisitedHistory(view, url, isReload);
            if (pageInfoListener != null) {
                pageInfoListener.onPageUrlChanged(url);
            }
        }

    }

    private class NfsWebChromeClient extends WebChromeClient {

        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture,
                android.os.Message resultMsg) {
            WebView dummyWebView = new WebView(mainActivity);

            dummyWebView.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    String newUrl = request.getUrl().toString();

                    if (newTabListener != null) {
                        newTabListener.onNewTabRequested(newUrl);
                    }

                    return true;
                }

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, String url) {
                    if (newTabListener != null) {
                        newTabListener.onNewTabRequested(url);
                    }
                    return true;
                }
            });

            WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
            transport.setWebView(dummyWebView);
            resultMsg.sendToTarget();

            return true;
        }

        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP || request == null) {
                return;
            }
            if (permissionListener == null) {
                request.deny();
                return;
            }
            final int requestId = nextPermissionRequestId.getAndIncrement();
            final String origin = request.getOrigin() != null ? request.getOrigin().toString() : "";
            final PendingWebPermission pending = new PendingWebPermission(requestId, origin, request);
            final String serializedResources = serializePermissionResources(pending.requestedRawResources);

            synchronized (pendingPermissionsLock) {
                pendingWebPermissions.put(requestId, pending);
                permissionRequestIndex.put(request, requestId);
            }

            permissionListener.onPermissionRequested(requestId, origin, serializedResources);
        }

        @Override
        public void onPermissionRequestCanceled(final PermissionRequest request) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP || request == null) {
                return;
            }
            Integer requestId;
            synchronized (pendingPermissionsLock) {
                requestId = permissionRequestIndex.remove(request);
                if (requestId != null) {
                    PendingWebPermission pending = pendingWebPermissions.remove(requestId);
                    if (pending != null) {
                        pending.canceled = true;
                    }
                }
            }
            if (requestId != null && permissionListener != null) {
                permissionListener.onPermissionRequestCanceled(requestId);
            }
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(final String origin,
                final GeolocationPermissions.Callback callback) {
            if (callback == null) {
                return;
            }
            final String safeOrigin = origin != null ? origin : "";
            if (permissionListener == null) {
                callback.invoke(safeOrigin, false, false);
                return;
            }
            final int requestId = nextPermissionRequestId.getAndIncrement();
            final PendingWebPermission pending = new PendingWebPermission(requestId, safeOrigin, callback);

            synchronized (pendingPermissionsLock) {
                pendingWebPermissions.put(requestId, pending);
                activeGeolocationRequestIds.add(requestId);
            }

            permissionListener.onPermissionRequested(requestId, safeOrigin, "geolocation");
        }

        @Override
        public void onGeolocationPermissionsHidePrompt() {
            List<Integer> canceledIds;
            synchronized (pendingPermissionsLock) {
                canceledIds = new ArrayList<>(activeGeolocationRequestIds);
                activeGeolocationRequestIds.clear();
                for (Integer id : canceledIds) {
                    PendingWebPermission pending = pendingWebPermissions.remove(id);
                    if (pending != null) {
                        pending.canceled = true;
                    }
                }
            }
            if (permissionListener != null) {
                for (Integer id : canceledIds) {
                    permissionListener.onPermissionRequestCanceled(id);
                }
            }
        }

        @Override
        public void onShowCustomView(View view, CustomViewCallback callback) {
            if (customView != null) {
                callback.onCustomViewHidden();
                return;
            }

            Window window = mainActivity.getWindow();
            FrameLayout decorView = (FrameLayout) window.getDecorView();

            originalOrientation = mainActivity.getRequestedOrientation();
            originalSystemUiVisibility = decorView.getSystemUiVisibility();

            fullscreenContainer = new FrameLayout(mainActivity);
            fullscreenContainer.setBackgroundColor(0xFF000000);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
                fullscreenContainer.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                    @Override
                    public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            return WindowInsetsHelper.getConsumed();
                        } else {
                            return insets.consumeSystemWindowInsets();
                        }
                    }
                });
            }

            fullscreenContainer.addView(view, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));

            decorView.addView(fullscreenContainer, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));

            fullscreenContainer.setFocusable(true);
            fullscreenContainer.setFocusableInTouchMode(true);
            fullscreenContainer.requestFocus();
            fullscreenContainer.setOnKeyListener(new View.OnKeyListener() {
                @Override
                public boolean onKey(View v, int keyCode, KeyEvent event) {
                    if (keyCode == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                        onHideCustomView();
                        return true;
                    }
                    return false;
                }
            });

            customView = view;
            customViewCallback = callback;

            mainActivity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);

            decorView.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN |
                            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

            if (fullScreenListener != null) {
                fullScreenListener.onFullScreenEnter();
            }
        }

        @Override
        public void onHideCustomView() {
            if (customView == null) {
                return;
            }

            FrameLayout decorView = (FrameLayout) mainActivity.getWindow().getDecorView();

            decorView.removeView(fullscreenContainer);
            fullscreenContainer = null;
            customView = null;
            customViewCallback.onCustomViewHidden();

            mainActivity.setRequestedOrientation(originalOrientation);
            decorView.setSystemUiVisibility(originalSystemUiVisibility);

            if (fullScreenListener != null) {
                fullScreenListener.onFullScreenExit();
            }
            View content = decorView.findViewById(android.R.id.content);
            if (content != null) {
                content.requestFocus();
            }
        }

        @Override
        public void onProgressChanged(WebView view, int newProgress) {
            super.onProgressChanged(view, newProgress);
            if (progressListener != null) {
                progressListener.onProgress(newProgress);
            }
        }

        @Override
        public void onReceivedIcon(WebView view, Bitmap icon) {
            super.onReceivedIcon(view, icon);

            if (icon != null && pageInfoListener != null) {
                try {
                    String domain = getDomainName(view.getUrl());
                    File iconFile = new File(mainActivity.getCacheDir(), "fav_" + domain + ".png");

                    java.io.FileOutputStream out = new java.io.FileOutputStream(iconFile);
                    icon.compress(Bitmap.CompressFormat.PNG, 100, out);
                    out.flush();
                    out.close();

                    pageInfoListener.onPageIconChanged(iconFile.getAbsolutePath());

                    performCacheCleanup();

                } catch (Exception e) {
                    Log.e(TAG, "Failed to save favicon: " + e.getMessage());
                }
            }
        }

        @Override
        public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback,
                FileChooserParams fileChooserParams) {
            hideKeyboardNative();
            clearPendingFileChooser();

            if (filePathCallback == null || mainActivity == null) {
                return false;
            }

            Intent chooserIntent;
            try {
                chooserIntent = fileChooserParams != null ? fileChooserParams.createIntent() : null;
            } catch (Exception e) {
                chooserIntent = null;
            }
            if (chooserIntent == null) {
                chooserIntent = new Intent(Intent.ACTION_GET_CONTENT);
                chooserIntent.addCategory(Intent.CATEGORY_OPENABLE);
                chooserIntent.setType("*/*");
            }
            if (fileChooserParams != null && fileChooserParams.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                chooserIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }

            final int requestCode = allocateOsPermissionCode();
            activeFileChooserRequestCode = requestCode;
            pendingFileChooserCallbacks.put(requestCode, filePathCallback);
            final Intent launchIntent = chooserIntent;

            mainActivity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        FragmentManager fm = mainActivity.getFragmentManager();
                        FileChooserFragment fragment = FileChooserFragment.newInstance(requestCode, launchIntent);
                        fm.beginTransaction()
                                .add(fragment, "NfsFileChooser_" + requestCode)
                                .commitAllowingStateLoss();
                    } catch (Exception e) {
                        Log.e(TAG, "Failed to launch file chooser: " + e.getMessage());
                        if (activeFileChooserRequestCode == requestCode) {
                            activeFileChooserRequestCode = -1;
                        }
                        ValueCallback<Uri[]> cb = pendingFileChooserCallbacks.remove(requestCode);
                        if (cb != null) {
                            try {
                                cb.onReceiveValue(null);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            });
            return true;
        }
    }

    public void executeDownload(String url, String userAgent, String contentDisposition, String mimetype) {
        if (url.startsWith("data:")) {
            handleDataUriDownload(mainActivity, url, mimetype);
            return;
        }

        if (url.startsWith("blob:")) {
            String js = "javascript:(function() {" +
                    "fetch('" + url + "')" +
                    ".then(res => res.blob())" +
                    ".then(blob => {" +
                    "    var reader = new FileReader();" +
                    "    reader.readAsDataURL(blob);" +
                    "    reader.onloadend = function() {" +
                    "        NfsBridge.processBlobDownload(reader.result, '" + mimetype + "');" +
                    "    }" +
                    "});" +
                    "})();";
            evaluateJavascript(js);
            return;
        }

        try {
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setMimeType(mimetype);
            String fileName = URLUtil.guessFileName(url, contentDisposition, mimetype);
            request.setTitle(fileName);
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);

            DownloadManager dm = (DownloadManager) mainActivity.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm != null) {
                long downloadId = dm.enqueue(request);
                trackDownloadProgress(dm, downloadId, fileName);
            }
        } catch (Exception e) {
            Log.e(TAG, "Standard Download failed: " + e.getMessage());
        }
    }

    private class NfsDownloadListener implements DownloadListener {
        @Override
        public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype,
                long contentLength) {
            if (downloadRequestedListener != null) {
                downloadRequestedListener.onDownloadRequested(url, userAgent, contentDisposition, mimetype);
            }
        }
    }

    private void trackDownloadProgress(final DownloadManager dm, final long downloadId, final String fileName) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean downloading = true;
                while (downloading) {
                    DownloadManager.Query q = new DownloadManager.Query();
                    q.setFilterById(downloadId);
                    android.database.Cursor cursor = dm.query(q);

                    if (cursor != null && cursor.moveToFirst()) {
                        @SuppressLint("Range")
                        int bytesDownloaded = cursor
                                .getInt(cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                        @SuppressLint("Range")
                        int bytesTotal = cursor
                                .getInt(cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                        @SuppressLint("Range")
                        int status = cursor.getInt(cursor.getColumnIndex(DownloadManager.COLUMN_STATUS));

                        if (status == DownloadManager.STATUS_SUCCESSFUL
                                || status == DownloadManager.STATUS_FAILED) {
                            downloading = false;
                        }

                        if (bytesTotal > 0) {
                            final int progress = (int) ((bytesDownloaded * 100L) / bytesTotal);
                            if (downloadProgressListener != null) {
                                downloadProgressListener.onDownloadProgress(fileName, progress);
                            }
                        }
                        cursor.close();
                    }

                    try {
                        Thread.sleep(500);
                    } catch (Exception e) {
                        downloading = false;
                    }
                }
            }
        }).start();
    }

    private void handleDataUriDownload(Context context, String url, String mimeType) {
        try {
            String base64Data = url.substring(url.indexOf(",") + 1);
            byte[] fileBytes;

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                fileBytes = java.util.Base64.getDecoder().decode(base64Data);
            } else {
                fileBytes = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT);
            }

            String extension = mimeType.substring(mimeType.indexOf("/") + 1);
            if (extension.contains(";"))
                extension = extension.split(";")[0];

            String fileName = "Download_" + System.currentTimeMillis() + "." + extension;

            java.io.File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            java.io.File newFile = new java.io.File(downloadsDir, fileName);

            java.io.FileOutputStream os = new java.io.FileOutputStream(newFile);
            os.write(fileBytes);
            os.close();

            if (downloadProgressListener != null) {
                downloadProgressListener.onDownloadProgress(fileName, 100);
            }

        } catch (Exception e) {
            Log.e(TAG, "Data URI Download failed: " + e.getMessage());
        }
    }

    private class NfsJSBridge {
        @JavascriptInterface
        public void requestKeyboard() {
            Activity activity = (Activity) keyboardProxy.getContext();
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (!pendingFileChooserCallbacks.isEmpty()) {
                        return;
                    }
                    keyboardActive = true;
                    keyboardProxy.setFocusable(true);
                    keyboardProxy.setFocusableInTouchMode(true);
                    boolean alreadyFocused = keyboardProxy.hasFocus();
                    if (!alreadyFocused) {
                        keyboardProxy.requestFocus();
                    }
                    InputMethodManager imm = (InputMethodManager) activity
                            .getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) {
                        if (!alreadyFocused) {
                            imm.restartInput(keyboardProxy);
                        }
                        imm.showSoftInput(keyboardProxy, InputMethodManager.SHOW_IMPLICIT);
                    }
                }
            });
        }

        @JavascriptInterface
        public void hideKeyboard() {
            hideKeyboardNative();
        }

        @JavascriptInterface
        public void processBlobDownload(String base64Data, String mimeType) {
            mainActivity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    handleDataUriDownload(mainActivity, base64Data, mimeType);
                }
            });
        }

    }

    private static class WindowInsetsHelper {
        @android.annotation.TargetApi(android.os.Build.VERSION_CODES.R)
        static android.view.WindowInsets getConsumed() {
            return android.view.WindowInsets.CONSUMED;
        }
    }

    public interface OnFrameReadyListener {
        void onFrameReady();
    }

    private volatile OnFrameReadyListener frameReadyListener;

    public void setOnFrameReadyListener(OnFrameReadyListener listener) {
        this.frameReadyListener = listener;
        boolean pending;
        synchronized (this) {
            pending = isUpdated;
        }
        if (listener != null && pending) {
            listener.onFrameReady();
        }
    }

    public interface OnProgressListener {
        void onProgress(int progress);
    }

    private OnProgressListener progressListener;

    public void setOnProgressListener(OnProgressListener listener) {
        this.progressListener = listener;
    }

    public interface OnDownloadRequestedListener {
        void onDownloadRequested(String url, String userAgent, String contentDisposition, String mimetype);
    }

    private OnDownloadRequestedListener downloadRequestedListener;

    public void setOnDownloadRequestedListener(OnDownloadRequestedListener listener) {
        this.downloadRequestedListener = listener;
    }

    public interface OnDownloadProgressListener {
        void onDownloadProgress(String fileName, int progress);
    }

    private OnDownloadProgressListener downloadProgressListener;

    public void setOnDownloadProgressListener(OnDownloadProgressListener listener) {
        this.downloadProgressListener = listener;
    }

    public interface OnFullScreenListener {
        void onFullScreenEnter();

        void onFullScreenExit();
    }

    private OnFullScreenListener fullScreenListener;

    public void setOnFullScreenListener(OnFullScreenListener listener) {
        this.fullScreenListener = listener;
    }

    public interface OnContextMenuRequestedListener {
        void onContextMenuRequested(int hitType, String extra);
    }

    private OnContextMenuRequestedListener contextMenuListener;

    public void setOnContextMenuRequestedListener(OnContextMenuRequestedListener listener) {
        this.contextMenuListener = listener;
    }

    public interface OnPageInfoListener {
        void onPageUrlChanged(String url);

        void onPageIconChanged(String iconPath);
    }

    private OnPageInfoListener pageInfoListener;

    public void setOnPageInfoListener(OnPageInfoListener listener) {
        this.pageInfoListener = listener;
    }

    public interface OnNewTabRequestedListener {
        void onNewTabRequested(String url);
    }

    private OnNewTabRequestedListener newTabListener;

    public void setOnNewTabRequestedListener(OnNewTabRequestedListener listener) {
        this.newTabListener = listener;
    }

    public interface OnPermissionRequestedListener {
        void onPermissionRequested(int requestId, String origin, String resources);

        void onPermissionResult(int requestId, String origin, String grantedResources, String deniedResources);

        void onPermissionRequestCanceled(int requestId);
    }

    private OnPermissionRequestedListener permissionListener;

    public void setOnPermissionRequestedListener(OnPermissionRequestedListener listener) {
        this.permissionListener = listener;
    }

    public void grantPermission(final int requestId, final String resourcesCsv, final boolean retain) {
        final PendingWebPermission pending;
        synchronized (pendingPermissionsLock) {
            pending = pendingWebPermissions.get(requestId);
            if (pending == null || pending.canceled || pending.inFlight) {
                return;
            }
            pending.inFlight = true;
        }

        if (pending.isGeolocation()) {
            if (!isGeolocationAllowed(resourcesCsv)) {
                finalizeGeolocationPermission(pending, false, retain);
                return;
            }
            if (hasAnyGeolocationOsPermission()) {
                finalizeGeolocationPermission(pending, true, retain);
                return;
            }
            requestAndroidPermissions(
                    new String[] { Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION },
                    new OsPermissionCallback() {
                        @Override
                        public void onResult() {
                            finalizeGeolocationPermission(pending, hasAnyGeolocationOsPermission(), retain);
                        }
                    });
            return;
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            removePendingPermission(pending);
            return;
        }

        final String[] browserAllowedRaw = resolveGrantedResources(pending.requestedRawResources, resourcesCsv);
        if (browserAllowedRaw.length == 0) {
            finalizePermissionRequest(pending, new String[0]);
            return;
        }

        final String[] missingOsPermissions = collectMissingOsPermissions(browserAllowedRaw);
        if (missingOsPermissions.length == 0) {
            finalizePermissionRequest(pending, browserAllowedRaw);
            return;
        }

        requestAndroidPermissions(missingOsPermissions, new OsPermissionCallback() {
            @Override
            public void onResult() {
                finalizePermissionRequest(pending, browserAllowedRaw);
            }
        });
    }

    public void denyPermission(final int requestId, final boolean retain) {
        final PendingWebPermission pending;
        synchronized (pendingPermissionsLock) {
            pending = pendingWebPermissions.get(requestId);
            if (pending == null || pending.canceled || pending.inFlight) {
                return;
            }
            pending.inFlight = true;
        }

        if (pending.isGeolocation()) {
            finalizeGeolocationPermission(pending, false, retain);
        } else {
            finalizePermissionRequest(pending, new String[0]);
        }
    }

    private void removePendingPermission(PendingWebPermission pending) {
        synchronized (pendingPermissionsLock) {
            pendingWebPermissions.remove(pending.requestId);
            if (pending.permissionRequest != null) {
                permissionRequestIndex.remove(pending.permissionRequest);
            }
            if (pending.isGeolocation()) {
                activeGeolocationRequestIds.remove(Integer.valueOf(pending.requestId));
            }
        }
    }

    private void finalizeGeolocationPermission(final PendingWebPermission pending, final boolean allow,
            final boolean retain) {
        synchronized (pendingPermissionsLock) {
            if (pending.canceled) {
                return;
            }
            pendingWebPermissions.remove(pending.requestId);
            activeGeolocationRequestIds.remove(Integer.valueOf(pending.requestId));
        }

        runOnWebViewThread(new Runnable() {
            @Override
            public void run() {
                try {
                    pending.geoCallback.invoke(pending.origin, allow, retain);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to handle geolocation permission: " + e.getMessage());
                }
            }
        });

        if (permissionListener != null) {
            permissionListener.onPermissionResult(
                    pending.requestId,
                    pending.origin,
                    allow ? "geolocation" : "",
                    allow ? "" : "geolocation");
        }
    }

    private void finalizePermissionRequest(final PendingWebPermission pending, final String[] browserAllowedRaw) {
        synchronized (pendingPermissionsLock) {
            if (pending.canceled) {
                return;
            }
            pendingWebPermissions.remove(pending.requestId);
            if (pending.permissionRequest != null) {
                permissionRequestIndex.remove(pending.permissionRequest);
            }
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP || pending.permissionRequest == null) {
            return;
        }

        Set<String> browserAllowedSet = new HashSet<>();
        for (String raw : browserAllowedRaw) {
            browserAllowedSet.add(raw);
        }

        List<String> grantedList = new ArrayList<>();
        List<String> deniedList = new ArrayList<>();
        if (pending.requestedRawResources != null) {
            for (String raw : pending.requestedRawResources) {
                if (browserAllowedSet.contains(raw) && hasOsPermissionForRawResource(raw)) {
                    grantedList.add(raw);
                } else {
                    deniedList.add(raw);
                }
            }
        }

        final String[] toGrant = grantedList.toArray(new String[0]);
        final String[] toDeny = deniedList.toArray(new String[0]);

        runOnWebViewThread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (toGrant.length > 0) {
                        pending.permissionRequest.grant(toGrant);
                    } else {
                        pending.permissionRequest.deny();
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Failed to handle permission request: " + e.getMessage());
                }
            }
        });

        if (permissionListener != null) {
            permissionListener.onPermissionResult(
                    pending.requestId,
                    pending.origin,
                    serializePermissionResources(toGrant),
                    serializePermissionResources(toDeny));
        }
    }

    private boolean hasAndroidPermission(String permission) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || mainActivity == null) {
            return true;
        }
        return mainActivity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasAnyGeolocationOsPermission() {
        return hasAndroidPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                || hasAndroidPermission(Manifest.permission.ACCESS_COARSE_LOCATION);
    }

    private String getRequiredOsPermissionForRawResource(String rawResource) {
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(rawResource)) {
            return Manifest.permission.CAMERA;
        }
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(rawResource)) {
            return Manifest.permission.RECORD_AUDIO;
        }
        return null;
    }

    private boolean hasOsPermissionForRawResource(String rawResource) {
        String osPermission = getRequiredOsPermissionForRawResource(rawResource);
        return osPermission == null || hasAndroidPermission(osPermission);
    }

    private String[] collectMissingOsPermissions(String[] rawResources) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || rawResources == null) {
            return new String[0];
        }
        List<String> missing = new ArrayList<>();
        for (String raw : rawResources) {
            String osPerm = getRequiredOsPermissionForRawResource(raw);
            if (osPerm != null && !hasAndroidPermission(osPerm) && !missing.contains(osPerm)) {
                missing.add(osPerm);
            }
        }
        return missing.toArray(new String[0]);
    }

    private interface OsPermissionCallback {
        void onResult();
    }

    private static final int OS_PERMISSION_CODE_MIN = 10000;
    private static final int OS_PERMISSION_CODE_MAX = 60000;
    private static final AtomicInteger nextOsPermissionCode = new AtomicInteger(OS_PERMISSION_CODE_MIN);
    private static final Map<Integer, OsPermissionCallback> pendingOsPermissionCallbacks = new ConcurrentHashMap<>();

    private static int allocateOsPermissionCode() {
        while (true) {
            int current = nextOsPermissionCode.get();
            int next = current >= OS_PERMISSION_CODE_MAX ? OS_PERMISSION_CODE_MIN : current + 1;
            if (nextOsPermissionCode.compareAndSet(current, next)) {
                return current;
            }
        }
    }

    private void requestAndroidPermissions(final String[] permissions, final OsPermissionCallback callback) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || mainActivity == null
                || permissions == null || permissions.length == 0) {
            callback.onResult();
            return;
        }

        final int osRequestCode = allocateOsPermissionCode();
        pendingOsPermissionCallbacks.put(osRequestCode, callback);

        mainActivity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    FragmentManager fm = mainActivity.getFragmentManager();
                    PermissionFragment fragment = PermissionFragment.newInstance(osRequestCode, permissions);
                    fm.beginTransaction()
                            .add(fragment, "NfsPerm_" + osRequestCode)
                            .commitAllowingStateLoss();
                } catch (Exception e) {
                    Log.e(TAG, "Failed to launch OS permission prompt: " + e.getMessage());
                    OsPermissionCallback cb = pendingOsPermissionCallbacks.remove(osRequestCode);
                    if (cb != null) {
                        cb.onResult();
                    }
                }
            }
        });
    }

    @SuppressWarnings("deprecation")
    @TargetApi(Build.VERSION_CODES.M)
    public static class PermissionFragment extends Fragment {
        private static final String ARG_REQUEST_CODE = "request_code";
        private static final String ARG_PERMISSIONS = "permissions";

        public PermissionFragment() {
        }

        static PermissionFragment newInstance(int requestCode, String[] permissions) {
            PermissionFragment fragment = new PermissionFragment();
            Bundle args = new Bundle();
            args.putInt(ARG_REQUEST_CODE, requestCode);
            args.putStringArray(ARG_PERMISSIONS, permissions);
            fragment.setArguments(args);
            return fragment;
        }

        @Override
        public void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            if (savedInstanceState == null && getArguments() != null) {
                int requestCode = getArguments().getInt(ARG_REQUEST_CODE, -1);
                String[] permissions = getArguments().getStringArray(ARG_PERMISSIONS);
                if (requestCode != -1 && permissions != null && permissions.length > 0) {
                    requestPermissions(permissions, requestCode);
                } else {
                    dismissSelf();
                }
            }
        }

        @Override
        public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults);
            dismissSelf();
            OsPermissionCallback cb = pendingOsPermissionCallbacks.remove(requestCode);
            if (cb != null) {
                cb.onResult();
            }
        }

        private void dismissSelf() {
            try {
                FragmentManager fm = getFragmentManager();
                if (fm != null) {
                    fm.beginTransaction().remove(this).commitAllowingStateLoss();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static final Map<Integer, ValueCallback<Uri[]>> pendingFileChooserCallbacks = new ConcurrentHashMap<>();

    private void clearPendingFileChooser() {
        int code = activeFileChooserRequestCode;
        activeFileChooserRequestCode = -1;
        if (code != -1) {
            ValueCallback<Uri[]> cb = pendingFileChooserCallbacks.remove(code);
            if (cb != null) {
                try {
                    cb.onReceiveValue(null);
                } catch (Exception ignored) {
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    public static class FileChooserFragment extends Fragment {
        private static final String ARG_REQUEST_CODE = "request_code";
        private static final String ARG_INTENT = "chooser_intent";
        private int requestCode = -1;
        private boolean resultDelivered = false;

        public FileChooserFragment() {
        }

        static FileChooserFragment newInstance(int requestCode, Intent chooserIntent) {
            FileChooserFragment fragment = new FileChooserFragment();
            Bundle args = new Bundle();
            args.putInt(ARG_REQUEST_CODE, requestCode);
            args.putParcelable(ARG_INTENT, chooserIntent);
            fragment.setArguments(args);
            return fragment;
        }

        @Override
        public void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            if (savedInstanceState == null && getArguments() != null) {
                requestCode = getArguments().getInt(ARG_REQUEST_CODE, -1);
                Intent chooserIntent = getArguments().getParcelable(ARG_INTENT);
                if (requestCode != -1 && chooserIntent != null) {
                    try {
                        startActivityForResult(chooserIntent, requestCode);
                    } catch (Exception e) {
                        deliverResult(requestCode, null);
                        dismissSelf();
                    }
                } else {
                    deliverResult(requestCode, null);
                    dismissSelf();
                }
            }
        }

        @Override
        public void onActivityResult(int reqCode, int resultCode, Intent data) {
            super.onActivityResult(reqCode, resultCode, data);
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                ClipData clipData = data.getClipData();
                if (clipData != null && clipData.getItemCount() > 0) {
                    results = new Uri[clipData.getItemCount()];
                    for (int i = 0; i < clipData.getItemCount(); i++) {
                        results[i] = clipData.getItemAt(i).getUri();
                    }
                } else {
                    results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                }
            }
            deliverResult(reqCode, results);
            dismissSelf();
        }

        @Override
        public void onDestroy() {
            super.onDestroy();
            if (!resultDelivered && requestCode != -1) {
                deliverResult(requestCode, null);
            }
        }

        private void deliverResult(int code, Uri[] uris) {
            resultDelivered = true;
            ValueCallback<Uri[]> cb = pendingFileChooserCallbacks.remove(code);
            if (cb != null) {
                try {
                    cb.onReceiveValue(uris);
                } catch (Exception ignored) {
                }
            }
        }

        private void dismissSelf() {
            try {
                FragmentManager fm = getFragmentManager();
                if (fm != null) {
                    fm.beginTransaction().remove(this).commitAllowingStateLoss();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private void clearPendingPermissions() {
        List<PendingWebPermission> toDeny;
        synchronized (pendingPermissionsLock) {
            toDeny = new ArrayList<>(pendingWebPermissions.values());
            for (PendingWebPermission pending : toDeny) {
                pending.canceled = true;
            }
            pendingWebPermissions.clear();
            permissionRequestIndex.clear();
            activeGeolocationRequestIds.clear();
        }
        for (PendingWebPermission pending : toDeny) {
            if (pending.isGeolocation()) {
                try {
                    pending.geoCallback.invoke(pending.origin, false, false);
                } catch (Exception ignored) {
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && pending.permissionRequest != null) {
                try {
                    pending.permissionRequest.deny();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void runOnWebViewThread(Runnable action) {
        if (webView != null) {
            webView.post(action);
        } else if (mainActivity != null) {
            mainActivity.runOnUiThread(action);
        }
    }

    private static String normalizePermissionResource(String rawResource) {
        if (rawResource == null) {
            return "";
        }
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(rawResource)) {
            return "camera";
        }
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(rawResource)) {
            return "microphone";
        }
        if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(rawResource)) {
            return "protected_media";
        }
        if (PermissionRequest.RESOURCE_MIDI_SYSEX.equals(rawResource)) {
            return "midi";
        }
        return rawResource;
    }

    private static String serializePermissionResources(String[] rawResources) {
        if (rawResources == null || rawResources.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String rawResource : rawResources) {
            String normalized = normalizePermissionResource(rawResource);
            if (normalized.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(",");
            }
            sb.append(normalized);
        }
        return sb.toString();
    }

    private static String toRawPermissionResource(String token) {
        if (token == null) {
            return "";
        }
        String trimmed = token.trim();
        String lower = trimmed.toLowerCase(Locale.US);
        if ("camera".equals(lower) || "video_capture".equals(lower)) {
            return PermissionRequest.RESOURCE_VIDEO_CAPTURE;
        }
        if ("microphone".equals(lower) || "mic".equals(lower) || "audio_capture".equals(lower)) {
            return PermissionRequest.RESOURCE_AUDIO_CAPTURE;
        }
        if ("protected_media".equals(lower) || "protected_media_id".equals(lower)) {
            return PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID;
        }
        if ("midi".equals(lower) || "midi_sysex".equals(lower)) {
            return PermissionRequest.RESOURCE_MIDI_SYSEX;
        }
        return trimmed;
    }

    private static String[] resolveGrantedResources(String[] requestedResources, String resourcesCsv) {
        if (requestedResources == null) {
            return new String[0];
        }
        if (resourcesCsv == null || resourcesCsv.trim().isEmpty()) {
            return requestedResources;
        }
        Set<String> wanted = new HashSet<>();
        for (String part : resourcesCsv.split(",")) {
            String raw = toRawPermissionResource(part);
            if (!raw.isEmpty()) {
                wanted.add(raw);
            }
        }
        List<String> granted = new ArrayList<>();
        for (String req : requestedResources) {
            if (wanted.contains(req)) {
                granted.add(req);
            }
        }
        return granted.toArray(new String[0]);
    }

    private static boolean isGeolocationAllowed(String resourcesCsv) {
        if (resourcesCsv == null || resourcesCsv.trim().isEmpty()) {
            return true;
        }
        for (String part : resourcesCsv.split(",")) {
            if ("geolocation".equalsIgnoreCase(part.trim())) {
                return true;
            }
        }
        return false;
    }

    private static final int MAX_CACHED_ICONS = 50;

    private String getDomainName(String url) {
        if (url == null)
            return "default";
        try {
            android.net.Uri uri = android.net.Uri.parse(url);
            String host = uri.getHost();
            return host != null ? host : "default";
        } catch (Exception e) {
            return "default";
        }
    }

    private void performCacheCleanup() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File cacheDir = mainActivity.getCacheDir();
                    File[] files = cacheDir.listFiles(new java.io.FilenameFilter() {
                        @Override
                        public boolean accept(File dir, String name) {
                            return name.endsWith(".png") && name.startsWith("fav_");
                        }
                    });

                    if (files != null && files.length > MAX_CACHED_ICONS) {
                        java.util.Arrays.sort(files, new java.util.Comparator<File>() {
                            public int compare(File f1, File f2) {
                                return Long.compare(f1.lastModified(), f2.lastModified());
                            }
                        });

                        int filesToDelete = files.length - MAX_CACHED_ICONS;
                        for (int i = 0; i < filesToDelete; i++) {
                            files[i].delete();
                        }
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Cache cleanup failed: " + e.getMessage());
                }
            }
        }).start();
    }

}
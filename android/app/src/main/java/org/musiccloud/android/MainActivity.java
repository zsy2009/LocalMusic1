package org.musiccloud.android;

import android.animation.ValueAnimator;
import android.content.res.Configuration;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;

public final class MainActivity extends AppCompatActivity {
    private static final String NATIVE_PUBLIC_IP_PATH = "/api/android/public-ip";
    private static final String MOTION_PREFERENCE = "ui_effects";
    private static final String THEME_PREFERENCE = "theme_color";
    private static final String PAGE_ERROR = "请检查网络连接，然后重试。";
    private static final String TLS_ERROR = "服务器证书验证失败，请稍后重试。";
    private static final long PAGE_LOAD_TIMEOUT = 15_000;
    private static final long RETRY_DELAY = 750;
    private static final int MAX_PAGE_FAILURES = 2;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable pageTimeout = this::pageTimedOut;
    private final Runnable pageRetry = this::retryPendingPage;

    private FrameLayout root;
    private ThemeColors theme;
    private ConnectionScreens screens;
    private WebFileActions webFiles;
    private BrowserPlayback playback;
    private NetworkChanges networkChanges;
    private OnBackPressedCallback backNavigation;
    private WebView player;
    private View pageCover;
    private boolean visible;
    private boolean pageOpened;
    private int pageFailures;
    private String loadingPage;
    private String retryUrl;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        root = new FrameLayout(this);
        refreshTheme();
        screens = new ConnectionScreens(this, this::motionEnabled, this::themeColor);
        webFiles = new WebFileActions(this);
        playback = new BrowserPlayback(this);
        networkChanges = new NetworkChanges(this, ui, this::networkAvailable);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), root);
        boolean light = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                != Configuration.UI_MODE_NIGHT_YES;
        bars.setAppearanceLightStatusBars(light);
        bars.setAppearanceLightNavigationBars(light);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets inner = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            view.setPadding(inner.left, inner.top, inner.right, inner.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        setContentView(root);
        backNavigation = new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                WebView web = player;
                if (web == null || pageCover != null) {
                    leaveActivity();
                    return;
                }
                web.evaluateJavascript("typeof window.musicCloudAndroidBack === 'function' && window.musicCloudAndroidBack()", result -> {
                    if (web == player && !"true".equals(result)) leaveActivity();
                });
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backNavigation);
        showPlayer();
    }

    private void leaveActivity() {
        backNavigation.setEnabled(false);
        getOnBackPressedDispatcher().onBackPressed();
        backNavigation.setEnabled(true);
    }

    private boolean motionEnabled() {
        return getPreferences(MODE_PRIVATE).getBoolean(MOTION_PREFERENCE, false)
                && ValueAnimator.areAnimatorsEnabled();
    }

    private void sendSystemMotionPreference(WebView web) {
        web.evaluateJavascript("if (typeof window.musicCloudAndroidSetReducedMotion === 'function') "
                + "window.musicCloudAndroidSetReducedMotion(" + !ValueAnimator.areAnimatorsEnabled() + ");", null);
    }

    private int themeColor(int role) {
        return theme.color(role);
    }

    private void refreshTheme() {
        theme = new ThemeColors(this, getPreferences(MODE_PRIVATE).getString(THEME_PREFERENCE, ThemeColors.SYSTEM));
        int surface = themeColor(R.color.music_surface);
        root.setBackgroundColor(surface);
        if (pageCover != null) pageCover.setBackgroundColor(surface);
        if (player != null) {
            player.setBackgroundColor(surface);
            player.evaluateJavascript("window.musicCloudAndroidSetSystemAccent?.("
                    + JSONObject.quote(theme.systemAccent()) + ")", null);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        refreshTheme();
        if (player != null) sendSystemMotionPreference(player);
        refreshPublicIp();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        playback.setVisible(true);
        if (retryUrl != null) {
            ui.post(pageRetry);
        } else if (loadingPage != null) {
            trackPage(loadingPage);
        }
    }

    @Override protected void onStop() {
        visible = false;
        ui.removeCallbacks(pageTimeout);
        ui.removeCallbacks(pageRetry);
        playback.setVisible(false);
        super.onStop();
    }

    private void networkAvailable() {
        if (!visible) return;
        refreshPublicIp();
        if (retryUrl != null) {
            ui.removeCallbacks(pageRetry);
            ui.post(pageRetry);
        }
    }

    private void refreshPublicIp() {
        if (player != null) player.evaluateJavascript("window.musicCloudAndroidRefreshIp?.()", null);
    }

    private void showPlayer() {
        releasePlayer();
        root.removeAllViews();
        WebView web = new WebView(this);
        player = web;
        web.setBackgroundColor(themeColor(R.color.music_surface));
        WebSettings config = web.getSettings();
        config.setJavaScriptEnabled(true);
        config.setDomStorageEnabled(true);
        config.setAllowFileAccess(false);
        config.setAllowContentAccess(false);
        config.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        config.setMediaPlaybackRequiresUserGesture(false);
        config.setUserAgentString(config.getUserAgentString() + " MusicCloudAndroid/3");
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(config, false);
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(web, "MusicCloudPlayback", Collections.singleton(MusicCloudEndpoint.ORIGIN),
                    (view, message, origin, mainFrame, reply) -> {
                        if (view != player || !mainFrame || !MusicCloudEndpoint.matches(origin) || message.getData() == null) return;
                        try {
                            playback.message(message.getData(), reply);
                        } catch (JSONException ignored) { }
                    });
            WebViewCompat.addWebMessageListener(web, "MusicCloudNative", Collections.singleton(MusicCloudEndpoint.ORIGIN),
                    (view, message, origin, mainFrame, reply) -> {
                        if (view != player || !mainFrame || !MusicCloudEndpoint.matches(origin)) return;
                        try {
                            JSONObject action = new JSONObject(message.getData());
                            if ("ui-effects".equals(action.optString("type"))) {
                                if (action.opt("enabled") instanceof Boolean enabled) {
                                    getPreferences(MODE_PRIVATE).edit().putBoolean(MOTION_PREFERENCE, enabled).apply();
                                    sendSystemMotionPreference(view);
                                }
                            } else if ("theme-color".equals(action.optString("type"))) {
                                String choice = action.optString("choice");
                                if (ThemeColors.validChoice(choice)) {
                                    getPreferences(MODE_PRIVATE).edit().putString(THEME_PREFERENCE, choice).apply();
                                    refreshTheme();
                                }
                            } else webFiles.message(action, reply);
                        } catch (JSONException | NullPointerException error) {
                            reply.postMessage("error");
                        }
                    });
        }
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> result, FileChooserParams params) {
                return view == player && webFiles.chooseFile(result, params);
            }

            @Override public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new MaterialAlertDialogBuilder(MainActivity.this).setMessage(message)
                        .setPositiveButton(android.R.string.ok, (dialog, which) -> result.confirm())
                        .setOnCancelListener(dialog -> result.cancel()).show();
                return true;
            }

            @Override public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new MaterialAlertDialogBuilder(MainActivity.this).setMessage(message)
                        .setPositiveButton(android.R.string.ok, (dialog, which) -> result.confirm())
                        .setNegativeButton(android.R.string.cancel, (dialog, which) -> result.cancel())
                        .setOnCancelListener(dialog -> result.cancel()).show();
                return true;
            }

            @Override public boolean onJsPrompt(WebView view, String url, String message, String value, JsPromptResult result) {
                EditText input = new EditText(MainActivity.this);
                input.setText(value);
                FrameLayout field = new FrameLayout(MainActivity.this);
                int side = (int) (24 * getResources().getDisplayMetrics().density);
                field.setPadding(side, 0, side, 0);
                field.addView(input, new FrameLayout.LayoutParams(-1, -2));
                new MaterialAlertDialogBuilder(MainActivity.this).setMessage(message).setView(field)
                        .setPositiveButton(android.R.string.ok, (dialog, which) -> result.confirm(input.getText().toString()))
                        .setNegativeButton(android.R.string.cancel, (dialog, which) -> result.cancel())
                        .setOnCancelListener(dialog -> result.cancel()).show();
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri address = request.getUrl();
                if (!request.isForMainFrame() && "GET".equals(request.getMethod())
                        && NATIVE_PUBLIC_IP_PATH.equals(address.getEncodedPath()) && MusicCloudEndpoint.matches(address)) {
                    return PublicIpLookup.response();
                }
                return null;
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri address = request.getUrl();
                return !MusicCloudEndpoint.matches(address) || "/.musiccloud/settings".equals(address.getPath());
            }

            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (view != player) return;
                webFiles.detach();
                playback.detach();
                if (retryUrl == null && MusicCloudEndpoint.matches(Uri.parse(url))) trackPage(url);
            }

            @Override public void onPageCommitVisible(WebView view, String url) {
                if (view != player || retryUrl != null || !MusicCloudEndpoint.matches(Uri.parse(url))) return;
                loadingPage = null;
                ui.removeCallbacks(pageTimeout);
                pageOpened = true;
                pageFailures = 0;
                revealPage();
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (view != player || !request.isForMainFrame() || !MusicCloudEndpoint.matches(request.getUrl())) return;
                if (error.getErrorCode() == ERROR_FAILED_SSL_HANDSHAKE) showConnectionError(TLS_ERROR);
                else retryPage(view, request.getUrl());
            }

            @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse error) {
                if (request.isForMainFrame() && error.getStatusCode() >= 500) retryPage(view, request.getUrl());
            }

            @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
                if (error.getUrl() != null && MusicCloudEndpoint.matches(Uri.parse(error.getUrl()))) {
                    ui.post(() -> { if (view == player) showConnectionError(TLS_ERROR); });
                }
            }

            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view == player) showConnectionError("页面已关闭，请点「重试」。");
                return true;
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        coverPage();
        openPage(MusicCloudEndpoint.ORIGIN + "/");
    }

    private void openPage(String url) {
        trackPage(url);
        player.loadUrl(url);
    }

    private void trackPage(String url) {
        loadingPage = url;
        ui.removeCallbacks(pageTimeout);
        if (visible) ui.postDelayed(pageTimeout, PAGE_LOAD_TIMEOUT);
    }

    private void pageTimedOut() {
        if (player != null && loadingPage != null) retryPage(player, Uri.parse(loadingPage));
    }

    private void retryPage(WebView web, Uri url) {
        if (web != player || retryUrl != null || !MusicCloudEndpoint.matches(url)) return;
        loadingPage = null;
        ui.removeCallbacks(pageTimeout);
        if (++pageFailures >= MAX_PAGE_FAILURES) {
            showConnectionError(PAGE_ERROR);
            return;
        }
        retryUrl = url.toString();
        web.stopLoading();
        coverPage();
        if (visible) ui.postDelayed(pageRetry, RETRY_DELAY);
    }

    private void retryPendingPage() {
        if (!visible || player == null || retryUrl == null) return;
        String url = retryUrl;
        retryUrl = null;
        openPage(url);
    }

    private void coverPage() {
        if (pageCover != null) return;
        pageCover = screens.loading(pageOpened);
        player.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        root.addView(pageCover, new FrameLayout.LayoutParams(-1, -1));
    }

    private void revealPage() {
        if (pageCover == null) return;
        root.removeView(pageCover);
        pageCover = null;
        if (player != null) player.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    }

    private void showConnectionError(String error) {
        releasePlayer();
        root.removeAllViews();
        root.addView(screens.unavailable(error, this::showPlayer), new FrameLayout.LayoutParams(-1, -1));
    }

    private void releasePlayer() {
        ui.removeCallbacks(pageTimeout);
        ui.removeCallbacks(pageRetry);
        loadingPage = null;
        retryUrl = null;
        pageFailures = 0;
        pageOpened = false;
        revealPage();
        if (player != null) {
            webFiles.detach();
            playback.detach();
            WebView old = player;
            player = null;
            if (old.getParent() instanceof ViewGroup parent) parent.removeView(old);
            old.destroy();
        }
    }

    @Override protected void onDestroy() {
        networkChanges.close();
        releasePlayer();
        webFiles.close();
        super.onDestroy();
    }
}

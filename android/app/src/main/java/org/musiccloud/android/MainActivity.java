package org.musiccloud.android;

import android.animation.ValueAnimator;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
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
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.jcraft.jsch.JSchException;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends AppCompatActivity {
    private static final String NATIVE_SETTINGS_PATH = "/.musiccloud/settings";
    private static final String NATIVE_PUBLIC_IP_PATH = "/api/android/public-ip";
    private static final String MOTION_PREFERENCE = "ui_effects";
    private static final String THEME_PREFERENCE = "theme_color";
    private static final String DISCONNECTED = "连接不上 MusicCloud，请检查手机网络后重试。";
    private static final String TLS_ERROR = "HTTPS 证书校验失败，请向发安装包的人确认。";
    private static final String NEEDS_ACTIVATION = "请先安装管理员提供的开通 APK 并完成开通，再覆盖安装此更新。";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private FrameLayout root;
    private ThemeColors theme;
    private ConnectionScreens screens;
    private WebFileActions webFiles;
    private BrowserPlayback playback;
    private NetworkChanges networkChanges;
    private View connectionScreen;
    private TextView connectionNotice;
    private OnBackPressedCallback backNavigation;
    private Activation activation;
    private Activation.Settings settings;
    private MusicCloudProxy connection;
    private WebView player;
    private boolean activated;
    private boolean busy;
    private boolean destroyed;
    private boolean visible;
    private boolean retryStartup;
    private boolean checkingConnection;
    private int failedChecks;
    private int pageFailures;
    private String failedPage;

    private final Runnable watchConnection = this::checkConnection;
    private final Runnable showReconnecting = () -> {
        if (visible && (checkingConnection || failedChecks > 0)) showConnectionNotice();
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        screens = new ConnectionScreens(this, this::motionEnabled, this::themeColor);
        webFiles = new WebFileActions(this);
        playback = new BrowserPlayback(this);
        networkChanges = new NetworkChanges(this, ui, this::networkAvailable);
        root = new FrameLayout(this);
        refreshTheme();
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
                if (connectionScreen != null) {
                    closeAdvanced();
                } else if (player != null) {
                    WebView web = player;
                    web.evaluateJavascript("typeof window.musicCloudAndroidBack === 'function' && window.musicCloudAndroidBack()", result -> {
                        if (web == player && !"true".equals(result)) leaveActivity();
                    });
                } else leaveActivity();
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backNavigation);
        try {
            activation = new Activation(this);
        } catch (IOException | JSONException | IllegalArgumentException error) {
            showPanel("这份 APK 缺少有效的开通配置，请向发安装包的人确认。", false, false);
            return;
        }
        if (activation.hasSaved()) {
            connect(null);
        } else {
            showPanel(activation.canUnlock() ? "" : NEEDS_ACTIVATION, false, false);
        }
    }

    private void leaveActivity() {
        backNavigation.setEnabled(false);
        getOnBackPressedDispatcher().onBackPressed();
        backNavigation.setEnabled(true);
    }

    private void connect(String enteredCode) {
        if (busy) return;
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            showPanel("请更新手机的 Android System WebView 或 Chrome，再打开 MusicCloud。", false, false);
            return;
        }
        busy = true;
        ui.removeCallbacks(watchConnection);
        if (!retryStartup) showPanel("", true, false);
        String hostOverride = activation.override("host");
        String portOverride = activation.override("port");
        Activation.Settings pending = settings;
        boolean wasActivated = activated || (enteredCode == null && activation.hasSaved());
        worker.execute(() -> {
            Activation.Settings ready;
            try {
                ready = enteredCode != null ? activation.unlock(enteredCode) :
                        (pending != null ? pending : activation.restore());
            } catch (GeneralSecurityException | IllegalArgumentException error) {
                if (!activation.canUnlock()) {
                    finishError(null, false, NEEDS_ACTIVATION, false);
                    return;
                }
                finishError(pending, wasActivated, enteredCode == null
                        ? "保存的开通信息已失效，请重新输入开通码。"
                        : "开通码有误，请向发安装包的人确认。", enteredCode == null);
                return;
            } catch (JSONException | IOException error) {
                finishError(pending, wasActivated, "开通配置无法读取，请向发安装包的人确认。",
                        enteredCode == null && activation.canUnlock());
                return;
            }
            if (ready == null) {
                boolean canUnlock = activation.canUnlock();
                finishError(null, false, canUnlock ? "请重新输入开通码。" : NEEDS_ACTIVATION, canUnlock);
                return;
            }
            String host = hostOverride.isEmpty() ? ready.ipv4 : hostOverride;
            int port = portOverride.isEmpty() ? ready.sshPort : Integer.parseInt(portOverride);
            MusicCloudProxy opened;
            try {
                opened = MusicCloudProxy.open(ready, host, port);
            } catch (MusicCloudProxy.AuthorizationError error) {
                finishError(ready, wasActivated, "这份授权无法使用，请向发安装包的人确认。", false);
                return;
            } catch (MusicCloudProxy.IdentityError error) {
                finishError(ready, wasActivated, "SSH 主机身份与安装包不符，请向发安装包的人确认。", false);
                return;
            } catch (IOException | JSchException error) {
                finishError(ready, wasActivated, MusicCloudProxy.isCertificateError(error) ? TLS_ERROR : DISCONNECTED, false);
                return;
            }
            try {
                if (!wasActivated) activation.save(ready);
            } catch (GeneralSecurityException | IOException error) {
                opened.close();
                finishError(ready, false, "无法在手机上保存开通信息，请重试。", false);
                return;
            }
            ui.post(() -> {
                if (destroyed) {
                    opened.close();
                    return;
                }
                settings = ready;
                activated = true;
                busy = false;
                retryStartup = false;
                failedChecks = 0;
                connection = opened;
                showPlayer(!wasActivated);
            });
        });
    }

    private void finishError(Activation.Settings pending, boolean wasActivated, String message, boolean forget) {
        ui.post(() -> {
            if (destroyed) return;
            if (forget) activation.clear();
            settings = forget ? null : pending;
            activated = !forget && wasActivated;
            busy = false;
            boolean wasRetrying = retryStartup;
            retryStartup = activated && message.equals(DISCONNECTED);
            if (!wasRetrying || !retryStartup) {
                showPanel(retryStartup ? "暂时连不上 MusicCloud，正在自动重试。" : message,
                        false, settings != null);
            }
            if (retryStartup) retryConnectionLater();
        });
    }

    private void showPanel(String message, boolean connecting, boolean retry) {
        connectionScreen = null;
        root.removeAllViews();
        boolean configured = activation != null && (activation.canUnlock() || connecting || retry);
        View panel = screens.activation(message, connecting, retry, configured, this::clipboardCode,
                code -> {
                    hideKeyboard();
                    connect(code);
                }, this::showAdvanced);
        root.addView(panel, new FrameLayout.LayoutParams(-1, -1));
        panel.requestFocus();
    }

    private String clipboardCode() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData data = clipboard == null ? null : clipboard.getPrimaryClip();
        if (data == null || data.getItemCount() == 0) return "";
        CharSequence content = data.getItemAt(0).getText();
        return content == null || content.length() > 160 ? "" : content.toString();
    }

    private void showAdvanced() {
        if (activation == null || busy || connectionScreen != null) return;
        String currentHost = activation.override("host");
        String currentPort = activation.override("port");
        hideKeyboard();
        connectionScreen = screens.connection(currentHost, currentPort, settings, this::closeAdvanced,
                (address, port) -> {
                    boolean changed = !address.equals(currentHost) || !port.equals(currentPort);
                    if (changed) activation.updateOverrides(address, port);
                    closeAdvanced();
                    if (changed && activated) {
                        if (player != null) {
                            playback.signOut();
                            stopPlayer();
                        }
                        retryStartup = false;
                        failedChecks = 0;
                        connect(null);
                    }
                });
        root.getChildAt(0).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        root.addView(connectionScreen, new FrameLayout.LayoutParams(-1, -1));
        connectionScreen.requestFocus();
        slideIn(connectionScreen, 1);
    }

    private void closeAdvanced() {
        if (connectionScreen == null) return;
        hideKeyboard();
        root.removeView(connectionScreen);
        connectionScreen = null;
        View previousScreen = root.getChildAt(0);
        previousScreen.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        slideIn(previousScreen, -1);
        if (retryStartup) scheduleConnectionCheck(100);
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

    private void refreshPublicIp() {
        if (player != null) player.evaluateJavascript("window.musicCloudAndroidRefreshIp?.()", null);
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        playback.setVisible(true);
        scheduleConnectionCheck(0);
    }

    @Override protected void onStop() {
        visible = false;
        ui.removeCallbacks(watchConnection);
        ui.removeCallbacks(showReconnecting);
        playback.setVisible(false);
        super.onStop();
    }

    private void slideIn(View view, int direction) {
        if (!motionEnabled()) return;
        float distance = 20 * getResources().getDisplayMetrics().density;
        if (view.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) distance = -distance;
        view.animate().cancel();
        view.setTranslationX(distance * direction);
        view.setAlpha(.76f);
        view.animate().translationX(0).alpha(1).setDuration(235)
                .setInterpolator(new DecelerateInterpolator()).start();
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }

    private void showPlayer(boolean firstActivation) {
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
        config.setUserAgentString(config.getUserAgentString() + " MusicCloudAndroid/2");
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(config, false);
        }
        String host = settings.httpsHost;
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(web, "MusicCloudPlayback", Collections.singleton("https://" + host),
                    (view, message, origin, mainFrame, reply) -> {
                        if (view != player || !mainFrame || !isMusicCloud(origin, host) || message.getData() == null) return;
                        try {
                            playback.message(message.getData(), reply);
                        } catch (JSONException ignored) { }
                    });
            WebViewCompat.addWebMessageListener(web, "MusicCloudNative", Collections.singleton("https://" + host),
                    (view, message, origin, mainFrame, reply) -> {
                        if (view != player || !mainFrame || !isMusicCloud(origin, host)) return;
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
                        && NATIVE_PUBLIC_IP_PATH.equals(address.getEncodedPath()) && isMusicCloud(address, host)) {
                    return PublicIpLookup.response();
                }
                return null;
            }

            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri address = request.getUrl();
                if (!isMusicCloud(address, host)) return true;
                if (request.isForMainFrame() && NATIVE_SETTINGS_PATH.equals(address.getPath())) {
                    showAdvanced();
                    return true;
                }
                return false;
            }

            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                if (view == player) {
                    webFiles.detach();
                    playback.detach();
                }
            }

            @Override public void onPageCommitVisible(WebView view, String url) {
                if (view == player && failedPage == null && isMusicCloud(Uri.parse(url), host)) pageFailures = 0;
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame() && view == player) {
                    retryPage(view, request.getUrl(), host);
                }
            }

            @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse error) {
                int status = error.getStatusCode();
                if (request.isForMainFrame() && status >= 502 && status <= 504) {
                    retryPage(view, request.getUrl(), host);
                }
            }

            @Override public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel();
                ui.post(() -> { if (view == player) showConnectionError(TLS_ERROR); });
            }

            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view == player) showConnectionError("页面已关闭，请点「重试」。");
                return true;
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        ProxyConfig proxy = new ProxyConfig.Builder().addProxyRule("http://127.0.0.1:" + connection.port())
                .removeImplicitRules().build();
        ProxyController.getInstance().setProxyOverride(proxy, getMainExecutorCompat(), () -> {
            if (player != web || destroyed) return;
            web.loadUrl("https://" + host + "/" + (firstActivation ? "?android-activation=1" : ""));
            scheduleConnectionCheck(1200);
        });
    }

    private void retryPage(WebView view, Uri url, String host) {
        if (view != player || !isMusicCloud(url, host)) return;
        failedPage = url.toString();
        if (failedChecks == 0) {
            scheduleConnectionCheck(pageFailures == 0 ? 0 : MusicCloudProxy.retryDelay(pageFailures - 1));
            pageFailures = Math.min(5, pageFailures + 1);
        }
    }

    private void scheduleConnectionCheck(long delay) {
        ui.removeCallbacks(watchConnection);
        if (visible && !destroyed) ui.postDelayed(watchConnection, delay);
    }

    private void networkAvailable() {
        if (visible) refreshPublicIp();
        MusicCloudProxy active = connection;
        if (active == null) {
            if (retryStartup) scheduleConnectionCheck(0);
            return;
        }
        worker.execute(() -> {
            active.networkChanged();
            ui.post(() -> {
                if (connection == active) scheduleConnectionCheck(0);
            });
        });
    }

    private void checkConnection() {
        if (!visible || destroyed || busy || checkingConnection) return;
        MusicCloudProxy active = connection;
        if (active == null) {
            if (retryStartup && connectionScreen == null) connect(null);
            return;
        }
        if (failedPage == null && failedChecks == 0 && !active.needsProbe()) {
            scheduleConnectionCheck(1200);
            return;
        }
        checkingConnection = true;
        if (connectionNotice == null) ui.postDelayed(showReconnecting, 1500);
        worker.execute(() -> {
            String terminalError = null;
            boolean success = false;
            try {
                active.probe();
                success = true;
            } catch (MusicCloudProxy.AuthorizationError error) {
                terminalError = "这份授权无法使用，请向发安装包的人确认。";
            } catch (MusicCloudProxy.IdentityError error) {
                terminalError = "SSH 主机身份与安装包不符，请向发安装包的人确认。";
            } catch (IOException | JSchException error) {
                if (MusicCloudProxy.isCertificateError(error)) terminalError = TLS_ERROR;
            }
            boolean reached = success;
            String message = terminalError;
            ui.post(() -> finishConnectionCheck(active, reached, message));
        });
    }

    private void finishConnectionCheck(MusicCloudProxy active, boolean reached, String terminalError) {
        if (connection != active || destroyed) return;
        checkingConnection = false;
        if (terminalError != null) {
            showConnectionError(terminalError);
        } else if (reached) {
            failedChecks = 0;
            hideConnectionNotice();
            if (failedPage != null && player != null) {
                String url = failedPage;
                failedPage = null;
                player.loadUrl(url);
            }
            scheduleConnectionCheck(1200);
        } else {
            retryConnectionLater();
        }
    }

    private void retryConnectionLater() {
        scheduleConnectionCheck(MusicCloudProxy.retryDelay(failedChecks));
        failedChecks = Math.min(4, failedChecks + 1);
    }

    private void showConnectionNotice() {
        if (player == null || connectionNotice != null) return;
        float density = getResources().getDisplayMetrics().density;
        TextView notice = new TextView(this);
        notice.setText("正在重新连接…");
        notice.setTextSize(12);
        notice.setTextColor(themeColor(R.color.music_on_secondary_container));
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        GradientDrawable surface = new GradientDrawable();
        surface.setColor(themeColor(R.color.music_secondary_container));
        surface.setCornerRadius(16 * density);
        notice.setBackground(surface);
        int pad = Math.round(10 * density);
        notice.setPadding(pad, pad / 2, pad, pad / 2);
        FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        position.setMarginEnd(pad);
        position.topMargin = pad;
        root.addView(notice, 1, position);
        connectionNotice = notice;
    }

    private void hideConnectionNotice() {
        ui.removeCallbacks(showReconnecting);
        if (connectionNotice == null) return;
        root.removeView(connectionNotice);
        connectionNotice = null;
    }

    private java.util.concurrent.Executor getMainExecutorCompat() {
        return command -> ui.post(command);
    }

    private static boolean isMusicCloud(Uri url, String host) {
        return "https".equals(url.getScheme()) && host.equalsIgnoreCase(url.getHost())
                && (url.getPort() == -1 || url.getPort() == 443);
    }

    private void showConnectionError(String error) {
        stopPlayer();
        showPanel(error, false, true);
    }

    private void stopPlayer() {
        ui.removeCallbacks(watchConnection);
        hideConnectionNotice();
        checkingConnection = false;
        failedPage = null;
        failedChecks = 0;
        pageFailures = 0;
        if (player != null) {
            webFiles.detach();
            playback.detach();
            WebView old = player;
            player = null;
            if (old.getParent() instanceof ViewGroup parent) parent.removeView(old);
            old.destroy();
        }
        if (connection != null) {
            MusicCloudProxy old = connection;
            connection = null;
            // Closing the proxy sockets makes any blocked streams return.
            worker.execute(old::close);
        }
    }

    @Override protected void onDestroy() {
        destroyed = true;
        networkChanges.close();
        stopPlayer();
        webFiles.close();
        worker.shutdown();
        super.onDestroy();
    }

}

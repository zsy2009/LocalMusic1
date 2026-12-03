package org.musiccloud.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import com.jcraft.jsch.JSchException;

import org.json.JSONException;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLException;

public final class MainActivity extends Activity {
    private static final int BACKGROUND = Color.rgb(16, 23, 20);
    private static final int TEXT = Color.rgb(243, 250, 246);
    private static final int MUTED = Color.rgb(172, 195, 181);
    private static final int GREEN = Color.rgb(44, 228, 120);
    private static final int ALERT = Color.rgb(255, 183, 165);
    private static final String DISCONNECTED = "连接不上 MusicCloud，请检查手机网络后重试。";
    private static final String TLS_ERROR = "HTTPS 证书校验失败，请向发安装包的人确认。";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    private FrameLayout root;
    private Activation activation;
    private Activation.Settings settings;
    private MusicCloudProxy connection;
    private WebView player;
    private boolean activated;
    private boolean busy;
    private boolean destroyed;
    private EditText codeInput;

    private final Runnable watchConnection = new Runnable() {
        @Override public void run() {
            if (connection == null || player == null) return;
            if (!connection.connected()) {
                showConnectionError("连接已断开，点「重试」重新连接。");
                return;
            }
            ui.postDelayed(this, 1500);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets inner = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(inner.left, inner.top, inner.right, inner.bottom);
                return insets;
            });
        }
        setContentView(root);
        try {
            activation = new Activation(this);
        } catch (IOException | JSONException | IllegalArgumentException error) {
            showPanel("这份 APK 缺少有效的开通配置，请向发安装包的人确认。", false, false);
            return;
        }
        if (activation.hasSaved()) {
            connect(null);
        } else {
            showPanel("", false, false);
        }
    }

    private void connect(String enteredCode) {
        if (busy) return;
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            showPanel("请更新手机的 Android System WebView 或 Chrome，再打开 MusicCloud。", false, false);
            return;
        }
        busy = true;
        showPanel("", true, false);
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
                finishError(pending, wasActivated, enteredCode == null
                        ? "保存的开通信息已失效，请重新输入开通码。"
                        : "开通码有误，请向发安装包的人确认。", enteredCode == null);
                return;
            } catch (JSONException | IOException error) {
                finishError(pending, wasActivated, "开通配置无法读取，请向发安装包的人确认。", enteredCode == null);
                return;
            }
            if (ready == null) {
                finishError(null, false, "请重新输入开通码。", true);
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
            } catch (SSLException error) {
                finishError(ready, wasActivated, TLS_ERROR, false);
                return;
            } catch (IOException | JSchException error) {
                finishError(ready, wasActivated, DISCONNECTED, false);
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
            showPanel(message, false, settings != null);
        });
    }

    private void showPanel(String message, boolean connecting, boolean retry) {
        root.removeAllViews();
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setGravity(Gravity.CENTER);
        container.setPadding(dp(28), dp(24), dp(28), dp(24));
        container.setFocusableInTouchMode(true);
        scroll.addView(container, new ScrollView.LayoutParams(-1, -1));
        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        int displayWidth = getResources().getDisplayMetrics().widthPixels;
        container.addView(stack, new LinearLayout.LayoutParams(Math.min(displayWidth - dp(56), dp(400)), -2));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.musiccloud_logo);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        stack.addView(logo, new LinearLayout.LayoutParams(dp(56), dp(56)));
        TextView title = text("MusicCloud", 34, TEXT);
        title.setTypeface(null, Typeface.BOLD);
        add(stack, title, 16);

        if (connecting) {
            add(stack, text("正在连接…", 16, MUTED), 12);
            ProgressBar progress = new ProgressBar(this);
            progress.setContentDescription("正在连接");
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(28), dp(28));
            size.topMargin = dp(24);
            stack.addView(progress, size);
            return;
        }
        if (!message.isEmpty()) {
            TextView feedback = text(message, 15, ALERT);
            feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            add(stack, feedback, 16);
        }
        if (activation == null) return;
        if (!retry) {
            add(stack, text("复制开通码，然后点「开通」。", 17, MUTED), 10);
            codeInput = new EditText(this);
            codeInput.setSingleLine(true);
            codeInput.setHint("开通码（也可直接粘贴）");
            codeInput.setSaveEnabled(false);
            codeInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            codeInput.setFilters(new InputFilter[]{new InputFilter.LengthFilter(160)});
            codeInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            add(stack, codeInput, 20);
        }
        Button primary = primary(retry ? "重试" : "开通");
        primary.setOnClickListener(view -> {
            if (retry) {
                connect(null);
                return;
            }
            String code = codeInput.getText().toString();
            if (code.isEmpty()) code = clipboardCode();
            if (code.isEmpty()) {
                showPanel("请先复制开通码，或把开通码粘贴到输入框。", false, false);
                return;
            }
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(codeInput.getWindowToken(), 0);
            connect(code);
        });
        add(stack, primary, 20);
        Button advanced = secondary("高级设置");
        advanced.setOnClickListener(view -> showAdvanced(false));
        add(stack, advanced, 10);
        container.requestFocus();
    }

    private String clipboardCode() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData data = clipboard == null ? null : clipboard.getPrimaryClip();
        if (data == null || data.getItemCount() == 0) return "";
        CharSequence content = data.getItemAt(0).getText();
        return content == null || content.length() > 160 ? "" : content.toString();
    }

    private void showAdvanced(boolean reconnect) {
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(24), dp(8), dp(24), 0);
        EditText host = new EditText(this);
        host.setSingleLine();
        host.setHint(settings == null ? "安装包默认地址" : settings.ipv4);
        host.setText(activation.override("host"));
        host.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText port = new EditText(this);
        port.setHint(settings == null ? "安装包默认端口" : String.valueOf(settings.sshPort));
        port.setText(activation.override("port"));
        port.setInputType(InputType.TYPE_CLASS_NUMBER);
        fields.addView(text("服务器 IPv4 地址", 14, MUTED));
        fields.addView(host);
        fields.addView(text("SSH 端口", 14, MUTED));
        fields.addView(port);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("高级设置").setView(fields)
                .setMessage("留空时使用安装包里的设置。")
                .setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String address = host.getText().toString().trim();
            String number = port.getText().toString().trim();
            if (!address.isEmpty() && !Activation.isIPv4(address)) {
                host.setError("请输入有效的 IPv4 地址。");
                return;
            }
            if (!number.isEmpty() && (!number.matches("[0-9]{1,5}") ||
                    !Activation.Settings.validPort(Integer.parseInt(number)))) {
                port.setError("请输入 1 至 65535 的端口。");
                return;
            }
            activation.updateOverrides(address, number);
            dialog.dismiss();
            if (reconnect) {
                stopPlayer();
                connect(null);
            }
        }));
        dialog.show();
    }

    private void showPlayer(boolean firstActivation) {
        root.removeAllViews();
        LinearLayout stage = new LinearLayout(this);
        stage.setOrientation(LinearLayout.VERTICAL);
        root.addView(stage, new FrameLayout.LayoutParams(-1, -1));
        Button advanced = secondary("高级设置");
        advanced.setMinHeight(dp(44));
        LinearLayout.LayoutParams menu = new LinearLayout.LayoutParams(-2, -2);
        menu.gravity = Gravity.END;
        stage.addView(advanced, menu);
        advanced.setOnClickListener(view -> showAdvanced(true));
        WebView web = new WebView(this);
        player = web;
        web.setBackgroundColor(BACKGROUND);
        WebSettings config = web.getSettings();
        config.setJavaScriptEnabled(true);
        config.setDomStorageEnabled(true);
        config.setAllowFileAccess(false);
        config.setAllowContentAccess(false);
        config.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        config.setUserAgentString(config.getUserAgentString() + " MusicCloudAndroid/1");
        String host = settings.httpsHost;
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !isMusicCloud(request.getUrl(), host);
            }

            @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame() && view == player) {
                    ui.post(() -> { if (view == player) showConnectionError(DISCONNECTED); });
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
        stage.addView(web, new LinearLayout.LayoutParams(-1, 0, 1f));
        ProxyConfig proxy = new ProxyConfig.Builder().addProxyRule("http://127.0.0.1:" + connection.port())
                .removeImplicitRules().build();
        ProxyController.getInstance().setProxyOverride(proxy, getMainExecutorCompat(), () -> {
            if (player != web || destroyed) return;
            web.loadUrl("https://" + host + "/" + (firstActivation ? "?android-activation=1" : ""));
            ui.removeCallbacks(watchConnection);
            ui.postDelayed(watchConnection, 1500);
        });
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
        if (player != null) {
            WebView old = player;
            player = null;
            ((LinearLayout) old.getParent()).removeView(old);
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
        stopPlayer();
        worker.shutdown();
        super.onDestroy();
    }

    private TextView text(String content, int size, int color) {
        TextView view = new TextView(this);
        view.setText(content);
        view.setTextColor(color);
        view.setTextSize(size);
        return view;
    }

    private Button primary(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(17);
        button.setBackgroundTintList(ColorStateList.valueOf(GREEN));
        button.setTextColor(BACKGROUND);
        button.setMinHeight(dp(56));
        return button;
    }

    private Button secondary(String label) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setText(label);
        button.setTextColor(MUTED);
        return button;
    }

    private void add(LinearLayout parent, View view, int topMargin) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(topMargin);
        parent.addView(view, layout);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

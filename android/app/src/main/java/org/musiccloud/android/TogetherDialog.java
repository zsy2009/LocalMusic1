package org.musiccloud.android;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.appcompat.app.AlertDialog;
import androidx.core.graphics.ColorUtils;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.util.UnstableApi;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import static org.musiccloud.android.MusicCloudApi.json;
import static org.musiccloud.android.NativeViews.FILL;
import static org.musiccloud.android.NativeViews.WRAP;

@OptIn(markerClass = UnstableApi.class)
final class TogetherDialog {
    private static final String[] PRESETS = {"host", "shared", "radio"};
    private static final String[] PRESET_NAMES = {"房主控制", "共同听歌", "私人电台"};
    private static final String[] HINTS = {
        "成员可以点歌，房主和管理员控制播放与队列。",
        "成员都能点歌、暂停、拖动进度、切歌和整理队列。",
        "成员只能收听，不能点歌、控制播放或投票切歌。"
    };
    private static final String[] MODES = {"loop", "order", "shuffle", "one", "turn"};
    private static final String[] MODE_NAMES = {"列表循环", "顺序播放", "随机播放", "单曲循环", "轮流点歌"};
    private static final String[] RIGHTS = {"add", "pause", "skip", "seek", "manage"};
    private static final String[] LABELS = {"点歌", "播放和暂停", "切歌", "拖动进度", "管理队列"};
    private static final String[] EMOJIS = {"👏", "❤️", "🎧", "✨", "👍"};
    private static final String[] TAB_NAMES = {"队列", "成员", "聊天", "设置"};

    private final MainActivity activity;
    private final NativeViews ui;
    private final TogetherPlayer room;
    private final Map<Long, MusicCatalog.Song> songs;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable update = this::render;
    private final AlertDialog dialog;

    // Top-level switcher: lobby (before joining) vs pinned 3-zone room panel
    private final ScrollView lobbyScroll;
    private final LinearLayout lobbyFields;
    private final LinearLayout roomRoot;

    // Zone 1: Pinned room header & segmented tabs
    private final View statusDot;
    final TextView statusText;
    private final TextView inviteChip;
    private final ImageView nowCover;
    private final TextView nowTitle;
    final TextView nowSub;
    final TextView nowAccess;
    private final LinearLayout statusRow, nowCard, footer;
    private final View divider;
    private boolean typing;
    private int chatHeightLimit;
    private final TextView voteChip;
    private final TextView[] tabButtons = new TextView[4];

    // Zone 2: Dedicated middle viewport (only this area scrolls)
    private final View[] sectionPages = new View[4];

    // Tab 0: Native playlist queue
    private final TextView queueSummary;
    private final ImageButton locateCurrentBtn;
    private final TextView addSongChip;
    private final TextView clearQueueChip;
    private final TextView queueEmpty;
    final RecyclerView queueList;
    private final LinearLayoutManager queueLayout;
    private final QueueAdapter queueAdapter;
    private int activeQueuePosition = -1;

    // Tab 1: Members (reusable row cache keyed by user_id to avoid avatar flicker)
    private final LinearLayout membersFields;
    private final Map<Long, MemberRowViews> memberRowCache = new HashMap<>();

    // Tab 2: Telegram-style chat + floating jump-to-latest + inline composer
    final RecyclerView chatList;
    private final LinearLayoutManager chatLayout;
    private final ChatAdapter chatAdapter;
    private final LinearLayout chatEmptyBox;
    private final TextView chatEmptyText;
    private final TextView chatShowBtn;
    final TextView jumpLatest;
    private final TextView chatClosedHint;
    private final LinearLayout composerWrap;
    private final LinearLayout emojiStrip;
    private final ImageButton emojiToggle;
    final EditText chatInput;
    private final ImageButton sendBtn;
    private boolean emojiOpen;
    private boolean restoringDraft;
    private String draftRestoredRoom = "";

    private final Map<Long, String> memberAvatars = new HashMap<>();

    // Tab 3: Settings
    private final LinearLayout settingsFields;

    // Zone 3: Pinned compact bottom action bar
    private final TextView awayChip;
    private final TextView leaveChip;
    private final TextView closeChip;

    // P1-03: Region dirty signatures (prevent redundant redraws & settings tear-down)
    private String lastTrackKey = "";
    private String lastVotesKey = "";
    private String lastQueueKey = "";
    private String lastMembersKey = "";
    private String lastChatKey = "";
    private String lastSettingsKey = "";
    private int localSettingsVersion;
    int settingsBuildCount; // package-private metric for regression tests

    private AlertDialog networkDetailsDialog;
    private TextView networkDetailsBody;
    private final Runnable refreshNetworkDetails = new Runnable() {
        @Override public void run() {
            if (networkDetailsDialog == null || !networkDetailsDialog.isShowing() || networkDetailsBody == null) return;
            networkDetailsBody.setText(buildNetworkDetailsText());
            main.postDelayed(this, 1_000L);
        }
    };

    private int section;
    private int preset;
    private boolean inherit;

    TogetherDialog(MainActivity activity, TogetherPlayer room, Map<Long, MusicCatalog.Song> songs) {
        this.activity = activity;
        this.ui = activity.ui;
        this.room = room;
        this.songs = songs;
        prefs = activity.getSharedPreferences("native_preferences", Context.MODE_PRIVATE);

        FrameLayout root = new FrameLayout(activity);
        lobbyFields = ui.form();
        lobbyScroll = ui.scroll(lobbyFields);
        root.addView(lobbyScroll, new FrameLayout.LayoutParams(FILL, WRAP));

        roomRoot = new LinearLayout(activity) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int screenH = getResources().getDisplayMetrics().heightPixels;
                int preferred = typing ? (chatHeightLimit > 0 ? chatHeightLimit : screenH)
                        : Math.min(ui.dp(440), Math.max(ui.dp(280), Math.round(screenH * 0.56f)));
                int mode = MeasureSpec.getMode(heightSpec);
                int size = MeasureSpec.getSize(heightSpec);
                int target = mode == MeasureSpec.EXACTLY ? size
                        : mode == MeasureSpec.AT_MOST ? Math.min(size, preferred) : preferred;
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(target, MeasureSpec.EXACTLY));
            }
        };
        roomRoot.setOrientation(LinearLayout.VERTICAL);
        roomRoot.setVisibility(View.GONE);
        root.addView(roomRoot, new FrameLayout.LayoutParams(FILL, WRAP));

        // ── Zone 1: Pinned Header ──────────────────────────────────
        LinearLayout topHeader = ui.column();
        topHeader.setPadding(ui.dp(18), ui.dp(2), ui.dp(18), ui.dp(4));

        statusRow = ui.row();
        LinearLayout statusClickable = ui.row();
        statusClickable.setMinimumHeight(ui.dp(32));
        statusDot = new View(activity);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(ui.dp(7), ui.dp(7));
        dotParams.setMarginEnd(ui.dp(6));
        statusClickable.addView(statusDot, dotParams);
        statusText = ui.text("", 12, R.color.music_on_variant);
        NativeViews.truncate(statusText, 1);
        statusClickable.addView(statusText, new LinearLayout.LayoutParams(0, WRAP, 1));
        ui.clickable(statusClickable, this::showNetworkDetails);
        statusClickable.setContentDescription("查看网络连接与同步详情");
        statusRow.addView(statusClickable, new LinearLayout.LayoutParams(0, WRAP, 1));

        inviteChip = pill("复制邀请", true, () -> room.command("INVITE"));
        LinearLayout.LayoutParams inviteParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        inviteParams.setMarginStart(ui.dp(8));
        statusRow.addView(inviteChip, inviteParams);
        topHeader.addView(statusRow, new LinearLayout.LayoutParams(FILL, WRAP));

        nowCard = ui.row();
        nowCard.setBackground(ui.surface(R.color.music_surface_low, 16));
        nowCard.setPadding(ui.dp(10), ui.dp(9), ui.dp(10), ui.dp(9));
        nowCover = ui.cover(10);
        nowCard.addView(nowCover, new LinearLayout.LayoutParams(ui.dp(42), ui.dp(42)));

        LinearLayout nowLabels = ui.column();
        nowLabels.setPaddingRelative(ui.dp(10), 0, ui.dp(6), 0);
        nowTitle = ui.title("", 15);
        NativeViews.truncate(nowTitle, 1);
        nowSub = ui.text("", 12, R.color.music_on_variant);
        nowAccess = ui.text("", 11, R.color.music_primary);
        for (TextView line : new TextView[]{nowSub, nowAccess}) {
            line.setSingleLine(true);
            line.setEllipsize(TextUtils.TruncateAt.MARQUEE);
            line.setMarqueeRepeatLimit(-1);
            line.setSelected(true);
        }
        nowLabels.addView(nowTitle);
        nowLabels.addView(nowSub);
        nowLabels.addView(nowAccess);
        nowCard.addView(nowLabels, new LinearLayout.LayoutParams(0, WRAP, 1));

        voteChip = pill("切歌", false, () -> {
            if (room.isWaitingForTrack()) {
                close();
                activity.open(false);
            } else {
                room.command("VOTE");
            }
        });
        nowCard.addView(voteChip, new LinearLayout.LayoutParams(WRAP, WRAP));
        ui.add(topHeader, nowCard, 6);

        LinearLayout tabBar = ui.row();
        tabBar.setBackground(ui.surface(R.color.music_surface_low, 13));
        tabBar.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
        for (int i = 0; i < 4; i++) {
            int page = i;
            TextView tab = ui.text(TAB_NAMES[i], 13, R.color.music_on_variant);
            tab.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            tab.setGravity(Gravity.CENTER);
            tab.setMinHeight(ui.dp(34));
            ui.clickable(tab, () -> selectSection(page));
            tabButtons[i] = tab;
            tabBar.addView(tab, new LinearLayout.LayoutParams(0, WRAP, 1));
        }
        ui.add(topHeader, tabBar, 8);
        roomRoot.addView(topHeader, new LinearLayout.LayoutParams(FILL, WRAP));

        // ── Zone 2: Dedicated Middle Viewport ──────────────────────
        FrameLayout viewport = new FrameLayout(activity);
        sectionPages[0] = buildQueuePage(
                queueSummary = ui.text("", 12, R.color.music_on_variant),
                locateCurrentBtn = ui.icon(R.drawable.ic_locate, "定位当前播放", this::scrollToActiveSong),
                addSongChip = pill("+ 点歌", true, () -> { close(); activity.open(false); }),
                clearQueueChip = pill("清空", false, () -> confirm("清空所有点歌？", () -> room.command("CLEAR"))),
                queueEmpty = ui.text("", 13, R.color.music_on_variant),
                queueList = new RecyclerView(activity),
                queueLayout = new LinearLayoutManager(activity),
                queueAdapter = new QueueAdapter()
        );
        membersFields = ui.column();
        membersFields.setPadding(ui.dp(18), ui.dp(6), ui.dp(18), ui.dp(12));
        sectionPages[1] = ui.scroll(membersFields);

        // Chat tab views
        chatList = new RecyclerView(activity);
        chatLayout = new LinearLayoutManager(activity);
        chatLayout.setStackFromEnd(true);
        chatAdapter = new ChatAdapter();
        chatEmptyBox = ui.column();
        chatEmptyText = ui.text("", 13, R.color.music_on_variant);
        chatShowBtn = pill("显示房间消息", true, () -> {
            prefs.edit().putBoolean("together_messages", true).apply();
            localSettingsVersion++;
            room.changed();
        });
        jumpLatest = pill("↓ 最新消息", true, this::scrollToLatestChat);
        chatClosedHint = ui.text("房主已关闭房间聊天", 12, R.color.music_on_variant);
        composerWrap = ui.column();
        emojiStrip = ui.row();
        emojiToggle = ui.icon(R.drawable.ic_emoji, "表情", () -> {
            emojiOpen = !emojiOpen;
            updateEmojiBar();
        });
        chatInput = new EditText(activity);
        sendBtn = new ImageButton(activity);
        sectionPages[2] = buildChatPage();

        settingsFields = ui.column();
        settingsFields.setPadding(ui.dp(18), ui.dp(4), ui.dp(18), ui.dp(14));
        sectionPages[3] = ui.scroll(settingsFields);

        for (int i = 0; i < 4; i++) {
            sectionPages[i].setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            viewport.addView(sectionPages[i], new FrameLayout.LayoutParams(FILL, FILL));
        }
        roomRoot.addView(viewport, new LinearLayout.LayoutParams(FILL, 0, 1));

        // ── Zone 3: Pinned Compact Bottom Action Bar ───────────────
        divider = new View(activity);
        divider.setBackgroundColor(ColorUtils.setAlphaComponent(ui.color(R.color.music_outline), 36));
        roomRoot.addView(divider, new LinearLayout.LayoutParams(FILL, Math.max(1, ui.dp(1))));

        footer = ui.row();
        footer.setPadding(ui.dp(16), ui.dp(7), ui.dp(16), ui.dp(2));
        awayChip = pill("暂时离开", false, () -> room.localPause(!(room.away || room.gate.hasLocalInterruptionOrPause())));
        leaveChip = pill("退出房间", false, () -> confirm("退出并恢复个人播放？", room::leave));
        closeChip = pill("解散房间", false, () -> confirm("为所有成员解散房间？", () -> room.command("CLOSE")));
        styleFooterChip(awayChip, false, false);
        styleFooterChip(leaveChip, false, false);
        styleFooterChip(closeChip, false, true);
        footer.addView(awayChip, footerParams(false));
        footer.addView(leaveChip, footerParams(true));
        footer.addView(closeChip, footerParams(true));
        roomRoot.addView(footer, new LinearLayout.LayoutParams(FILL, WRAP));

        dialog = ui.dialog("一起听").setView(root)
                .setNeutralButton("玩法与规则", null)
                .setNegativeButton("收起", null)
                .create();
        dialog.setOnDismissListener(d -> {
            saveCurrentDraft();
            main.removeCallbacks(refreshNetworkDetails);
            if (networkDetailsDialog != null) {
                networkDetailsDialog.dismiss();
                networkDetailsDialog = null;
            }
            if (room.listener == update) room.listener = null;
        });
        // Some floating windows consume the IME insets before they reach the custom panel.
        Rect visible = new Rect();
        root.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            if (section != 2 || roomRoot.getVisibility() != View.VISIBLE) return;
            View decor = root.getRootView();
            WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(root);
            root.getWindowVisibleDisplayFrame(visible);
            int height = visible.height();
            boolean ime = insets != null && insets.isVisible(WindowInsetsCompat.Type.ime());
            if (chatInput.hasFocus() && height > 0 && !activity.isInMultiWindowMode())
                ime |= root.getResources().getDisplayMetrics().heightPixels - height > ui.dp(120);
            int limit = ime ? Math.max(0, height - decor.getPaddingTop() - decor.getPaddingBottom()) : 0;
            if (chatHeightLimit != limit) {
                chatHeightLimit = limit;
                roomRoot.requestLayout();
            }
            setTyping(ime);
        });
    }

    private LinearLayout.LayoutParams footerParams(boolean spaced) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, WRAP, 1);
        if (spaced) p.setMarginStart(ui.dp(8));
        return p;
    }

    private View buildQueuePage(TextView summary, ImageButton locateBtn, TextView addBtn, TextView clearBtn,
                                TextView empty, RecyclerView list, LinearLayoutManager layout, QueueAdapter adapter) {
        LinearLayout page = ui.column();
        LinearLayout bar = ui.row();
        bar.setPadding(ui.dp(18), ui.dp(2), ui.dp(14), ui.dp(2));
        bar.setMinimumHeight(ui.dp(36));
        NativeViews.truncate(summary, 1);
        bar.addView(summary, new LinearLayout.LayoutParams(0, WRAP, 1));
        locateBtn.setMinimumWidth(ui.dp(34));
        locateBtn.setMinimumHeight(ui.dp(34));
        locateBtn.setImageTintList(ColorStateList.valueOf(ui.color(R.color.music_on_variant)));
        bar.addView(locateBtn, new LinearLayout.LayoutParams(ui.dp(34), ui.dp(34)));
        LinearLayout.LayoutParams clearParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        clearParams.setMarginStart(ui.dp(4));
        bar.addView(clearBtn, clearParams);
        LinearLayout.LayoutParams addParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        addParams.setMarginStart(ui.dp(6));
        bar.addView(addBtn, addParams);
        page.addView(bar, new LinearLayout.LayoutParams(FILL, WRAP));

        FrameLayout box = new FrameLayout(activity);
        list.setLayoutManager(layout);
        list.setAdapter(adapter);
        list.setItemAnimator(null);
        list.setClipToPadding(false);
        list.setPadding(ui.dp(10), ui.dp(2), ui.dp(10), ui.dp(8));
        box.addView(list, new FrameLayout.LayoutParams(FILL, FILL));

        empty.setGravity(Gravity.CENTER);
        empty.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24));
        box.addView(empty, new FrameLayout.LayoutParams(FILL, WRAP, Gravity.CENTER));
        page.addView(box, new LinearLayout.LayoutParams(FILL, 0, 1));
        return page;
    }

    private View buildChatPage() {
        LinearLayout page = ui.column();
        FrameLayout stream = new FrameLayout(activity);

        chatList.setLayoutManager(chatLayout);
        chatList.setAdapter(chatAdapter);
        chatList.setItemAnimator(null);
        chatList.setClipToPadding(false);
        chatList.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(8));
        chatList.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(RecyclerView rv, int dx, int dy) {
                updateJumpLatest();
            }
        });
        stream.addView(chatList, new FrameLayout.LayoutParams(FILL, FILL));

        chatEmptyBox.setGravity(Gravity.CENTER);
        chatEmptyBox.setPadding(ui.dp(24), ui.dp(16), ui.dp(24), ui.dp(16));
        chatEmptyText.setGravity(Gravity.CENTER);
        chatEmptyBox.addView(chatEmptyText, new LinearLayout.LayoutParams(WRAP, WRAP));
        LinearLayout.LayoutParams showParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        showParams.topMargin = ui.dp(10);
        chatEmptyBox.addView(chatShowBtn, showParams);
        stream.addView(chatEmptyBox, new FrameLayout.LayoutParams(FILL, WRAP, Gravity.CENTER));

        // Floating Telegram-style "↓ 最新消息" pill
        GradientDrawable jumpBg = ui.surface(R.color.music_secondary_container, 18);
        jumpBg.setStroke(Math.max(1, ui.dp(1)), ColorUtils.setAlphaComponent(ui.color(R.color.music_outline), 80));
        jumpLatest.setBackground(new RippleDrawable(
                ColorStateList.valueOf(ColorUtils.setAlphaComponent(ui.color(R.color.music_primary), 42)),
                jumpBg, ui.surface(R.color.music_secondary_container, 18)));
        jumpLatest.setTextColor(ui.color(R.color.music_on_secondary_container));
        jumpLatest.setElevation(ui.dp(3));
        jumpLatest.setVisibility(View.GONE);
        FrameLayout.LayoutParams jumpParams = new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.END);
        jumpParams.setMargins(ui.dp(12), ui.dp(8), ui.dp(14), ui.dp(10));
        stream.addView(jumpLatest, jumpParams);
        page.addView(stream, new LinearLayout.LayoutParams(FILL, 0, 1));

        chatClosedHint.setGravity(Gravity.CENTER);
        chatClosedHint.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8));
        chatClosedHint.setVisibility(View.GONE);
        page.addView(chatClosedHint, new LinearLayout.LayoutParams(FILL, WRAP));

        emojiStrip.setGravity(Gravity.CENTER_VERTICAL);
        emojiStrip.setPadding(ui.dp(14), ui.dp(2), ui.dp(14), ui.dp(2));
        emojiStrip.setVisibility(View.GONE);
        for (String emoji : EMOJIS) {
            TextView chip = ui.text(emoji, 19, R.color.music_on_surface);
            chip.setGravity(Gravity.CENTER);
            chip.setMinHeight(ui.dp(36));
            chip.setBackground(ui.ripple(R.color.music_surface_low, R.color.music_primary, 14));
            chip.setOnClickListener(v -> {
                ui.pressFeedback(v);
                room.sendChat("EMOJI", emoji);
                scrollToLatestChat();
            });
            LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(0, WRAP, 1);
            ep.setMargins(ui.dp(3), 0, ui.dp(3), 0);
            emojiStrip.addView(chip, ep);
        }
        composerWrap.addView(emojiStrip, new LinearLayout.LayoutParams(FILL, WRAP));

        LinearLayout bar = ui.row();
        bar.setGravity(Gravity.BOTTOM);
        bar.setBackground(ui.surface(R.color.music_surface_low, 22));
        bar.setPadding(ui.dp(4), ui.dp(3), ui.dp(4), ui.dp(3));

        emojiToggle.setMinimumWidth(ui.dp(36));
        emojiToggle.setMinimumHeight(ui.dp(36));
        bar.addView(emojiToggle, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)));

        chatInput.setBackground(null);
        chatInput.setHint("发送消息…");
        chatInput.setHintTextColor(ColorUtils.setAlphaComponent(ui.color(R.color.music_on_variant), 175));
        ui.styleEditText(chatInput);
        chatInput.setTextSize(14.5f);
        chatInput.setPadding(ui.dp(6), ui.dp(7), ui.dp(6), ui.dp(7));
        chatInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        chatInput.setMaxLines(3);
        chatInput.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        chatInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN && !event.isShiftPressed())) {
                sendChatMessage();
                return true;
            }
            return false;
        });
        chatInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                updateSendButton();
                if (!restoringDraft) saveCurrentDraft();
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        bar.addView(chatInput, new LinearLayout.LayoutParams(0, WRAP, 1));

        sendBtn.setImageResource(R.drawable.ic_send);
        sendBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        sendBtn.setPadding(ui.dp(8), ui.dp(8), ui.dp(7), ui.dp(8));
        sendBtn.setContentDescription("发送");
        sendBtn.setOnClickListener(v -> {
            ui.pressFeedback(v);
            sendChatMessage();
        });
        bar.addView(sendBtn, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)));
        updateSendButton();
        updateEmojiBar();

        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(FILL, WRAP);
        barParams.setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(6));
        composerWrap.addView(bar, barParams);
        page.addView(composerWrap, new LinearLayout.LayoutParams(FILL, WRAP));
        return page;
    }

    private void saveCurrentDraft() {
        if (!room.active()) return;
        String roomId = room.state.optString("room_id");
        room.chatState.bind(room.uid, roomId);
        int selStart = Math.max(0, chatInput.getSelectionStart());
        int selEnd = Math.max(selStart, chatInput.getSelectionEnd());
        room.chatState.saveDraft(room.uid, roomId, chatInput.getText().toString(), selStart, selEnd);
    }

    private void restoreDraftIfNeeded(String roomId) {
        if (roomId == null || roomId.isEmpty() || roomId.equals(draftRestoredRoom)) return;
        draftRestoredRoom = roomId;
        room.chatState.bind(room.uid, roomId);
        String saved = room.chatState.draftText(room.uid, roomId);
        if (!saved.isEmpty() && chatInput.getText().toString().isEmpty()) {
            restoringDraft = true;
            chatInput.setText(saved);
            int s = room.chatState.draftSelectionStart(room.uid, roomId);
            int e = room.chatState.draftSelectionEnd(room.uid, roomId);
            chatInput.setSelection(Math.min(s, saved.length()), Math.min(e, saved.length()));
            restoringDraft = false;
            updateSendButton();
        }
    }

    private void sendChatMessage() {
        String content = chatInput.getText().toString().trim();
        if (content.isEmpty()) return;
        if (content.codePointCount(0, content.length()) > 240) {
            activity.notify("每条消息最多 240 字");
            return;
        }
        room.sendChat("CHAT", content);
        restoringDraft = true;
        chatInput.setText("");
        restoringDraft = false;
        updateSendButton();
        scrollToLatestChat();
    }

    private void updateSendButton() {
        boolean hasText = !chatInput.getText().toString().trim().isEmpty();
        sendBtn.setEnabled(hasText);
        sendBtn.setBackground(hasText
                ? ui.ripple(R.color.music_primary, R.color.music_on_primary, 18)
                : ui.surface(R.color.music_surface_high, 18));
        sendBtn.setImageTintList(ColorStateList.valueOf(hasText
                ? ui.color(R.color.music_on_primary)
                : ColorUtils.setAlphaComponent(ui.color(R.color.music_on_variant), 120)));
    }

    private void updateEmojiBar() {
        emojiStrip.setVisibility(emojiOpen ? View.VISIBLE : View.GONE);
        emojiToggle.setImageTintList(ColorStateList.valueOf(
                ui.color(emojiOpen ? R.color.music_primary : R.color.music_on_variant)));
    }

    boolean isAtChatBottom() {
        return !chatList.canScrollVertically(1);
    }

    void scrollToLatestChat() {
        int count = chatAdapter.getItemCount();
        if (count > 0) {
            if (ui.motionEnabled() && chatList.isShown()) chatList.smoothScrollToPosition(count - 1);
            else chatLayout.scrollToPosition(count - 1);
        }
        jumpLatest.setVisibility(View.GONE);
    }

    private void updateJumpLatest() {
        boolean show = section == 2
                && prefs.getBoolean("together_messages", true)
                && chatAdapter.getItemCount() > 0
                && !isAtChatBottom();
        if (!show) {
            jumpLatest.setVisibility(View.GONE);
            return;
        }
        setTextIfChanged(jumpLatest, room.inbox.count() > 0
                ? "↓ " + room.inbox.count() + " 条新消息"
                : "↓ 最新消息");
        jumpLatest.setVisibility(View.VISIBLE);
    }

    private void scrollToActiveSong() {
        if (activeQueuePosition < 0 || activeQueuePosition >= queueAdapter.getItemCount()) return;
        int offset = Math.max(0, queueList.getHeight() / 4);
        queueLayout.scrollToPositionWithOffset(activeQueuePosition, offset);
    }

    void focusQueueEntry(String entryId) {
        selectSection(0);
        if (entryId == null || entryId.isEmpty()) return;
        int pos = queueAdapter.indexOfEntry(entryId);
        if (pos >= 0) {
            queueList.post(() -> queueLayout.scrollToPositionWithOffset(pos, Math.max(0, queueList.getHeight() / 4)));
        }
    }

    void setTyping(boolean active) {
        if (typing == active) return;
        typing = active;
        boolean follow = isAtChatBottom();
        int firstPos = chatLayout.findFirstVisibleItemPosition();
        View firstView = firstPos >= 0 ? chatLayout.findViewByPosition(firstPos) : null;
        int firstTop = firstView == null ? 0 : firstView.getTop();
        int visibility = active ? View.GONE : View.VISIBLE;
        for (View v : new View[]{statusRow, nowCard, divider, footer,
                dialog.findViewById(androidx.appcompat.R.id.topPanel),
                dialog.findViewById(androidx.appcompat.R.id.buttonPanel)}) {
            if (v != null) v.setVisibility(visibility);
        }
        roomRoot.requestLayout();
        if (follow && chatAdapter.getItemCount() > 0) {
            chatLayout.scrollToPositionWithOffset(chatAdapter.getItemCount() - 1, 0);
        } else if (!follow && firstPos >= 0) {
            // Preserve user's history reading position when IME opens or closes.
            chatLayout.scrollToPositionWithOffset(firstPos, firstTop);
        }
    }

    void selectSection(int next) {
        if (next < 0 || next >= 4) return;
        if (section == 2 && next != 2) {
            saveCurrentDraft();
            Window window = dialog.getWindow();
            if (window != null && chatInput.hasFocus())
                new WindowInsetsControllerCompat(window, chatInput).hide(WindowInsetsCompat.Type.ime());
            chatInput.clearFocus();
            setTyping(false);
        }
        section = next;
        for (int i = 0; i < 4; i++) sectionPages[i].setVisibility(i == section ? View.VISIBLE : View.GONE);
        if (section == 2) {
            if (room.active()) restoreDraftIfNeeded(room.state.optString("room_id"));
            chatList.post(this::scrollToLatestChat);
        }
        updateTabs();
    }

    private void updateTabs() {
        int unreadOnOtherTab = room.inbox.count();
        for (int i = 0; i < 4; i++) {
            boolean active = i == section;
            TextView tab = tabButtons[i];
            String title = TAB_NAMES[i];
            if (i == 2 && !active && unreadOnOtherTab > 0) {
                title = "聊天 · " + Math.min(99, unreadOnOtherTab);
            }
            setTextIfChanged(tab, title);
            tab.setBackground(active ? ui.surface(R.color.music_primary_container, 10) : null);
            tab.setTextColor(ui.color(active ? R.color.music_on_primary_container
                    : (i == 2 && unreadOnOtherTab > 0 ? R.color.music_primary : R.color.music_on_variant)));
        }
    }

    private TextView pill(String label, boolean tonal, Runnable click) {
        TextView chip = ui.text(label, 12, tonal ? R.color.music_on_primary_container : R.color.music_on_surface);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        chip.setGravity(Gravity.CENTER);
        chip.setMinHeight(ui.dp(32));
        chip.setPadding(ui.dp(12), ui.dp(5), ui.dp(12), ui.dp(5));
        stylePill(chip, tonal, true);
        chip.setOnClickListener(v -> {
            if (v.isEnabled()) {
                ui.pressFeedback(v);
                click.run();
            }
        });
        return chip;
    }

    private void stylePill(TextView chip, boolean tonal, boolean enabled) {
        chip.setEnabled(enabled);
        if (tonal) {
            chip.setBackground(ui.ripple(R.color.music_primary_container, R.color.music_on_primary_container, 16));
            chip.setTextColor(ColorUtils.setAlphaComponent(
                    ui.color(R.color.music_on_primary_container), enabled ? 255 : 130));
        } else {
            GradientDrawable border = ui.surface(R.color.music_surface_low, 16);
            border.setStroke(Math.max(1, ui.dp(1)), ColorUtils.setAlphaComponent(ui.color(R.color.music_outline), 85));
            chip.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(ui.color(R.color.music_primary), 42)),
                    border, ui.surface(R.color.music_surface_low, 16)));
            chip.setTextColor(ColorUtils.setAlphaComponent(
                    ui.color(R.color.music_on_surface), enabled ? 255 : 120));
        }
    }

    private void styleFooterChip(TextView chip, boolean highlighted, boolean destructive) {
        chip.setMinHeight(ui.dp(36));
        chip.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6));
        if (highlighted) {
            chip.setBackground(ui.ripple(R.color.music_primary, R.color.music_on_primary, 14));
            chip.setTextColor(ui.color(R.color.music_on_primary));
        } else if (destructive) {
            GradientDrawable bg = ui.surface(R.color.music_surface_low, 14);
            bg.setStroke(Math.max(1, ui.dp(1)), ColorUtils.setAlphaComponent(ui.color(R.color.music_error), 95));
            chip.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(ui.color(R.color.music_error), 42)),
                    bg, ui.surface(R.color.music_surface_low, 14)));
            chip.setTextColor(ui.color(R.color.music_error));
        } else {
            GradientDrawable bg = ui.surface(R.color.music_surface_low, 14);
            bg.setStroke(Math.max(1, ui.dp(1)), ColorUtils.setAlphaComponent(ui.color(R.color.music_outline), 75));
            chip.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(ColorUtils.setAlphaComponent(ui.color(R.color.music_primary), 42)),
                    bg, ui.surface(R.color.music_surface_low, 14)));
            chip.setTextColor(ui.color(R.color.music_on_surface));
        }
    }

    void show() {
        room.listener = update;
        room.refreshInbox();
        render();
        dialog.show();
        // Mark read only after the latest row is actually on screen, never in the background.
        chatList.getViewTreeObserver().addOnPreDrawListener(() -> {
            if (room.inbox.count() > 0 && section == 2 && chatList.isShown() && chatList.hasWindowFocus()
                    && room.listener == update && !chatList.hasPendingAdapterUpdates()
                    && !chatList.canScrollVertically(1) && chatAdapter.getItemCount() > 0) {
                room.readChat();
            }
            return true;
        });
        Window window = dialog.getWindow();
        if (window != null) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> guide());
    }

    void close() { dialog.dismiss(); }

    private void showNetworkDetails() {
        if (!room.active()) return;
        LinearLayout content = ui.form();
        networkDetailsBody = ui.text(buildNetworkDetailsText(), 13, R.color.music_on_surface);
        networkDetailsBody.setLineSpacing(ui.dp(4), 1f);
        ui.add(content, networkDetailsBody, 0);
        networkDetailsDialog = ui.dialog("连接与同步详情")
                .setView(ui.scroll(content))
                .setPositiveButton("重新同步", (d, i) -> room.localPause(false))
                .setNegativeButton("关闭", null)
                .create();
        networkDetailsDialog.setOnDismissListener(d -> {
            main.removeCallbacks(refreshNetworkDetails);
            networkDetailsDialog = null;
            networkDetailsBody = null;
        });
        networkDetailsDialog.show();
        main.postDelayed(refreshNetworkDetails, 1_000L);
    }

    String buildNetworkDetailsText() {
        if (!room.active()) return "当前未连接房间";
        TogetherNetworkHealth.Summary net = room.networkSummary();
        String rttText = net.rttMs() >= 0 ? net.rttMs() + " ms" : "测量中（暂无样本）";
        String oneWayText = net.oneWayEstimateMs() >= 0 ? "约 " + net.oneWayEstimateMs() + " ms（估算）" : "—";
        String errText = room.calibrator.hasMeasuredError() && !room.isWaitingForTrack()
                ? (room.calibrator.lastMeasuredErrorMs() >= 0 ? "+" : "") + room.calibrator.lastMeasuredErrorMs() + " ms"
                : "暂无播放误差样本";
        long pos = Math.max(0L, room.getCurrentPosition());
        long bufAhead = room.isWaitingForTrack() ? -1L : Math.max(0L, room.getBufferedPosition() - pos);
        String bufText = bufAhead >= 0 ? String.format(Locale.ROOT, "%.1f 秒", bufAhead / 1000.0) : "—";
        long bps = room.adaptiveQuality.rollingThroughputBps();
        String bwText = bps > 0
                ? (bps >= 1_000_000L ? String.format(Locale.ROOT, "%.2f Mbps", bps / 1_000_000.0)
                : Math.round(bps / 1000.0) + " kbps")
                : "暂无活跃音频下载样本";
        String activeQ = room.adaptiveQuality.activeQuality();
        String qText = activeQ + (room.adaptiveQuality.isAutoAdjusted() ? "（智能调整）" : "");
        boolean dyn = prefs.getBoolean("together_dynamic", true);
        JSONObject prep = room.state.optJSONObject("prepare");
        String prepText = room.isWaitingForTrack() ? "等待点歌"
                : prep != null ? "准备中 · 已就绪 " + prep.optInt("ready_count") + "/" + prep.optInt("participant_count")
                : room.gate.hasLocalInterruptionOrPause() ? room.currentHeadingStatus().fullText()
                : "正常同步中";
        return "当前连接状态：" + net.label()
                + "\nWebSocket 往返延迟（RTT）：" + rttText
                + "\n单向网络延迟：" + oneWayText
                + "\n播放位置同步误差：" + errText
                + "\n当前可播放缓冲：" + bufText
                + "\n音频下载速率估算：" + bwText
                + "\n当前实际音质：" + qText
                + "\n动态变速校准：" + (dyn ? "已开启" : "已关闭")
                + "\n当前准备/播放状态：" + prepText;
    }

    private void guide() {
        LinearLayout content = ui.form();
        String[][] sections = {
            {"正在播放", "点「下一首」查看队列，不会切歌。点下方聊天预览可直接查看最新消息，数字表示其他成员的未读消息。在设置中关闭「显示房间消息」也会隐藏预览。"},
            {"邀请朋友", "登录后选好歌曲和房间模式，点「创建并进入」。房主点「复制邀请」私发给朋友。收到链接后，打开「一起听 → 加入房间」，粘贴完整链接。"},
            {"谁能控制播放？", "房主控制 · " + HINTS[0] + "\n共同听歌 · " + HINTS[1] + "\n私人电台 · " + HINTS[2]},
            {"权限和管理", "房主在「设置」调整成员权限，在「成员」任命管理员或转让房主。管理员可移出普通成员。只有房主能解散房间。"},
            {"点歌、下一首与立即插播", "在曲库打开歌曲的更多菜单：\n•「点歌（排到队尾）」：加入房间队列末尾，按顺序排队，不打断当前播放。\n•「下一首插播」：插到当前正在播的歌曲后面，这首播完紧接着就播它（需管理队列权限）。\n•「立即插播」：排到下一首并立刻切过去，其他待播歌曲顺序不变（需切歌权限）。\n房主控制和共同听歌按顺序播完后等待点歌。房主可取消任意待播歌曲，成员可取消自己的点歌。\n投票按在线账号一人一票，过半自动切歌（如 4 人在线需 3 票）。"},
            {"智能开播与弱网优化", "新歌开始时，大家完成缓冲后会按统一服务器时间齐声开播，最长等待 4 秒，不会因个别成员网络卡顿无限拖延。弱网下会自动平滑校准进度，也可开启下一首智能预加载与音质适应。"},
            {"只想自己停一下？", "点底部「暂时离开」，回来点「重新同步」。来电、其他应用占音、拔出耳机或锁屏/耳机暂停键默认只暂停你自己的设备，不会打断房间内其他人。"},
            {"私密邀请", "每房最多 10 个账号。邀请自生成起 24 小时内有效，请勿公开转发。房主可在设置更换链接，移出成员也会使旧链接失效。"},
            {"聊天与草稿", "在「聊天」底部输入发送，未发文字切换页面或收起窗口后自动保留。发送失败的消息会保留原文并支持点击重试、编辑或复制。每条最多 240 字，每 5 秒最多 4 条，仅保留最近 40 条消息和动态。"},
            {"离开和重连", "一个账号可用多台设备加入同一房间。退出只影响本机并恢复个人播放。短暂断网会静默重连且尽量不中断已有缓冲音频；全部设备断线后成员保留 30 秒、房主保留 60 秒。"}
        };
        for (String[] item : sections) {
            ui.add(content, ui.title(item[0], 16), 14);
            TextView body = ui.text(item[1], 14, R.color.music_on_variant);
            body.setLineSpacing(ui.dp(3), 1);
            ui.add(content, body, 5);
        }
        ui.dialog("玩法与规则").setView(ui.scroll(content)).setPositiveButton("返回一起听", null).show();
    }

    private LinearLayout lobbyCard(String title, String body) {
        LinearLayout card = ui.column();
        card.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
        card.setBackground(ui.surface(R.color.music_surface_low, 18));
        ui.add(card, ui.title(title, 16), 0);
        ui.add(card, ui.text(body, 14, R.color.music_on_variant), 6);
        ui.add(lobbyFields, card, 6);
        return card;
    }

    private CheckBox checkRow(LinearLayout parent, String title, boolean value, Consumer<Boolean> callback) {
        CheckBox box = new CheckBox(activity);
        box.setText(title);
        ui.styleCompound(box);
        box.setMinHeight(ui.dp(44));
        box.setChecked(value);
        box.setOnCheckedChangeListener((v, on) -> callback.accept(on));
        ui.add(parent, box, 2);
        return box;
    }

    private void choose(String title, String[] labels, IntConsumer select) {
        ui.dialog(title).setItems(labels, (d, i) -> select.accept(i)).setNegativeButton("取消", null).show();
    }

    private void chooseSingle(String title, String[] labels, int selected, IntConsumer select) {
        ui.dialog(title).setSingleChoiceItems(labels, selected, (d, i) -> {
            d.dismiss();
            select.accept(i);
        }).setNegativeButton("取消", null).show();
    }

    private void confirm(String text, Runnable action) {
        ui.dialog(text).setPositiveButton("确认", (d, i) -> action.run()).setNegativeButton("取消", null).show();
    }

    private void promptJoin() {
        LinearLayout container = ui.form();
        var field = ui.field("粘贴完整邀请链接或邀请码",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, "");
        field.setHelperText("邀请自生成起 24 小时有效，仅分享给受邀者。");
        ui.add(container, field, 4);
        ui.formDialog("加入房间", container, "加入", d -> {
            String content = NativeViews.value(field).trim();
            if (content.isEmpty()) { field.setError("请粘贴邀请链接"); return; }
            d.dismiss();
            room.join(content);
        });
    }

    private String songTitle(long songId) {
        if (songId <= 0) return "—";
        MusicCatalog.Song song = songs.get(songId);
        return song == null ? "歌曲 #" + songId : song.title();
    }

    private String songTitle(JSONObject item) {
        return item == null ? "—" : songTitle(item.optLong("song_id"));
    }

    private void renderLobby() {
        lobbyFields.removeAllViews();
        if (room.pending()) {
            ui.add(lobbyFields, ui.text(room.wire.status, 14, R.color.music_on_variant), 8);
            ui.add(lobbyFields, ui.textButton("取消连接", room::leave), 10);
            return;
        }
        if (room.hasExpiredMembership()) {
            LinearLayout expiredCard = lobbyCard("上次房间连接已失效",
                    "离线时间超过服务器成员保留期限，请粘贴邀请链接重新加入。");
            ui.add(expiredCard, ui.button("重新加入房间", () -> {
                room.clearExpiredMembership();
                promptJoin();
            }), 8);
        }
        ui.add(lobbyFields, ui.text(BuildConfig.VERSION_NAME + BuildConfig.RELEASE_SUFFIX
                + "  ·  私密房间  ·  最多 10 人", 13, R.color.music_on_variant), 4);
        LinearLayout card = lobbyCard("创建房间", "沿用当前歌曲和进度，也可以先建空房再点歌。");
        ui.add(card, ui.textButton("模式 · " + PRESET_NAMES[preset], () -> chooseSingle("选择房间模式", PRESET_NAMES, preset,
                i -> { preset = i; render(); })), 9);
        ui.add(card, ui.text(HINTS[preset], 13, R.color.music_on_variant), 4);
        checkRow(lobbyFields, "导入个人播放队列（最多 200 首）", inherit, v -> inherit = v);
        ui.add(lobbyFields, ui.button("创建并进入", () -> room.create(inherit, PRESETS[preset])), 6);
        ui.add(lobbyFields, ui.text("进房后点右上角「复制邀请」，私发给朋友。", 13, R.color.music_on_variant), 6);
        ui.add(lobbyFields, ui.title("有朋友邀请你？", 16), 16);
        ui.add(lobbyFields, ui.textButton("加入房间", this::promptJoin), 6);
        ui.add(lobbyFields, ui.textButton("恢复当前账号的房间", () -> room.wire.start(json("type", "RECOVER"))), 6);
    }

    private void render() {
        if (room.wire == null || activity.isDestroyed()) { close(); return; }
        JSONObject s = room.state;
        if (s == null) {
            roomRoot.setVisibility(View.GONE);
            lobbyScroll.setVisibility(View.VISIBLE);
            draftRestoredRoom = "";
            lastTrackKey = lastVotesKey = lastQueueKey = lastMembersKey = lastChatKey = lastSettingsKey = "";
            renderLobby();
            return;
        }
        lobbyScroll.setVisibility(View.GONE);
        roomRoot.setVisibility(View.VISIBLE);
        restoreDraftIfNeeded(s.optString("room_id"));

        boolean owner = s.optLong("owner_id") == room.uid;
        boolean admin = false;
        JSONArray members = s.optJSONArray("members");
        if (members == null) members = new JSONArray();
        memberAvatars.clear();
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m == null) continue;
            long id = m.optLong("user_id");
            memberAvatars.put(id, m.optString("avatar", ""));
            if (id == room.uid && "admin".equals(m.optString("role"))) admin = true;
        }

        // Zone 1A: Network & room top status bar (lightweight text + subtle theme dot)
        TogetherNetworkHealth.Summary net = room.networkSummary();
        long seconds = Math.max(0, SystemClock.elapsedRealtime() + room.wire.clock.offset
                - s.optLong("created_at_ms")) / 1000;
        setTextIfChanged(statusText, net.label() + " · " + members.length() + "/" + s.optInt("capacity", 10)
                + " 人 · " + (seconds / 60) + " 分钟");
        updateStatusDot(net.level());
        inviteChip.setVisibility(owner ? View.VISIBLE : View.GONE);

        // Zone 1B: Track & permissions card (dirty-checked so marquee never restarts)
        JSONObject current = s.optJSONObject("current");
        JSONObject nextObj = s.optJSONObject("next");
        int modeIdx = Math.max(0, Arrays.asList(MODES).indexOf(s.optString("mode")));
        int presetIdx = Math.max(0, Arrays.asList(PRESETS).indexOf(s.optString("preset")));
        String rightsKey = String.valueOf(s.optJSONArray("rights"));
        String trackKey = (current == null ? "none" : current.optString("entry_id") + ":" + current.optLong("song_id"))
                + "|" + (nextObj == null ? "none" : nextObj.optString("entry_id"))
                + "|" + modeIdx + "|" + presetIdx + "|" + owner + "|" + admin + "|" + rightsKey;
        if (!trackKey.equals(lastTrackKey)) {
            lastTrackKey = trackKey;
            MusicCatalog.Song currentSong = current == null ? null : songs.get(current.optLong("song_id"));
            activity.covers.show(nowCover, currentSong == null ? "" : currentSong.cover(), R.drawable.ic_music_note);
            setTextIfChanged(nowTitle, current == null ? "大家点的歌已播完" : songTitle(current));
            String subtitle = current == null
                    ? "等待下一次点歌"
                    : current.optString("name") + " 点播" + (nextObj == null ? "" : " · 下一首 " + songTitle(nextObj));
            setTextIfChanged(nowSub, subtitle);

            String role = owner ? "房主" : admin ? "管理员" : "成员";
            ArrayList<String> allowed = new ArrayList<>();
            for (int i = 0; i < RIGHTS.length; i++) if (room.can(RIGHTS[i])) allowed.add(LABELS[i]);
            String access = "成员".equals(role) ? (allowed.isEmpty() ? "仅收听" : "可" + String.join("、", allowed)) : "可控制全房播放";
            setTextIfChanged(nowAccess, PRESET_NAMES[presetIdx] + " · " + role + " · " + access);
        }

        // Zone 1C: Vote / Go-Add chip (dirty-checked)
        JSONArray votes = s.optJSONArray("votes");
        if (votes == null) votes = new JSONArray();
        int maj = majority(members);
        String votesKey = (current == null ? "empty:" + room.can("add") : current.optString("entry_id"))
                + "|" + votes + "|" + maj + "|" + canVote(s, room.uid);
        if (!votesKey.equals(lastVotesKey)) {
            lastVotesKey = votesKey;
            if (current == null) {
                if (room.can("add")) {
                    voteChip.setVisibility(View.VISIBLE);
                    setTextIfChanged(voteChip, "＋ 去点歌");
                    stylePill(voteChip, true, true);
                } else {
                    voteChip.setVisibility(View.GONE);
                }
            } else if (canVote(s, room.uid)) {
                boolean voted = false;
                for (int i = 0; i < votes.length(); i++) if (votes.optLong(i) == room.uid) voted = true;
                String count = votes.length() + "/" + maj;
                voteChip.setVisibility(View.VISIBLE);
                setTextIfChanged(voteChip, (voted ? "已投 " : "切歌 ") + count);
                stylePill(voteChip, !voted, !voted);
            } else {
                voteChip.setVisibility(View.GONE);
            }
        }

        // Zone 2: Region-bounded dirty updates (never tear down untouched sections)
        renderQueueIfDirty(s, MODE_NAMES[modeIdx], presetIdx, rightsKey);
        renderMembersIfDirty(members, owner, admin, net.level());
        renderChatIfDirty(s, owner, admin);
        renderSettingsIfDirty(s, owner, presetIdx, modeIdx, rightsKey);
        updateTabs();

        // Zone 3: Pinned footer
        boolean localStandby = room.away || room.gate.hasLocalInterruptionOrPause();
        setTextIfChanged(awayChip, localStandby ? "重新同步" : "暂时离开");
        styleFooterChip(awayChip, localStandby, false);
        closeChip.setVisibility(owner ? View.VISIBLE : View.GONE);
    }

    private void updateStatusDot(TogetherNetworkHealth.Level level) {
        int primary = ui.color(R.color.music_primary);
        int muted = ui.color(R.color.music_on_variant);
        int dotColor = switch (level) {
            case CONNECTED, PREPARING -> primary;
            case FLUCTUATING, RECONNECTING -> ColorUtils.blendARGB(primary, muted, 0.55f);
            case AWAY -> muted;
            case DISCONNECTED -> ColorUtils.setAlphaComponent(ui.color(R.color.music_error), 210);
        };
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(dotColor);
        statusDot.setBackground(circle);
    }

    private static void setTextIfChanged(TextView view, CharSequence value) {
        CharSequence safe = value == null ? "" : value;
        if (!safe.toString().equals(view.getText().toString())) {
            view.setText(safe);
        }
    }

    static int majority(JSONArray members) {
        int online = 0;
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m != null && m.optBoolean("online")) online++;
        }
        return online / 2 + 1;
    }

    static boolean canVote(JSONObject s, long uid) {
        JSONArray members = s.optJSONArray("members");
        if (members == null) return false;
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m != null && m.optLong("user_id") == uid) {
                return !"radio".equals(s.optString("preset")) || !"member".equals(m.optString("role"));
            }
        }
        return false;
    }

    // ════════════════════════════════════════════════════════════════
    //  Tab 0: Native Playlist Queue (DiffUtil keyed by entry_id + ETA)
    // ════════════════════════════════════════════════════════════════

    private record QueueRow(int kind, String entryId, long songId, String requester, long requesterId, long durationMs,
                            int queueIndex, int queueTotal, boolean isCurrent, boolean isNext, boolean isMine,
                            int aheadCount, String etaLabel) {
        String stableKey() {
            if (kind == 1) return "header:history";
            return (kind == 0 ? "q:" : "h:") + entryId;
        }
    }

    private void renderQueueIfDirty(JSONObject s, String modeLabel, int presetIdx, String rightsKey) {
        long curPos = room.authoritativePosition();
        long minuteBucket = curPos / 60_000L;
        boolean playing = s.optBoolean("playing") || !s.isNull("start_at_ms");
        JSONObject nextObj = s.optJSONObject("next");
        String queueKey = s.optLong("queue_revision") + "|" + s.optString("playback_id")
                + "|" + (nextObj == null ? "" : nextObj.optString("entry_id"))
                + "|" + playing + "|" + s.optDouble("playback_rate", 1.0)
                + "|" + presetIdx + "|" + modeLabel + "|" + s.optLong("owner_id") + "|" + rightsKey
                + "|" + minuteBucket;
        if (queueKey.equals(lastQueueKey)) return;
        lastQueueKey = queueKey;

        JSONArray queue = s.optJSONArray("queue");
        if (queue == null) queue = new JSONArray();
        JSONArray history = s.optJSONArray("history");
        if (history == null) history = new JSONArray();
        String currentEntryId = s.optJSONObject("current") == null ? "" : s.optJSONObject("current").optString("entry_id");
        String nextEntryId = nextObj == null ? "" : nextObj.optString("entry_id");

        setTextIfChanged(queueSummary, (queue.length() == 0 ? "队列为空" : "播放队列 · " + queue.length() + " 首") + " · " + modeLabel);
        addSongChip.setVisibility(room.can("add") ? View.VISIBLE : View.GONE);
        clearQueueChip.setVisibility(queue.length() > 0 && s.optLong("owner_id") == room.uid ? View.VISIBLE : View.GONE);

        TogetherQueueEstimator.Snapshot waitSnap = TogetherQueueEstimator.compute(s, curPos, room.startDelayMs());

        List<QueueRow> rows = new ArrayList<>(queue.length() + history.length() + 1);
        activeQueuePosition = -1;
        for (int i = 0; i < queue.length(); i++) {
            JSONObject entry = queue.optJSONObject(i);
            if (entry == null) continue;
            String id = entry.optString("entry_id");
            boolean cur = !id.isEmpty() && id.equals(currentEntryId);
            boolean nxt = !cur && !id.isEmpty() && id.equals(nextEntryId);
            if (cur) activeQueuePosition = rows.size();
            long reqUid = entry.optLong("user_id");
            TogetherQueueEstimator.WaitInfo w = cur ? null : waitSnap.get(id);
            int ahead = w == null ? -1 : w.aheadCount();
            String eta = w == null ? "" : w.formattedEta();
            rows.add(new QueueRow(0, id, entry.optLong("song_id"), entry.optString("name"),
                    reqUid, entry.optLong("duration_ms"), i, queue.length(), cur, nxt, reqUid == room.uid, ahead, eta));
        }
        if (history.length() > 0) {
            rows.add(new QueueRow(1, "history-divider", 0, "", 0, 0, -1, 0, false, false, false, -1, ""));
            for (int i = history.length() - 1; i >= 0; i--) {
                JSONObject entry = history.optJSONObject(i);
                if (entry == null) continue;
                String hid = entry.optString("entry_id");
                if (hid.isEmpty()) hid = "h_" + i + "_" + entry.optLong("song_id");
                rows.add(new QueueRow(2, hid, entry.optLong("song_id"), entry.optString("name"),
                        entry.optLong("user_id"), entry.optLong("duration_ms"), -1, 0, false, false, false, -1, ""));
            }
        }
        locateCurrentBtn.setVisibility(activeQueuePosition >= 0 && queue.length() > 4 ? View.VISIBLE : View.GONE);
        queueEmpty.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
        if (rows.isEmpty()) {
            setTextIfChanged(queueEmpty, room.can("add")
                    ? "大家点的歌已播完\n点右上角「+ 点歌」去曲库选一首吧"
                    : "大家点的歌已播完，等待下一次点歌");
        }
        queueAdapter.submit(rows, s.optLong("queue_revision"));
    }

    private final class QueueAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private static final Object PAYLOAD_META = new Object();
        private List<QueueRow> rows = new ArrayList<>();
        private long queueRevision;

        int indexOfEntry(String entryId) {
            for (int i = 0; i < rows.size(); i++) {
                if (rows.get(i).kind() == 0 && entryId.equals(rows.get(i).entryId())) return i;
            }
            return -1;
        }

        void submit(List<QueueRow> next, long revision) {
            List<QueueRow> previous = this.rows;
            this.queueRevision = revision;
            if (previous.isEmpty()) {
                this.rows = next;
                notifyDataSetChanged();
                return;
            }
            DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
                @Override public int getOldListSize() { return previous.size(); }
                @Override public int getNewListSize() { return next.size(); }
                @Override public boolean areItemsTheSame(int o, int n) {
                    return previous.get(o).stableKey().equals(next.get(n).stableKey());
                }
                @Override public boolean areContentsTheSame(int o, int n) {
                    return previous.get(o).equals(next.get(n));
                }
                @Override public Object getChangePayload(int o, int n) {
                    QueueRow a = previous.get(o), b = next.get(n);
                    return a.songId() == b.songId() && a.kind() == b.kind() ? PAYLOAD_META : null;
                }
            });
            this.rows = next;
            diff.dispatchUpdatesTo(this);
        }

        @Override public int getItemCount() { return rows.size(); }
        @Override public int getItemViewType(int position) { return rows.get(position).kind(); }

        @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            if (viewType == 1) {
                TextView header = ui.text("最近播过", 12, R.color.music_on_variant);
                header.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                header.setPadding(ui.dp(10), ui.dp(14), ui.dp(10), ui.dp(4));
                header.setLayoutParams(new RecyclerView.LayoutParams(FILL, WRAP));
                return new SimpleHolder(header);
            }
            LinearLayout row = ui.row();
            row.setLayoutParams(new RecyclerView.LayoutParams(FILL, WRAP));
            row.setMinimumHeight(ui.dp(viewType == 0 ? 58 : 48));
            row.setPadding(ui.dp(10), ui.dp(5), ui.dp(4), ui.dp(5));

            int coverSize = viewType == 0 ? 40 : 34;
            ImageView cover = ui.cover(10);
            if (viewType == 2) cover.setAlpha(0.76f);
            row.addView(cover, new LinearLayout.LayoutParams(ui.dp(coverSize), ui.dp(coverSize)));

            LinearLayout labels = ui.column();
            labels.setPaddingRelative(ui.dp(10), 0, ui.dp(6), 0);
            TextView title = ui.text("", viewType == 0 ? 15 : 14, R.color.music_on_surface);
            TextView sub = ui.text("", 12, R.color.music_on_variant);
            TextView meta = ui.text("", 11, R.color.music_on_variant);
            NativeViews.truncate(title, 1);
            NativeViews.truncate(sub, 1);
            NativeViews.truncate(meta, 2);
            LinearLayout.LayoutParams metaParams = new LinearLayout.LayoutParams(FILL, WRAP);
            metaParams.topMargin = ui.dp(1);
            meta.setVisibility(View.GONE);
            labels.addView(title);
            labels.addView(sub);
            labels.addView(meta, metaParams);
            row.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));

            TextView duration = ui.text("", 11, R.color.music_on_variant);
            duration.setTypeface(Typeface.MONOSPACE);
            duration.setPaddingRelative(0, 0, ui.dp(2), 0);
            row.addView(duration, new LinearLayout.LayoutParams(WRAP, WRAP));

            ImageButton more = ui.icon(R.drawable.ic_more, "歌曲操作", () -> { });
            more.setMinimumWidth(ui.dp(38));
            more.setMinimumHeight(ui.dp(38));
            more.setImageTintList(ColorStateList.valueOf(ui.color(R.color.music_on_variant)));
            row.addView(more, new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)));
            return new SongRowHolder(row, cover, title, sub, meta, duration, more);
        }

        @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position, List<Object> payloads) {
            if (!payloads.isEmpty() && payloads.stream().allMatch(p -> p == PAYLOAD_META)) {
                bindRow(holder, position, false);
            } else {
                onBindViewHolder(holder, position);
            }
        }

        @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            bindRow(holder, position, true);
        }

        private void bindRow(RecyclerView.ViewHolder holder, int position, boolean bindCover) {
            QueueRow item = rows.get(position);
            if (item.kind() == 1) return;
            SongRowHolder h = (SongRowHolder) holder;
            MusicCatalog.Song song = songs.get(item.songId());
            String title = song == null ? songTitle(item.songId()) : song.title();
            String artist = song == null ? "" : song.artists();
            if (bindCover) {
                activity.covers.show(h.cover, song == null ? "" : song.cover(), R.drawable.ic_music_note);
            }

            setTextIfChanged(h.title, title);
            h.title.setTypeface(item.isCurrent()
                    ? Typeface.create("sans-serif-medium", Typeface.BOLD)
                    : Typeface.DEFAULT);
            h.title.setTextColor(ui.color(item.isCurrent() ? R.color.music_primary : R.color.music_on_surface));

            SpannableStringBuilder sub = new SpannableStringBuilder();
            if (!artist.isEmpty()) sub.append(artist).append(" · ");
            if (item.kind() == 0 && !item.isCurrent() && item.isMine()) {
                int start = sub.length();
                sub.append("你点的");
                sub.setSpan(new ForegroundColorSpan(ui.color(R.color.music_primary)),
                        start, sub.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                sub.setSpan(new StyleSpan(Typeface.BOLD), start, sub.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else {
                sub.append(item.requester()).append(item.kind() == 2 ? " 播过" : " 点播");
            }
            h.sub.setText(sub);

            SpannableStringBuilder meta = new SpannableStringBuilder();
            if (item.kind() == 0) {
                if (item.isCurrent()) {
                    meta.append("正在播放");
                    meta.setSpan(new ForegroundColorSpan(ui.color(R.color.music_primary)),
                            0, meta.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    meta.setSpan(new StyleSpan(Typeface.BOLD), 0, meta.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                } else if (item.isNext()) {
                    meta.append("下一首");
                    int badgeEnd = meta.length();
                    meta.setSpan(new ForegroundColorSpan(ui.color(R.color.music_primary)),
                            0, badgeEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    meta.setSpan(new StyleSpan(Typeface.BOLD), 0, badgeEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    if (!item.etaLabel().isEmpty()) meta.append(" · ").append(item.etaLabel());
                } else {
                    if (item.aheadCount() > 0) {
                        meta.append("前面还有 ").append(String.valueOf(item.aheadCount())).append(" 首");
                    }
                    if (!item.etaLabel().isEmpty()) {
                        if (meta.length() > 0) meta.append(" · ");
                        meta.append(item.etaLabel());
                    }
                }
            }
            h.meta.setText(meta);
            h.meta.setVisibility(meta.length() > 0 ? View.VISIBLE : View.GONE);

            long dur = item.durationMs() > 0 ? item.durationMs() : (song == null ? 0 : song.durationMs());
            setTextIfChanged(h.duration, dur > 0 ? MusicCatalog.clock(dur) : "");
            h.duration.setVisibility(dur > 0 ? View.VISIBLE : View.GONE);

            int tint = ColorUtils.setAlphaComponent(ui.color(R.color.music_primary), 42);
            if (item.isCurrent()) {
                GradientDrawable activeBg = new GradientDrawable();
                activeBg.setCornerRadius(ui.dp(13));
                activeBg.setColor(ColorUtils.setAlphaComponent(ui.color(R.color.music_primary_container), 145));
                h.row.setBackground(new RippleDrawable(ColorStateList.valueOf(tint), activeBg,
                        ui.surface(R.color.music_primary_container, 13)));
            } else {
                GradientDrawable clearBg = new GradientDrawable();
                clearBg.setCornerRadius(ui.dp(13));
                clearBg.setColor(Color.TRANSPARENT);
                h.row.setBackground(new RippleDrawable(ColorStateList.valueOf(tint), clearBg,
                        ui.surface(R.color.music_surface_low, 13)));
            }

            if (item.kind() == 2) {
                boolean canReplay = room.can("add") || room.can("skip");
                h.more.setVisibility(canReplay ? View.VISIBLE : View.GONE);
                Runnable openHistoryActions = () -> showHistoryMenu(title, item.songId());
                h.more.setOnClickListener(v -> openHistoryActions.run());
                h.row.setClickable(canReplay);
                h.row.setOnClickListener(canReplay ? v -> openHistoryActions.run() : null);
                return;
            }

            boolean canSkip = room.can("skip");
            boolean hasMenu = !queueOptions(item).isEmpty();
            h.more.setVisibility(hasMenu ? View.VISIBLE : View.GONE);
            long snapshotRev = queueRevision;
            h.more.setOnClickListener(v -> showQueueItemMenu(title, item, snapshotRev));
            if (canSkip && !item.isCurrent()) {
                h.row.setClickable(true);
                h.row.setOnClickListener(v -> room.command("SELECT", "entry_id", item.entryId()));
                h.row.setOnLongClickListener(hasMenu ? v -> { showQueueItemMenu(title, item, snapshotRev); return true; } : null);
            } else if (hasMenu) {
                h.row.setClickable(true);
                h.row.setOnClickListener(v -> showQueueItemMenu(title, item, snapshotRev));
                h.row.setOnLongClickListener(null);
            } else {
                h.row.setClickable(false);
                h.row.setOnClickListener(null);
                h.row.setOnLongClickListener(null);
            }
        }
    }

    private void showHistoryMenu(String title, long songId) {
        ArrayList<String> labels = new ArrayList<>();
        if (room.can("add")) labels.add("点歌（排到队尾）");
        if (room.can("manage")) labels.add("下一首插播");
        if (room.can("skip")) labels.add("立即插播");
        if (labels.isEmpty()) return;
        MusicCatalog.Song song = songs.get(songId);
        choose(title, labels.toArray(new String[0]), idx -> {
            String op = switch (labels.get(idx)) {
                case "下一首插播" -> "PLAY_NEXT";
                case "立即插播" -> "PLAY";
                default -> "ADD";
            };
            if (song != null) activity.requestTogetherSong(room, song, op);
            else room.command(op, "song_id", songId);
        });
    }

    private ArrayList<String> queueOptions(QueueRow item) {
        ArrayList<String> options = new ArrayList<>();
        if (!room.active()) return options;
        boolean radio = "radio".equals(room.state.optString("preset"));
        if (room.can("skip") && !item.isCurrent()) options.add("立即插播");
        if (room.can("manage") && (radio || !item.isCurrent())) {
            if (!item.isCurrent() && !item.isNext() && activeQueuePosition >= 0) options.add("移到下一首");
            if (item.queueIndex() > (radio ? 0 : 1)) options.add("上移一位");
            if (item.queueIndex() + 1 < item.queueTotal()) options.add("下移一位");
        }
        if (!item.isCurrent() && (room.state.optLong("owner_id") == room.uid || item.requesterId() == room.uid))
            options.add("取消点歌");
        return options;
    }

    private void showQueueItemMenu(String title, QueueRow item, long expectedRev) {
        ArrayList<String> options = queueOptions(item);
        if (options.isEmpty()) return;
        choose(title, options.toArray(new String[0]), n -> {
            if (!room.active() || expectedRev != room.state.optLong("queue_revision")) {
                activity.notify("队列已变化，请重试");
                return;
            }
            switch (options.get(n)) {
                case "立即插播" -> room.command("SELECT", "entry_id", item.entryId());
                case "移到下一首" -> {
                    int targetIdx = item.queueIndex() < activeQueuePosition
                            ? activeQueuePosition : Math.min(item.queueTotal() - 1, activeQueuePosition + 1);
                    room.command("MOVE", "entry_id", item.entryId(), "index", targetIdx);
                }
                case "上移一位" -> room.command("MOVE", "entry_id", item.entryId(), "index", item.queueIndex() - 1);
                case "下移一位" -> room.command("MOVE", "entry_id", item.entryId(), "index", item.queueIndex() + 1);
                case "取消点歌" -> room.command("REMOVE", "entry_id", item.entryId());
            }
        });
    }

    private static final class SimpleHolder extends RecyclerView.ViewHolder {
        SimpleHolder(View view) { super(view); }
    }

    private static final class SongRowHolder extends RecyclerView.ViewHolder {
        final LinearLayout row;
        final ImageView cover;
        final TextView title;
        final TextView sub;
        final TextView meta;
        final TextView duration;
        final ImageButton more;

        SongRowHolder(LinearLayout row, ImageView cover, TextView title, TextView sub, TextView meta,
                      TextView duration, ImageButton more) {
            super(row);
            this.row = row;
            this.cover = cover;
            this.title = title;
            this.sub = sub;
            this.meta = meta;
            this.duration = duration;
            this.more = more;
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  Tab 1: Members (reused views keyed by user_id + readiness state)
    // ════════════════════════════════════════════════════════════════

    private static final class MemberRowViews {
        final LinearLayout row;
        final ImageView avatar;
        final TextView title;
        final TextView sub;
        final TextView manage;
        MemberRowViews(LinearLayout row, ImageView avatar, TextView title, TextView sub, TextView manage) {
            this.row = row; this.avatar = avatar; this.title = title; this.sub = sub; this.manage = manage;
        }
    }

    private void renderMembersIfDirty(JSONArray members, boolean owner, boolean admin,
                                      TogetherNetworkHealth.Level selfNetLevel) {
        String key = members.toString() + "|" + owner + "|" + admin + "|" + selfNetLevel + "|" + room.away;
        if (key.equals(lastMembersKey)) return;
        lastMembersKey = key;

        Set<Long> seen = new HashSet<>();
        List<LinearLayout> orderedRows = new ArrayList<>(members.length());
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m == null) continue;
            long uid = m.optLong("user_id");
            seen.add(uid);
            String role = m.optString("role");
            String name = m.optString("name");
            boolean online = m.optBoolean("online");
            int devices = Math.max(1, m.optInt("devices", 1));
            String readyState = m.optString("ready_state", online ? "online" : "offline");

            MemberRowViews views = memberRowCache.get(uid);
            if (views == null) {
                LinearLayout row = ui.row();
                row.setMinimumHeight(ui.dp(54));
                row.setPadding(0, ui.dp(4), 0, ui.dp(4));
                ImageView avatar = ui.cover(19);
                row.addView(avatar, new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38)));
                LinearLayout labels = ui.column();
                labels.setPaddingRelative(ui.dp(12), 0, ui.dp(8), 0);
                TextView title = ui.title("", 14);
                NativeViews.truncate(title, 1);
                TextView sub = ui.text("", 12, R.color.music_on_variant);
                labels.addView(title);
                labels.addView(sub);
                row.addView(labels, new LinearLayout.LayoutParams(0, WRAP, 1));
                TextView manage = pill("管理", false, () -> { });
                row.addView(manage, new LinearLayout.LayoutParams(WRAP, WRAP));
                views = new MemberRowViews(row, avatar, title, sub, manage);
                memberRowCache.put(uid, views);
            }

            activity.covers.show(views.avatar, m.optString("avatar"), R.drawable.ic_person);
            String roleName = "owner".equals(role) ? "房主" : "admin".equals(role) ? "管理员" : "成员";
            SpannableStringBuilder line1 = new SpannableStringBuilder(name + "  " + roleName);
            line1.setSpan(new ForegroundColorSpan(ui.color(!"member".equals(role)
                    ? R.color.music_primary : R.color.music_on_variant)),
                    name.length() + 2, line1.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            views.title.setText(line1);

            String statusLabel = formatMemberStatus(uid == room.uid, online, readyState, selfNetLevel, devices);
            boolean primaryTint = online && !"away".equals(readyState)
                    && !(uid == room.uid && (selfNetLevel == TogetherNetworkHealth.Level.RECONNECTING || room.away));
            setTextIfChanged(views.sub, statusLabel);
            views.sub.setTextColor(ui.color(primaryTint ? R.color.music_primary : R.color.music_on_variant));

            boolean canManage = uid != room.uid && (owner || (admin && "member".equals(role)));
            views.manage.setVisibility(canManage ? View.VISIBLE : View.GONE);
            if (canManage) {
                views.manage.setOnClickListener(v -> choose(name,
                        owner ? new String[]{"移出房间", "转让房主", "admin".equals(role) ? "撤销管理员" : "设为管理员"}
                              : new String[]{"移出房间"},
                        n -> {
                            if (n == 0) confirm("移出成员并撤销旧邀请？", () -> room.command("KICK", "user_id", uid));
                            if (n == 1) confirm("转让房主给 " + name + "？", () -> room.command("TRANSFER", "user_id", uid));
                            if (n == 2) room.command("ADMIN", "user_id", uid, "enabled", !"admin".equals(role));
                        }));
            }
            orderedRows.add(views.row);
        }
        memberRowCache.keySet().retainAll(seen);
        // Only mutate parent view order when membership list changed.
        boolean sameChildren = membersFields.getChildCount() == orderedRows.size();
        for (int i = 0; sameChildren && i < orderedRows.size(); i++) {
            if (membersFields.getChildAt(i) != orderedRows.get(i)) sameChildren = false;
        }
        if (!sameChildren) {
            membersFields.removeAllViews();
            for (LinearLayout row : orderedRows) {
                if (row.getParent() instanceof ViewGroup parent) parent.removeView(row);
                membersFields.addView(row, new LinearLayout.LayoutParams(FILL, WRAP));
            }
        }
    }

    static String formatMemberStatus(boolean isSelf, boolean online, String readyState,
                                     TogetherNetworkHealth.Level selfNetLevel, int devices) {
        if (isSelf && selfNetLevel == TogetherNetworkHealth.Level.RECONNECTING) return "正在重连";
        if (!online) return "离线";
        String base = switch (readyState) {
            case "preparing" -> "准备中";
            case "ready" -> "已就绪";
            case "away" -> "暂时离开";
            case "offline" -> "离线";
            default -> "在线";
        };
        return devices > 1 ? base + " · " + devices + " 台设备" : base;
    }

    // ════════════════════════════════════════════════════════════════
    //  Tab 2: Telegram-Style Native Chat + Outbox States + DiffUtil
    // ════════════════════════════════════════════════════════════════

    private record ChatItem(String stableKey, String id, String clientId, int viewType, long userId,
                            String name, String text, String time, boolean isEmoji, boolean showSender,
                            boolean showAvatarTail, boolean canDelete,
                            TogetherChatState.Status localStatus, String errorReason) { }

    private void renderChatIfDirty(JSONObject s, boolean owner, boolean admin) {
        boolean chatEnabled = s.optBoolean("chat", true);
        boolean showMessages = prefs.getBoolean("together_messages", true);
        JSONArray events = s.optJSONArray("events");
        if (events == null) events = new JSONArray();

        StringBuilder sig = new StringBuilder();
        sig.append(chatEnabled).append('|').append(showMessages).append('|')
                .append(owner).append('|').append(admin).append('|')
                .append(room.chatState.version()).append('|').append(events.length());
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e != null) sig.append(',').append(e.optString("id"));
        }
        String key = sig.toString();
        if (key.equals(lastChatKey)) return;
        lastChatKey = key;

        chatClosedHint.setVisibility(chatEnabled ? View.GONE : View.VISIBLE);
        composerWrap.setVisibility(chatEnabled ? View.VISIBLE : View.GONE);

        if (!showMessages) {
            chatAdapter.submit(List.of());
            chatEmptyBox.setVisibility(View.VISIBLE);
            setTextIfChanged(chatEmptyText, "已在设置中隐藏房间消息");
            chatShowBtn.setVisibility(View.VISIBLE);
            jumpLatest.setVisibility(View.GONE);
            return;
        }

        boolean wasAtBottom = isAtChatBottom();
        boolean hadPrevious = chatAdapter.getItemCount() > 0;
        int anchorPos = chatLayout.findFirstVisibleItemPosition();
        View anchorView = anchorPos >= 0 ? chatLayout.findViewByPosition(anchorPos) : null;
        int anchorTop = anchorView == null ? 0 : anchorView.getTop();

        long serverNow = SystemClock.elapsedRealtime() + room.wire.clock.offset;
        long wallNow = System.currentTimeMillis();
        SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());

        List<ChatItem> items = new ArrayList<>(events.length() + room.chatState.entries().size());
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e == null) continue;
            String kind = e.optString("kind");
            boolean userMsg = "CHAT".equals(kind) || "EMOJI".equals(kind);
            long uid = e.optLong("user_id");
            String name = e.optString("name");
            String eventId = e.optString("id");
            if (!userMsg) {
                String sysText = name + switch (kind) {
                    case "JOINED" -> " 加入了房间";
                    case "LEFT" -> " 离开了房间";
                    case "OWNER" -> " 成为了房主";
                    case "REQUEST" -> " 点播了 " + songTitle(e.optLong("text"));
                    default -> " · " + e.optString("text");
                };
                items.add(new ChatItem("eid:" + eventId, eventId, "", 0, uid, name, sysText, "",
                        false, false, false, false, null, ""));
                continue;
            }
            boolean self = uid == room.uid;
            JSONObject prev = i > 0 ? events.optJSONObject(i - 1) : null;
            JSONObject next = i + 1 < events.length() ? events.optJSONObject(i + 1) : null;
            boolean samePrev = prev != null
                    && ("CHAT".equals(prev.optString("kind")) || "EMOJI".equals(prev.optString("kind")))
                    && prev.optLong("user_id") == uid;
            boolean sameNext = next != null
                    && ("CHAT".equals(next.optString("kind")) || "EMOJI".equals(next.optString("kind")))
                    && next.optLong("user_id") == uid;

            long atMs = e.optLong("at_ms");
            String time = "";
            if (atMs > 0 && serverNow >= atMs && serverNow - atMs < 86_400_000L * 7) {
                time = clockFmt.format(new Date(wallNow - Math.max(0, serverNow - atMs)));
            }
            String clientId = e.optString("client_id", "");
            String stableKey = !clientId.isEmpty() ? "cid:" + clientId : "eid:" + eventId;
            TogetherChatState.Status sentStatus = self && room.chatState.wasConfirmed(clientId)
                    ? TogetherChatState.Status.SENT : null;
            items.add(new ChatItem(stableKey, eventId, clientId, self ? 2 : 1, uid, name, e.optString("text"),
                    time, "EMOJI".equals(kind), !self && !samePrev, !sameNext, owner || admin || self,
                    sentStatus, ""));
        }

        // Append local SENDING / RETRYING / FAILED outbox items (merged seamlessly by cid: key upon ack).
        for (TogetherChatState.OutboxEntry pending : room.chatState.entries()) {
            String time = clockFmt.format(new Date(wallNow));
            items.add(new ChatItem("cid:" + pending.clientId, "", pending.clientId, 2, room.uid, "我",
                    pending.text, time, "EMOJI".equals(pending.kind), false, true, false,
                    pending.status, pending.errorReason));
        }

        chatAdapter.submit(items);
        if (items.isEmpty()) {
            chatEmptyBox.setVisibility(View.VISIBLE);
            setTextIfChanged(chatEmptyText, chatEnabled ? "还没有消息，打个招呼或发表情吧" : "暂无房间动态");
            chatShowBtn.setVisibility(View.GONE);
            jumpLatest.setVisibility(View.GONE);
            return;
        }
        chatEmptyBox.setVisibility(View.GONE);

        if (section != 2) return;

        if (!hadPrevious || wasAtBottom) {
            chatLayout.scrollToPosition(items.size() - 1);
            chatList.post(() -> {
                if (chatAdapter.getItemCount() > 0) chatLayout.scrollToPosition(chatAdapter.getItemCount() - 1);
                updateJumpLatest();
            });
        } else {
            if (anchorPos >= 0 && anchorPos < items.size()) {
                chatLayout.scrollToPositionWithOffset(anchorPos, anchorTop);
            }
            updateJumpLatest();
        }
    }

    private final class ChatAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private static final Object PAYLOAD_STATUS = new Object();
        private List<ChatItem> items = List.of();

        void submit(List<ChatItem> next) {
            List<ChatItem> previous = this.items;
            if (previous.isEmpty()) {
                this.items = next;
                notifyDataSetChanged();
                return;
            }
            DiffUtil.DiffResult diff = DiffUtil.calculateDiff(new DiffUtil.Callback() {
                @Override public int getOldListSize() { return previous.size(); }
                @Override public int getNewListSize() { return next.size(); }
                @Override public boolean areItemsTheSame(int o, int n) {
                    return previous.get(o).stableKey().equals(next.get(n).stableKey());
                }
                @Override public boolean areContentsTheSame(int o, int n) {
                    return previous.get(o).equals(next.get(n));
                }
                @Override public Object getChangePayload(int o, int n) {
                    ChatItem a = previous.get(o), b = next.get(n);
                    return a.viewType() == b.viewType() && a.text().equals(b.text()) ? PAYLOAD_STATUS : null;
                }
            });
            this.items = next;
            diff.dispatchUpdatesTo(this);
        }

        @Override public int getItemCount() { return items.size(); }
        @Override public int getItemViewType(int position) { return items.get(position).viewType(); }

        @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            if (viewType == 0) {
                LinearLayout wrap = ui.row();
                wrap.setLayoutParams(new RecyclerView.LayoutParams(FILL, WRAP));
                wrap.setGravity(Gravity.CENTER);
                wrap.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(4));
                TextView pill = ui.text("", 11, R.color.music_on_variant);
                pill.setGravity(Gravity.CENTER);
                pill.setPadding(ui.dp(11), ui.dp(4), ui.dp(11), ui.dp(4));
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(ui.dp(12));
                bg.setColor(ColorUtils.setAlphaComponent(ui.color(R.color.music_surface_low), 210));
                pill.setBackground(bg);
                wrap.addView(pill, new LinearLayout.LayoutParams(WRAP, WRAP));
                return new SystemChatHolder(wrap, pill);
            }
            boolean self = viewType == 2;
            LinearLayout row = ui.row();
            row.setLayoutParams(new RecyclerView.LayoutParams(FILL, WRAP));
            row.setGravity((self ? Gravity.END : Gravity.START) | Gravity.BOTTOM);
            row.setPaddingRelative(self ? ui.dp(48) : 0, ui.dp(2), self ? 0 : ui.dp(40), ui.dp(2));

            ImageView avatar = null;
            if (!self) {
                avatar = ui.cover(14);
                LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(ui.dp(28), ui.dp(28));
                ap.setMarginEnd(ui.dp(7));
                row.addView(avatar, ap);
            }

            LinearLayout bubble = ui.column();
            bubble.setMinimumWidth(ui.dp(56));
            bubble.setPadding(ui.dp(11), ui.dp(7), ui.dp(11), ui.dp(6));

            TextView sender = ui.text("", 12, R.color.music_primary);
            sender.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            NativeViews.truncate(sender, 1);
            bubble.addView(sender, new LinearLayout.LayoutParams(WRAP, WRAP));

            TextView body = ui.text("", 14, self ? R.color.music_on_primary_container : R.color.music_on_surface);
            body.setLineSpacing(ui.dp(2), 1f);
            bubble.addView(body, new LinearLayout.LayoutParams(WRAP, WRAP));

            TextView time = ui.text("", 10, self ? R.color.music_on_primary_container : R.color.music_on_variant);
            if (self) time.setTextColor(ColorUtils.setAlphaComponent(ui.color(R.color.music_on_primary_container), 185));
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(WRAP, WRAP);
            tp.gravity = Gravity.END;
            tp.topMargin = ui.dp(2);
            bubble.addView(time, tp);

            row.addView(bubble, new LinearLayout.LayoutParams(WRAP, WRAP));
            return new BubbleChatHolder(row, avatar, bubble, sender, body, time);
        }

        @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position, List<Object> payloads) {
            if (!payloads.isEmpty() && payloads.stream().allMatch(p -> p == PAYLOAD_STATUS)
                    && holder instanceof BubbleChatHolder h) {
                bindStatusAndClicks(h, items.get(position));
                return;
            }
            onBindViewHolder(holder, position);
        }

        @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            ChatItem item = items.get(position);
            if (item.viewType() == 0) {
                setTextIfChanged(((SystemChatHolder) holder).pill, item.text());
                return;
            }
            BubbleChatHolder h = (BubbleChatHolder) holder;
            boolean self = item.viewType() == 2;
            LinearLayout.LayoutParams rowParams = (LinearLayout.LayoutParams) h.bubble.getLayoutParams();
            rowParams.topMargin = ui.dp(item.showSender() ? 4 : 1);

            if (h.avatar != null) {
                if (item.showAvatarTail()) {
                    h.avatar.setVisibility(View.VISIBLE);
                    activity.covers.show(h.avatar, memberAvatars.getOrDefault(item.userId(), ""), R.drawable.ic_person);
                } else {
                    h.avatar.setVisibility(View.INVISIBLE);
                }
            }

            h.sender.setVisibility(!self && item.showSender() ? View.VISIBLE : View.GONE);
            if (!self && item.showSender()) setTextIfChanged(h.sender, item.name());

            setTextIfChanged(h.body, item.text());
            h.body.setTextSize(item.isEmoji() ? 24 : 14.5f);

            float r = ui.dp(16);
            float tail = item.showAvatarTail() ? ui.dp(5) : r;
            float[] radii = self
                    ? new float[]{r, r, r, r, tail, tail, r, r}
                    : new float[]{r, r, r, r, r, r, tail, tail};
            GradientDrawable shape = new GradientDrawable();
            shape.setCornerRadii(radii);
            shape.setColor(ui.color(self ? R.color.music_primary_container : R.color.music_surface_low));
            GradientDrawable mask = new GradientDrawable();
            mask.setCornerRadii(radii);
            mask.setColor(Color.WHITE);
            int rippleTint = ColorUtils.setAlphaComponent(
                    ui.color(self ? R.color.music_on_primary_container : R.color.music_primary), 36);
            h.bubble.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleTint), shape, mask));

            bindStatusAndClicks(h, item);
        }

        private void bindStatusAndClicks(BubbleChatHolder h, ChatItem item) {
            boolean self = item.viewType() == 2;
            String meta = item.time();
            int metaColor = self
                    ? ColorUtils.setAlphaComponent(ui.color(R.color.music_on_primary_container), 185)
                    : ui.color(R.color.music_on_variant);
            if (item.localStatus() == TogetherChatState.Status.SENDING) {
                meta = "发送中…";
            } else if (item.localStatus() == TogetherChatState.Status.RETRYING) {
                meta = "重试中…";
            } else if (item.localStatus() == TogetherChatState.Status.FAILED) {
                meta = "! 发送失败 · 点击重试";
                metaColor = ui.color(R.color.music_error);
            } else if (item.localStatus() == TogetherChatState.Status.SENT) {
                meta = (meta.isEmpty() ? "" : meta + " ") + "✓";
            }
            setTextIfChanged(h.time, meta);
            h.time.setTextColor(metaColor);
            h.time.setVisibility(meta.isEmpty() ? View.GONE : View.VISIBLE);

            Runnable openBubbleMenu = () -> {
                if (item.localStatus() == TogetherChatState.Status.FAILED) showFailedMessageMenu(item);
                else if (item.localStatus() == null || item.localStatus() == TogetherChatState.Status.SENT) showMessageMenu(item);
            };
            h.bubble.setOnClickListener(v -> openBubbleMenu.run());
            h.bubble.setOnLongClickListener(v -> { openBubbleMenu.run(); return true; });
        }
    }

    private void showFailedMessageMenu(ChatItem item) {
        String header = item.errorReason().isEmpty() ? "消息发送失败" : item.errorReason();
        String[] actions = {"重新发送", "重新编辑", "复制内容", "删除此条失败消息"};
        choose(header, actions, idx -> {
            switch (idx) {
                case 0 -> room.retryChat(item.clientId());
                case 1 -> {
                    String currentDraft = chatInput.getText().toString();
                    Runnable applyEdit = () -> {
                        room.chatState.remove(item.clientId());
                        restoringDraft = true;
                        chatInput.setText(item.text());
                        chatInput.setSelection(item.text().length());
                        restoringDraft = false;
                        saveCurrentDraft();
                        updateSendButton();
                        chatInput.requestFocus();
                        room.changed();
                    };
                    if (!currentDraft.trim().isEmpty()) {
                        confirm("输入框中已有未发送文字，替换为这条失败消息重新编辑？", applyEdit);
                    } else {
                        applyEdit.run();
                    }
                }
                case 2 -> {
                    ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("房间消息", item.text()));
                        activity.notify("已复制");
                    }
                }
                case 3 -> {
                    room.chatState.remove(item.clientId());
                    room.changed();
                }
            }
        });
    }

    private void showMessageMenu(ChatItem item) {
        ArrayList<String> actions = new ArrayList<>();
        actions.add("复制内容");
        if (item.canDelete() && !item.id().isEmpty()) actions.add("删除消息");
        choose(item.name(), actions.toArray(new String[0]), idx -> {
            if (idx == 0) {
                ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("房间消息", item.text()));
                    activity.notify("已复制");
                }
            } else if (idx == 1) {
                confirm("删除这条消息？", () -> room.command("DELETE_MESSAGE", "id", item.id()));
            }
        });
    }

    private static final class SystemChatHolder extends RecyclerView.ViewHolder {
        final TextView pill;
        SystemChatHolder(View root, TextView pill) { super(root); this.pill = pill; }
    }

    private static final class BubbleChatHolder extends RecyclerView.ViewHolder {
        final ImageView avatar;
        final LinearLayout bubble;
        final TextView sender;
        final TextView body;
        final TextView time;

        BubbleChatHolder(View root, ImageView avatar, LinearLayout bubble, TextView sender,
                         TextView body, TextView time) {
            super(root);
            this.avatar = avatar;
            this.bubble = bubble;
            this.sender = sender;
            this.body = body;
            this.time = time;
        }
    }

    // ════════════════════════════════════════════════════════════════
    //  Tab 3: Settings (dirty-checked: NEVER rebuilt on chat/queue/vote)
    // ════════════════════════════════════════════════════════════════

    private void renderSettingsIfDirty(JSONObject s, boolean owner, int presetIdx, int modeIdx, String rightsKey) {
        String key = owner + "|" + presetIdx + "|" + modeIdx + "|" + rightsKey
                + "|" + s.optBoolean("chat", true) + "|" + room.can("manage")
                + "|" + prefs.getBoolean("together_dynamic", true)
                + "|" + prefs.getBoolean("together_messages", true)
                + "|" + prefs.getString("preload_next_mode", PlaybackPreloadCache.MODE_SMART)
                + "|" + prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE)
                + "|" + prefs.getString("together_media_control", "local")
                + "|" + localSettingsVersion;
        if (key.equals(lastSettingsKey)) return;
        lastSettingsKey = key;
        settingsBuildCount++;

        settingsFields.removeAllViews();
        checkRow(settingsFields, "动态变速校准", prefs.getBoolean("together_dynamic", true), v -> {
            prefs.edit().putBoolean("together_dynamic", v).apply();
            localSettingsVersion++;
        });
        checkRow(settingsFields, "显示房间消息", prefs.getBoolean("together_messages", true), enabled -> {
            prefs.edit().putBoolean("together_messages", enabled).apply();
            localSettingsVersion++;
            room.changed();
        });

        String preloadMode = prefs.getString("preload_next_mode", PlaybackPreloadCache.MODE_SMART);
        String preloadLabel = PlaybackPreloadCache.MODE_OFF.equals(preloadMode) ? "关闭"
                : PlaybackPreloadCache.MODE_WIFI_ONLY.equals(preloadMode) ? "仅 Wi-Fi" : "智能预加载";
        ui.add(settingsFields, ui.textButton("提前加载下一首 · " + preloadLabel, () -> {
            String[] keys = {PlaybackPreloadCache.MODE_OFF, PlaybackPreloadCache.MODE_SMART, PlaybackPreloadCache.MODE_WIFI_ONLY};
            String[] names = {"关闭", "智能预加载（推荐）", "仅 Wi-Fi"};
            int selected = Math.max(0, Arrays.asList(keys).indexOf(
                    prefs.getString("preload_next_mode", PlaybackPreloadCache.MODE_SMART)));
            chooseSingle("提前加载下一首", names, selected, i -> {
                prefs.edit().putString("preload_next_mode", keys[i]).apply();
                activity.refreshPlaybackPreferences();
                localSettingsVersion++;
                render();
            });
        }), 6);

        String qualityPolicy = prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE);
        String qualityLabel = AdaptiveQualityController.POLICY_SMOOTH.equals(qualityPolicy) ? "优先流畅"
                : AdaptiveQualityController.POLICY_LOCKED.equals(qualityPolicy) ? "始终使用首选音质" : "智能适应网络";
        ui.add(settingsFields, ui.textButton("音质适应策略 · " + qualityLabel, () -> {
            String[] keys = {AdaptiveQualityController.POLICY_ADAPTIVE, AdaptiveQualityController.POLICY_SMOOTH, AdaptiveQualityController.POLICY_LOCKED};
            String[] names = {"智能适应网络（推荐）", "优先流畅", "始终使用首选音质"};
            int selected = Math.max(0, Arrays.asList(keys).indexOf(
                    prefs.getString("adaptive_quality_policy", AdaptiveQualityController.POLICY_ADAPTIVE)));
            chooseSingle("音质适应策略", names, selected, i -> {
                prefs.edit().putString("adaptive_quality_policy", keys[i]).apply();
                activity.refreshPlaybackPreferences();
                localSettingsVersion++;
                render();
            });
        }), 6);

        String mediaPolicy = prefs.getString("together_media_control", "local");
        ui.add(settingsFields, ui.textButton("耳机与系统媒体控制 · " + ("room".equals(mediaPolicy) ? "按房间权限" : "仅控制本机"), () -> {
            String[] keys = {"local", "room"};
            String[] names = {"仅控制本机（推荐）", "按房间权限控制播放"};
            int selected = "room".equals(prefs.getString("together_media_control", "local")) ? 1 : 0;
            chooseSingle("耳机与系统媒体控制", names, selected, i -> {
                prefs.edit().putString("together_media_control", keys[i]).apply();
                activity.refreshPlaybackPreferences();
                localSettingsVersion++;
                render();
            });
        }), 6);

        if (!"radio".equals(s.optString("preset"))) {
            ui.add(settingsFields, ui.text("按队列顺序播放，播完等待下一次点歌。", 13, R.color.music_on_variant), 6);
        } else if (room.can("manage")) {
            ui.add(settingsFields, ui.textButton("播放模式 · " + MODE_NAMES[modeIdx],
                    () -> chooseSingle("播放模式", MODE_NAMES, modeIdx, i -> room.command("MODE", "mode", MODES[i]))), 6);
        }
        if (!owner) return;
        ui.add(settingsFields, ui.title("房主权限管理", 14), 14);
        ui.add(settingsFields, ui.text("切换模式预设会重置下方五项成员权限。", 12, R.color.music_on_variant), 2);
        ui.add(settingsFields, ui.textButton("模式预设 · " + PRESET_NAMES[presetIdx],
                () -> chooseSingle("房间模式", PRESET_NAMES, presetIdx, i -> room.command("SETTINGS", "preset", PRESETS[i]))), 6);
        JSONArray old = s.optJSONArray("rights");
        if (old == null) old = new JSONArray();
        JSONArray currentRights = old;
        for (int i = 0; i < RIGHTS.length; i++) {
            String rKey = RIGHTS[i];
            boolean allowed = false;
            for (int j = 0; j < currentRights.length(); j++) if (rKey.equals(currentRights.optString(j))) allowed = true;
            checkRow(settingsFields, LABELS[i], allowed, on -> {
                JSONArray next = new JSONArray();
                for (int j = 0; j < currentRights.length(); j++) {
                    if (!rKey.equals(currentRights.optString(j))) next.put(currentRights.optString(j));
                }
                if (on) next.put(rKey);
                room.command("SETTINGS", "rights", next);
            });
        }
        checkRow(settingsFields, "允许房间聊天", s.optBoolean("chat", true),
                on -> room.command("SETTINGS", "chat", on, "rights", currentRights));
        ui.add(settingsFields, ui.textButton("更换邀请链接", () -> confirm(
                "原链接将立即失效，确认更换并复制新链接？", () -> room.command("ROTATE_INVITE"))), 8);
        ui.add(settingsFields, ui.text("更换邀请链接后，请把新链接发给受邀者。", 12, R.color.music_on_variant), 4);
    }
}

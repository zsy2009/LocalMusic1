package org.musiccloud.android;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.OptIn;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AlertDialog;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionResult;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import okhttp3.Response;

import static org.musiccloud.android.MusicCloudApi.json;
import static org.musiccloud.android.MusicCloudApi.text;
import static org.musiccloud.android.NativeViews.FILL;
import static org.musiccloud.android.NativeViews.WRAP;

@OptIn(markerClass = UnstableApi.class)
public final class MainActivity extends AppCompatActivity implements LibraryScreen.Actions, PlaybackScreen.Actions {
    private static final long RHYTHM_INTERVAL_MS = 55;

    final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService workers = Executors.newFixedThreadPool(4);
    private final Runnable progress = this::updateProgress;
    private final Runnable rhythmTick = this::readRhythm;
    private final Bundle rhythmArguments = new Bundle();
    private final Runnable searchDelay = () -> { searchPending = false; renderLibrary(true); };
    private final Runnable accountChanged = () -> main.post(this::checkAccount);
    private final Map<Long, MusicCatalog.Song> byId = new HashMap<>();
    private TogetherDialog roomDialog;
    private boolean togetherEnabled;
    private long activeDuplicatePromptSongId;
    private TogetherPlayer room() {
        TogetherPlayer p = PlaybackService.together();
        return p != null && p.active() ? p : null;
    }
    private TogetherPlayer observedRoom;
    private final Runnable refreshPreview = this::updateControls;

    private void observeRoom(TogetherPlayer next) {
        if (observedRoom == next) return;
        if (observedRoom != null && observedRoom.previewListener == refreshPreview)
            observedRoom.previewListener = null;
        observedRoom = next;
        if (next != null) next.previewListener = refreshPreview;
    }

    private void updatePreview() {
        if (playback == null) return;
        TogetherPlayer p = room();
        if (p != null && account != null && p.uid == account.userId) {
            boolean waiting = p.isWaitingForTrack();
            String title = null;
            boolean repeat = false;
            if (!waiting) {
                JSONObject next = p.state.optJSONObject("next");
                JSONObject currentEntry = p.state.optJSONObject("current");
                repeat = next != null && currentEntry != null
                        && next.optString("entry_id").equals(currentEntry.optString("entry_id"));
                long id = next == null ? 0 : next.optLong("song_id");
                MusicCatalog.Song song = byId.get(id);
                title = next == null ? "暂无歌曲" : song == null ? "歌曲 #" + id : previewTitle(song);
            }
            boolean chat = p.messagesVisible();
            String latest = p.inbox.latest;
            if (latest.isEmpty() && !p.state.optBoolean("chat", true)) latest = "房主已关闭聊天";
            playback.preview.render(title, repeat, chat ? latest : null, p.inbox.count());
            return;
        }
        playback.preview.render(null, false, null, 0);
    }

    private static String previewTitle(MusicCatalog.Song song) {
        return song.title() + (song.artists().isEmpty() ? "" : " · " + song.artists());
    }

    @Override public void openRoomChat() { if (room() != null) together(true); }
    private void together() { together(false); }
    private void together(boolean chat) { together(chat, null); }
    void together(boolean chat, String focusEntryId) {
        TogetherPlayer p = PlaybackService.together();
        if (p == null || !libraryLoaded || account == null) { player.connect(); notify("请等待曲库和播放器就绪"); return; }
        p.bind(api, account, byId);
        if (p.wire == null) return;
        if (roomDialog != null) roomDialog.close();
        roomDialog = new TogetherDialog(this, p, byId);
        roomDialog.show();
        if (chat) roomDialog.selectSection(2);
        else if (focusEntryId != null && !focusEntryId.isEmpty()) roomDialog.focusQueueEntry(focusEntryId);
    }

    void requestTogetherSong(TogetherPlayer p, MusicCatalog.Song song, String op) {
        if (p == null || !p.active() || song == null) return;
        TogetherQueueEstimator.DuplicateMatch match = TogetherQueueEstimator.findDuplicate(p.state, song.id());
        if ("PLAY".equals(op)) {
            if (match == null) {
                p.command("PLAY", "song_id", song.id());
                return;
            }
            if (match.isCurrent()) {
                notify("这首歌正在播放");
                return;
            }
            if (match.totalPendingMatches() == 1) {
                p.command("SELECT", "entry_id", match.entryId());
                return;
            }
            // Multiple independent pending entries for the same song_id: never merge other users' requests silently.
            ui.dialog("队列中有 " + match.totalPendingMatches() + " 条相同歌曲点播")
                    .setMessage(song.title() + "\n" + song.artists()
                            + "\n\n可优先移动最前的条目立即播放（保留其余点播），或新增一条独立点播。")
                    .setPositiveButton("移动已有条目", (d, w) -> {
                        TogetherQueueEstimator.DuplicateMatch fresh = TogetherQueueEstimator.findDuplicate(p.state, song.id());
                        if (fresh != null && !fresh.isCurrent()) p.command("SELECT", "entry_id", fresh.entryId());
                        else p.command("PLAY", "song_id", song.id());
                    })
                    .setNeutralButton("新增并插播", (d, w) -> p.command("PLAY", "song_id", song.id()))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        if (match == null) {
            p.command(op, "song_id", song.id());
            return;
        }
        if (activeDuplicatePromptSongId == song.id()) return;
        activeDuplicatePromptSongId = song.id();
        if (match.isCurrent()) {
            ui.dialog("这首歌正在播放")
                    .setMessage("这首歌正在播放，是否排到队尾再听一次？\n\n" + song.title() + "\n" + song.artists())
                    .setPositiveButton("再听一次", (d, w) -> p.command(op, "song_id", song.id()))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setOnDismissListener(d -> { if (activeDuplicatePromptSongId == song.id()) activeDuplicatePromptSongId = 0L; })
                    .show();
            return;
        }
        String ahead = match.aheadCount() == 0 ? "下一首即将播放" : "前面还有 " + match.aheadCount() + " 首";
        ui.dialog("这首歌已经在队列中")
                .setMessage(song.title() + "\n" + song.artists() + "\n\n由 " + match.requester() + " 点播\n" + ahead)
                .setPositiveButton("仍然点歌", (d, w) -> p.command(op, "song_id", song.id()))
                .setNeutralButton("查看队列", (d, w) -> {
                    TogetherQueueEstimator.DuplicateMatch fresh = TogetherQueueEstimator.findDuplicate(p.state, song.id());
                    together(false, fresh != null ? fresh.entryId() : match.entryId());
                })
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener(d -> { if (activeDuplicatePromptSongId == song.id()) activeDuplicatePromptSongId = 0L; })
                .show();
    }
    private final Map<Long, MusicCatalog.Song> liked = new LinkedHashMap<>();
    private final Set<Long> changingLikes = new HashSet<>();
    private final Set<Long> selectedSongs = new HashSet<>();
    private final Set<Long> visibleSongIds = new LinkedHashSet<>();
    private boolean selectionMode;
    private boolean searchPending;
    private int selectionRevision;
    private boolean batchBusy;

    MusicCloudApi api;
    NativeViews ui;
    NativeFiles files;
    CoverImages covers;
    CoverCacheSettings coverSettings;
    SongDownloadSettings downloads;
    JSONObject profile;
    SharedPreferences prefs;
    private MusicCloudApi.Account account;
    private AppPages extras;
    private AccountScreen settings;
    private NativePlayer player;
    private AppUpdates updates;
    private NetworkChanges network;
    private FrameLayout root;
    private LinearLayout home;
    private BottomNavigationView navigation;
    private FrameLayout pages;
    private LibraryScreen library;
    private PlaybackScreen playback;
    private LibraryScreen.Group group = LibraryScreen.Group.SONGS;
    private int tab = R.id.nav_library;
    private String query = "";
    private String folder;
    private MusicCatalog.Playlist playlist;
    private SongFilter songFilter;
    private List<MusicCatalog.Song> songs = Collections.emptyList();
    private List<MusicCatalog.Song> playlistSongs = Collections.emptyList();
    private List<MusicCatalog.Playlist> playlists = Collections.emptyList();
    private MusicCatalog.Song current;
    private AudioQuality qualityInfo = AudioQuality.UNKNOWN;
    private boolean qualityLoading;
    private boolean showQualityWhenLoaded;
    private AlertDialog trackQualityDialog;
    private int qualityRequest;
    private Selection pending;
    private boolean shown;
    private boolean exitRequested;
    private boolean playerOpen;
    private boolean restorePlayerOpen;
    private boolean lyricsOpen;
    private boolean recoveringLogin;
    private boolean connecting;
    private boolean libraryLoaded;
    private boolean restoreAttempted;
    private boolean preservePage;
    private int accountScrollY;
    private Location location;
    private boolean returnToSource;
    private boolean songsLoading;
    private boolean favoritesLoading;
    private boolean playlistsLoading;
    private boolean playlistLoading;
    private boolean lyricsRequested;
    private String songsError = "";
    private String favoritesError = "";
    private String playlistsError = "";
    private String playlistError = "";
    private int playlistRequest;
    private int favoriteRevision;
    private int playlistRevision;
    private int lyricRequest;
    private String translationId = "";
    private JSONObject translatedRows;
    private boolean translating;
    private boolean translationFailed;
    private int playerMode;
    private float speed;
    private boolean muted;
    private boolean visualizer;
    private boolean savingVisualizer;
    private int visualizerRevision;
    private boolean readingRhythm;
    private int rhythmGeneration;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        api = MusicCloudApi.get(this);
        prefs = getSharedPreferences("native_preferences", MODE_PRIVATE);
        String priorTheme = getPreferences(MODE_PRIVATE).getString("theme_color", ThemeColors.SYSTEM);
        ui = new NativeViews(this, new ThemeColors(this, prefs.getString("theme", priorTheme)), this::motionRequested);
        rhythmArguments.putBoolean(PlaybackService.SPECTRUM_ENABLED, true);
        covers = new CoverImages(api);
        files = new NativeFiles(this);
        coverSettings = new CoverCacheSettings(this);
        downloads = new SongDownloadSettings(this);
        player = new NativePlayer(this, this::playbackChanged, this::playerConnected, this::playerDisconnected);
        api.watchAccount(accountChanged);
        network = new NetworkChanges(this, main, this::networkAvailable);
        if (state != null) {
            preservePage = state.containsKey("tab");
            accountScrollY = state.getInt("accountScrollY");
            tab = state.getInt("tab", tab);
            group = LibraryScreen.Group.values()[state.getInt("group")];
            query = state.getString("query", "");
            folder = state.getString("folder");
            if (state.containsKey("playlistId")) {
                playlist = new MusicCatalog.Playlist(state.getLong("playlistId"), state.getString("playlistName", "歌单"));
            }
            String filterName = state.getString("songFilterName");
            if (filterName != null) {
                songFilter = new SongFilter(state.getBoolean("songFilterArtist") ? SongField.ARTIST : SongField.ALBUM, filterName);
            }
            restorePlayerOpen = state.getBoolean("playerOpen");
            lyricsOpen = state.getBoolean("lyricsOpen");
        }

        root = new FrameLayout(this);
        int surfaceColor = ui.color(R.color.music_surface);
        root.setBackgroundColor(surfaceColor);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(surfaceColor));
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets padding = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        setContentView(root);
        var bars = WindowCompat.getInsetsController(getWindow(), root);
        boolean light = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                != Configuration.UI_MODE_NIGHT_YES;
        bars.setAppearanceLightStatusBars(light);
        bars.setAppearanceLightNavigationBars(light);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (playerOpen && playback != null && playback.lyricsVisible()) playback.showLyrics(false);
                else if (playerOpen && home != null) open(false);
                else if (!goBackFromLibrary()) {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                    setEnabled(true);
                }
            }
        });
        if (api.canRestore()) bootstrap(null, null);
        else showLogin("");
        updates = new AppUpdates(this, state);
        updates.check();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        updates.saveState(state);
        state.putInt("tab", tab);
        state.putInt("accountScrollY", settings == null ? accountScrollY : settings.view.getScrollY());
        state.putInt("group", group.ordinal());
        state.putString("query", query);
        state.putString("folder", folder);
        if (playlist != null) {
            state.putLong("playlistId", playlist.id());
            state.putString("playlistName", playlist.name());
        }
        if (songFilter != null) {
            state.putString("songFilterName", songFilter.name());
            state.putBoolean("songFilterArtist", songFilter.field() == SongField.ARTIST);
        }
        state.putBoolean("playerOpen", playerOpen || restorePlayerOpen);
        state.putBoolean("lyricsOpen", playback != null && playback.lyricsVisible());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        updates.readIntent(intent);
        if (account != null) downloads.readIntent(intent);
    }

    @Override protected void onStart() {
        super.onStart();
        shown = true;
        observeRoom(PlaybackService.together());
        updatePreview();
        if (account != null) player.connect();
        if (playerOpen && playback != null) playback.centerLyric();
        if (returnToSource && current != null && !playerOpen && !selectionMode && tab != R.id.nav_account) {
            locate();
        }
        returnToSource = false;
        if (settings != null) {
            settings.refreshPlaybackPreferences();
            settings.refreshMotionSummary();
            if (tab == R.id.nav_account) settings.refreshNetworkInfo();
        }
        main.post(progress);
        updateRhythmSampling();
    }

    private int downloadScan;

    private void refreshDownloads() {
        if (library == null || account == null || !shown) return;
        var store = SongDownloadStore.get(this);
        int scan = ++downloadScan;
        var changes = new java.util.HashMap<Long, Boolean>();
        store.onCacheChange = (owner, song, cached) -> main.post(() -> {
            if (scan != downloadScan || account == null || owner != account.userId || library == null) return;
            changes.put(song, cached);
            library.downloadChanged(song, cached);
        });
        request(owner -> store.cachedSongs(owner.userId), ids -> {
            if (scan != downloadScan || library == null) return;
            changes.forEach((song, cached) -> {
                if (cached) ids.add(song);
                else ids.remove(song);
            });
            changes.clear();
            library.downloads(ids);
        }, ignored -> { });
    }

    @Override protected void onResume() {
        super.onResume();
        updates.resume();
        SongDownloadService.consentPrompt = downloads::askForQueue;
        if (settings != null) storageChanged();
        refreshDownloads();
    }

    @Override protected void onPause() {
        ++downloadScan;
        SongDownloadService.consentPrompt = null;
        updates.pause();
        SongDownloadStore.get(this).onCacheChange = null;
        super.onPause();
    }

    @Override protected void onStop() {
        shown = false;
        observeRoom(null);
        returnToSource = current != null && !isChangingConfigurations();
        main.removeCallbacks(progress);
        if (playback != null) playback.stopLyricMotion();
        stopRhythm();
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (roomDialog != null) roomDialog.close();
        updates.close();
        api.unwatchAccount(accountChanged);
        network.close();
        stopRhythm();
        player.close();
        workers.shutdownNow();
        covers.close();
        coverSettings.close();
        downloads.close();
        if (exitRequested) api.cancelRequests();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void networkAvailable() {
        if (exitRequested) return;
        api.networkChanged();
        if (!shown) return;
        if (recoveringLogin) bootstrap(null, null);
        if (account != null) {
            player.connect();
            if (!libraryLoaded && !songsLoading && !songsError.isEmpty()) fetchSongs();
            if (settings != null && tab == R.id.nav_account) settings.refreshNetworkInfo();
        }
    }

    private void checkAccount() {
        if (!exitRequested && account != null && account != api.activeAccount() && !isDestroyed()) endSession("请重新登录。");
    }

    private void showLogin(String message) {
        LinearLayout outer = ui.column();
        outer.setGravity(Gravity.CENTER);
        outer.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(24));
        outer.setFocusableInTouchMode(true);
        LinearLayout card = ui.column();
        card.setBackground(ui.surface(R.color.music_surface_low, 24));
        card.setPadding(ui.dp(22), ui.dp(24), ui.dp(22), ui.dp(20));
        var logo = ui.cover(16);
        logo.setImageResource(R.drawable.musiccloud_launcher_note);
        logo.setImageTintList(ColorStateList.valueOf(ui.color(R.color.music_on_primary_container)));
        logo.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        card.addView(logo, new LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)));
        ui.add(card, ui.title("MusicCloud", 30), 14);
        TextInputLayout username = ui.field(getString(R.string.username), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                prefs.getString("username", ""));
        TextInputLayout password = ui.field(getString(R.string.password), NativeViews.PASSWORD, "");
        username.getEditText().setAutofillHints(View.AUTOFILL_HINT_USERNAME);
        username.getEditText().setImeOptions(EditorInfo.IME_ACTION_NEXT);
        password.getEditText().setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
        password.getEditText().setImeOptions(EditorInfo.IME_ACTION_DONE);
        var error = ui.text(message, 14, R.color.music_error);
        Runnable submit = () -> {
            String name = NativeViews.value(username).trim();
            String secret = NativeViews.value(password);
            username.setError(name.isEmpty() ? "请输入用户名" : null);
            password.setError(secret.isEmpty() ? "请输入密码" : null);
            if (name.isEmpty() || secret.isEmpty()) return;
            hideKeyboard();
            bootstrap(name, secret);
        };
        password.getEditText().setOnEditorActionListener((view, id, event) -> {
            if (id != EditorInfo.IME_ACTION_DONE) return false;
            submit.run();
            return true;
        });
        ui.add(card, username, 22);
        ui.add(card, password, 10);
        ui.add(card, ui.button(getString(R.string.login), submit), 12);
        if (!message.isEmpty()) ui.add(card, error, 8);
        outer.addView(card, new LinearLayout.LayoutParams(contentWidth(440), WRAP));
        replaceRoot(ui.scroll(outer));
    }

    private int contentWidth(int cap) {
        return Math.min(ui.dp(cap), Math.max(ui.dp(160), root.getWidth() > 0 ? root.getWidth() - ui.dp(48)
                : getResources().getDisplayMetrics().widthPixels - ui.dp(48)));
    }

    private void bootstrap(String username, String password) {
        if (connecting) return;
        connecting = true;
        recoveringLogin = false;
        LinearLayout status = ui.column();
        status.setGravity(Gravity.CENTER);
        CircularProgressIndicator spinner = ui.circularProgress();
        status.addView(spinner);
        var label = ui.text(username == null ? "正在恢复登录…" : "正在登录…", 16, R.color.music_on_variant);
        label.setGravity(Gravity.CENTER);
        ui.add(status, label, 14);
        replaceRoot(status);
        if (username != null) prefs.edit().putString("username", username).apply();
        workers.execute(() -> {
            try {
                MusicCloudApi.Account owner = username == null ? api.restore() : api.signIn(username, password);
                JSONObject user = api.get(owner, "/api/users/me");
                main.post(() -> {
                    connecting = false;
                    if (isDestroyed() || owner != api.activeAccount()) return;
                    account = owner;
                    api.identify(owner, user.optLong("UserID"));
                    profile = user;
                    showHome();
                    downloads.readIntent(getIntent());
                });
            } catch (Exception failure) {
                main.post(() -> {
                    connecting = false;
                    if (isDestroyed()) return;
                    if (api.canRestore()) showConnectionError(MusicCloudApi.describe(failure));
                    else showLogin(failure instanceof MusicCloudApi.SessionExpired && username == null ? "" : MusicCloudApi.describe(failure));
                });
            }
        });
    }

    private void showConnectionError(String message) {
        recoveringLogin = true;
        LinearLayout pane = ui.column();
        pane.setGravity(Gravity.CENTER);
        pane.setPadding(ui.dp(30), 0, ui.dp(30), 0);
        var label = ui.text(message, 16, R.color.music_on_variant);
        label.setGravity(Gravity.CENTER);
        pane.addView(label, new LinearLayout.LayoutParams(FILL, WRAP));
        ui.add(pane, ui.button("重试", () -> bootstrap(null, null)), 12);
        ui.add(pane, ui.textButton("重新登录", this::signOut), 4);
        replaceRoot(pane);
    }

    private void replaceRoot(View view) {
        root.removeAllViews();
        root.addView(view, new FrameLayout.LayoutParams(FILL, FILL));
        ViewCompat.requestApplyInsets(root);
    }

    private void showHome() {
        playerMode = Math.max(0, Math.min(2, prefs.getInt("mode", 0)));
        speed = prefs.getFloat("speed", 1f);
        muted = prefs.getBoolean("muted", false);
        visualizer = profile.optBoolean("VisualizerEnabled", true);
        extras = new AppPages(this);
        settings = new AccountScreen(this, extras);
        library = new LibraryScreen(ui, covers, this, this::refreshVisible);
        refreshDownloads();
        playback = new PlaybackScreen(ui, covers, this);
        playback.showLyrics(lyricsOpen);
        home = ui.column();
        MaterialToolbar toolbar = new MaterialToolbar(this);
        toolbar.setTitle(R.string.app_name);
        toolbar.setTitleTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
        toolbar.setTitleTextColor(ui.color(R.color.music_on_surface));
        android.text.SpannableString listenLabel = new android.text.SpannableString("一起听");
        listenLabel.setSpan(new android.text.style.ForegroundColorSpan(ui.color(R.color.music_primary)),
                0, listenLabel.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        var listen = toolbar.getMenu().add(listenLabel).setVisible(false)
                .setOnMenuItemClickListener(item -> { together(); return true; });
        listen.setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_IF_ROOM);
        togetherEnabled = false;
        request(owner -> api.get(owner, "/api/together/config").optBoolean("enabled"), enabled -> {
            togetherEnabled = enabled;
            listen.setVisible(enabled || room() != null);
        }, ignored -> { });
        var refreshItem = toolbar.getMenu().add(R.string.refresh).setIcon(R.drawable.ic_refresh)
                .setOnMenuItemClickListener(item -> { refreshVisible(); return true; });
        refreshItem.setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_IF_ROOM);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            refreshItem.setIconTintList(ColorStateList.valueOf(ui.color(R.color.music_on_surface)));
        }
        home.addView(toolbar, new LinearLayout.LayoutParams(FILL, ui.dp(48)));
        pages = new FrameLayout(this);
        pages.addView(library.view, new FrameLayout.LayoutParams(FILL, FILL));
        pages.addView(settings.view, new FrameLayout.LayoutParams(FILL, FILL));
        home.addView(pages, new LinearLayout.LayoutParams(FILL, 0, 1));
        LinearLayout.LayoutParams miniParams = new LinearLayout.LayoutParams(FILL, WRAP);
        miniParams.setMargins(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(5));
        home.addView(playback.mini, miniParams);

        navigation = new BottomNavigationView(this);
        navigation.setBackgroundColor(ui.color(R.color.music_surface));
        navigation.setElevation(0);
        navigation.setItemActiveIndicatorColor(ColorStateList.valueOf(ui.color(R.color.music_primary_container)));
        int[][] navStates = { new int[] { android.R.attr.state_checked }, new int[0] };
        navigation.setItemIconTintList(new ColorStateList(navStates,
                new int[] { ui.color(R.color.music_on_primary_container), ui.color(R.color.music_on_variant) }));
        navigation.setItemTextColor(new ColorStateList(navStates,
                new int[] { ui.color(R.color.music_on_surface), ui.color(R.color.music_on_variant) }));
        navigation.setItemRippleColor(ColorStateList.valueOf(
                androidx.core.graphics.ColorUtils.setAlphaComponent(ui.color(R.color.music_primary), 36)));
        navigation.getMenu().add(0, R.id.nav_library, 0, R.string.library).setIcon(R.drawable.ic_library);
        navigation.getMenu().add(0, R.id.nav_favorites, 1, R.string.favorites).setIcon(R.drawable.ic_favorite);
        navigation.getMenu().add(0, R.id.nav_account, 2, R.string.account).setIcon(R.drawable.ic_person);
        home.addView(navigation, new LinearLayout.LayoutParams(FILL, WRAP));
        replaceRoot(home);
        playback.view.setVisibility(View.GONE);
        root.addView(playback.view, new FrameLayout.LayoutParams(FILL, FILL));
        navigation.setSelectedItemId(tab);
        navigation.setOnItemSelectedListener(item -> {
            selectTab(item.getItemId());
            return true;
        });
        navigation.setOnItemReselectedListener(item -> { if (item.getItemId() == R.id.nav_library) back(); });
        selectTab(tab);
        if (tab == R.id.nav_account && accountScrollY > 0) {
            var accountView = settings.view;
            accountView.post(() -> accountView.scrollTo(0, accountScrollY));
        }
        syncVisualizerViews();
        fetchSongs();
        fetchFavorites();
        fetchPlaylists();
        if (playlist != null) fetchPlaylist();
        player.connect();
        extras.messages.showPending();
    }

    private void selectTab(int selected) {
        boolean changed = selected != tab;
        if (changed) {
            preservePage = true;
            location = null;
            clearSelection();
            cancelSearchDelay();
            library.hideKeyboard();
            query = "";
            songFilter = null;
        }
        tab = selected;
        boolean mine = tab == R.id.nav_account;
        settings.view.setVisibility(mine ? View.VISIBLE : View.GONE);
        library.view.setVisibility(mine ? View.GONE : View.VISIBLE);
        if (mine) {
            settings.refreshPlaybackPreferences();
            settings.refreshNetworkInfo();
        } else renderLibrary(false);
        if (changed) ui.enter(mine ? settings.view : library.view, 0, 8);
    }

    private void refreshVisible() {
        if (tab == R.id.nav_account) {
            refreshProfile();
        } else if (tab == R.id.nav_favorites) fetchFavorites();
        else if (songFilter != null) fetchSongs();
        else if (playlist != null) fetchPlaylist();
        else if (group == LibraryScreen.Group.PLAYLISTS) fetchPlaylists();
        else fetchSongs();
    }

    private void fetchSongs() {
        if (songsLoading) return;
        songsLoading = true;
        songsError = "";
        renderLibrary(false);
        request(owner -> MusicCatalog.songs(api.list(owner, "/api/songs")), result -> {
            songsLoading = false;
            libraryLoaded = true;
            songs = result;
            byId.clear();
            for (MusicCatalog.Song song : result) byId.put(song.id(), song);
            if (current != null) {
                current = byId.getOrDefault(current.id(), current);
                playback.song(current);
            }
            renderLibrary(false);
            maybeRestore();
        }, message -> { songsLoading = false; songsError = message; renderLibrary(false); });
    }

    private void fetchFavorites() {
        if (favoritesLoading) return;
        favoritesLoading = true;
        favoritesError = "";
        int revision = favoriteRevision;
        renderLibrary(false);
        request(owner -> MusicCatalog.songs(api.list(owner, "/api/favorites")), result -> {
            favoritesLoading = false;
            if (revision != favoriteRevision) { fetchFavorites(); return; }
            liked.clear();
            for (MusicCatalog.Song song : result) liked.put(song.id(), song);
            renderLibrary(false);
            updateControls();
            maybeRestore();
        }, message -> { favoritesLoading = false; favoritesError = message; renderLibrary(false); maybeRestore(); });
    }

    private void fetchPlaylists() {
        if (playlistsLoading) return;
        playlistsLoading = true;
        playlistsError = "";
        int revision = playlistRevision;
        renderLibrary(false);
        request(owner -> MusicCatalog.playlists(api.list(owner, "/api/playlists")), result -> {
            playlistsLoading = false;
            if (revision != playlistRevision) { fetchPlaylists(); return; }
            playlists = result;
            if (playlist != null) {
                for (MusicCatalog.Playlist list : playlists) if (list.id() == playlist.id()) {
                    playlist = list;
                    break;
                }
            }
            renderLibrary(false);
        }, message -> { playlistsLoading = false; playlistsError = message; renderLibrary(false); });
    }

    private void fetchPlaylist() {
        if (playlist == null) return;
        long id = playlist.id();
        int request = ++playlistRequest;
        playlistLoading = true;
        playlistError = "";
        renderLibrary(false);
        request(owner -> MusicCatalog.songs(api.list(owner, "/api/playlists/" + id + "/songs")), result -> {
            if (request != playlistRequest) return;
            playlistLoading = false;
            playlistSongs = result;
            renderLibrary(false);
        }, message -> {
            if (request != playlistRequest) return;
            playlistLoading = false;
            playlistError = message;
            renderLibrary(false);
        });
    }

    private void renderLibrary(boolean reset) {
        if (library == null || tab == R.id.nav_account) return;
        String filter = query.trim().toLowerCase(Locale.ROOT);
        boolean favorites = tab == R.id.nav_favorites;
        boolean nested = !favorites && (folder != null || playlist != null || songFilter != null);
        String heading = favorites ? "喜欢的音乐" : "曲库";
        String error;
        boolean busy;
        List<LibraryScreen.Row> rows = new ArrayList<>();
        if (favorites) {
            addSongRows(rows, liked.values(), filter);
            busy = favoritesLoading;
            error = favoritesError;
        } else if (songFilter != null) {
            heading = getString(songFilter.field() == SongField.ARTIST ? R.string.artist_tracks : R.string.album_tracks,
                    songFilter.name());
            for (MusicCatalog.Song song : songs) {
                if (songFilter.matches(song) && song.matches(filter)) addSongRow(rows, song);
            }
            busy = songsLoading;
            error = songsError;
        } else if (playlist != null) {
            heading = playlist.name();
            addSongRows(rows, playlistSongs, filter);
            busy = playlistLoading;
            error = playlistError;
        } else if (group == LibraryScreen.Group.PLAYLISTS && filter.isEmpty()) {
            for (MusicCatalog.Playlist list : playlists) rows.add(LibraryScreen.Row.playlist(list));
            busy = playlistsLoading;
            error = playlistsError;
        } else if (group == LibraryScreen.Group.FOLDERS && folder == null && filter.isEmpty()) {
            Map<String, Integer> folders = new java.util.TreeMap<>(java.text.Collator.getInstance(Locale.getDefault()));
            for (MusicCatalog.Song song : songs) folders.merge(song.folder(), 1, Integer::sum);
            folders.forEach((name, count) -> rows.add(LibraryScreen.Row.folder(name, count)));
            busy = songsLoading;
            error = songsError;
        } else {
            if (folder != null) heading = folder.isEmpty() ? "未分组" : folder;
            for (MusicCatalog.Song song : songs) {
                if ((folder == null || folder.equals(song.folder())) && song.matches(filter)) addSongRow(rows, song);
            }
            busy = songsLoading;
            error = songsError;
        }
        visibleSongIds.clear();
        if (!rows.isEmpty() && rows.get(0).song() != null) {
            sortOrder(collectionId()).sort(rows);
            for (LibraryScreen.Row row : rows) visibleSongIds.add(row.song().id());
        }
        Location target = location;
        if (target != null && !target.source.sameView(viewSource())) location = target = null;
        if (busy) target = null;
        if (target != null) {
            location = null;
            if (!visibleSongIds.contains(target.song.id())) {
                PlaybackSource fallback = PlaybackSource.home(target.song);
                if (!target.source.equals(fallback)) {
                    if (!error.isEmpty()) notify(error);
                    showLocation(target.song, fallback, target.restoreQueue);
                    return;
                }
                target = null;
            } else {
                library.reveal(target.song.id());
            }
        }
        boolean selectionChanged = selectedSongs.retainAll(visibleSongIds);
        if (selectionChanged) selectionRevision++;
        String message = busy ? "正在加载…" : !error.isEmpty() ? error : !filter.isEmpty() ? "没有找到匹配的歌曲"
                : favorites ? "还没有喜欢的歌曲" : group == LibraryScreen.Group.PLAYLISTS && !nested ? "还没有歌单" : "这里没有歌曲";
        library.show(heading, query, group, !favorites && !nested, nested || !query.isEmpty(), current != null,
                !favorites && !nested && group == LibraryScreen.Group.PLAYLISTS && filter.isEmpty(),
                collectionId() >= 0, rows, message, busy,
                !error.isEmpty(), reset);
        library.selection(selectionMode, selectedSongs, batchBusy, selectionChanged ? 0 : -1);
        if (target != null && target.restoreQueue) {
            List<MusicCatalog.Song> queue = new ArrayList<>(rows.size());
            for (LibraryScreen.Row row : rows) queue.add(row.song());
            playSelection(queue, target.song.id(), false);
        }
    }

    private void addSongRows(List<LibraryScreen.Row> rows, Iterable<MusicCatalog.Song> source, String filter) {
        for (MusicCatalog.Song song : source) if (song.matches(filter)) addSongRow(rows, song);
    }

    private void addSongRow(List<LibraryScreen.Row> rows, MusicCatalog.Song song) {
        MusicCatalog.Song updated = byId.getOrDefault(song.id(), song);
        rows.add(LibraryScreen.Row.song(updated, liked.containsKey(song.id()), current != null && current.id() == song.id(),
                song.addedAt()));
    }

    private long collectionId() {
        if (tab == R.id.nav_favorites) return 0;
        return tab == R.id.nav_library && playlist != null && songFilter == null ? playlist.id() : -1;
    }

    private static String collectionPath(long id) {
        return id == 0 ? "/api/favorites/songs" : "/api/playlists/" + id + "/songs";
    }

    private String sortKey(long collection) {
        return "song_sort_" + profile.optLong("UserID") + "_" + collection;
    }

    private SongSorting.Order sortOrder(long collection) {
        String key = sortKey(collection);
        SongSorting.Field fallback = collection < 0 ? SongSorting.Field.ADDED : SongSorting.Field.CUSTOM;
        String saved = prefs.getString(key, fallback.name());
        SongSorting.Field field = SongSorting.Field.valueOf(saved);
        return new SongSorting.Order(field, prefs.getBoolean(key + "_descending", false));
    }

    private void saveSort(long collection, SongSorting.Order order) {
        String key = sortKey(collection);
        prefs.edit().putString(key, order.field().name()).putBoolean(key + "_descending", order.descending()).apply();
    }

    @Override public void sort() {
        library.hideKeyboard();
        long id = collectionId();
        SongSorting.choose(ui, sortOrder(id), id >= 0, order -> {
            saveSort(id, order);
            renderLibrary(true);
        }, () -> editSongOrder(id));
    }

    @Override public void review() {
        if (searchPending) {
            cancelSearchDelay();
            renderLibrary(true);
        }
        library.reviewSongs();
    }

    private void editSongOrder(long id) {
        String path = collectionPath(id);
        request(owner -> MusicCatalog.songs(api.list(owner, id == 0 ? "/api/favorites" : path)), ordered -> {
            if (collectionId() != id) return;
            if (ordered.size() < 2) { notify("至少需要两首歌曲才能调整顺序。"); return; }
            JSONArray previous = new JSONArray();
            for (MusicCatalog.Song song : ordered) previous.put(song.id());
            SongSorting.edit(ui, ordered, (dialog, ids) -> submit(dialog, owner -> {
                try {
                    api.put(owner, path + "/order", json("song_ids", new JSONArray(ids), "previous_song_ids", previous));
                    return true;
                } catch (MusicCloudApi.HttpError error) {
                    if (error.status == 409) return false;
                    throw error;
                }
            }, saved -> {
                if (saved) {
                    saveSort(id, new SongSorting.Order(SongSorting.Field.CUSTOM, false));
                    refreshCollection(id);
                    notify("已保存自定义顺序");
                } else {
                    refreshCollection(id);
                    ui.dialog("歌曲顺序已更新").setMessage("服务器上的歌曲列表或顺序已变更。重新载入后可继续调整。")
                            .setPositiveButton("重新载入", (popup, which) -> editSongOrder(id))
                            .setNegativeButton(android.R.string.cancel, null).show();
                }
            }));
        });
    }

    private void clearSelection() {
        if (!selectionMode) return;
        selectionMode = false;
        selectedSongs.clear();
        selectionRevision++;
    }

    @Override public boolean select(LibraryScreen.Row row) {
        if (row.song() == null) return false;
        if (searchPending) {
            cancelSearchDelay();
            renderLibrary(true);
        }
        long id = row.song().id();
        if (!visibleSongIds.contains(id)) return false;
        if (!selectionMode) library.hideKeyboard();
        selectionMode = true;
        if (!selectedSongs.add(id)) selectedSongs.remove(id);
        selectionRevision++;
        library.selection(true, selectedSongs, batchBusy, id);
        return true;
    }

    @Override public void toggleSongs(List<Long> ids) {
        if (!selectionMode) return;
        for (long id : ids) {
            if (visibleSongIds.contains(id) && !selectedSongs.add(id)) selectedSongs.remove(id);
        }
        selectionRevision++;
        library.selection(true, selectedSongs, batchBusy, -1);
    }

    @Override public void selectAll() {
        if (!selectionMode) return;
        if (selectedSongs.size() == visibleSongIds.size()) selectedSongs.clear();
        else selectedSongs.addAll(visibleSongIds);
        selectionRevision++;
        library.selection(true, selectedSongs, batchBusy, 0);
    }

    @Override public void selectionActions(View anchor) {
        if (selectedSongs.isEmpty() || batchBusy) return;
        List<Long> ids = new ArrayList<>();
        for (long id : visibleSongIds) if (selectedSongs.contains(id)) ids.add(id);
        long source = collectionId();
        int revision = selectionRevision;
        NativeViews.Popup menu = ui.popup(anchor);
        action(menu, "加入歌单", () -> extras.choosePlaylist(id -> batchSongs(id, "add", ids, revision)));
        action(menu, "批量下载", () -> {
            List<MusicCatalog.Song> chosen = new ArrayList<>();
            for (var song : library.visibleSongs()) {
                if (selectedSongs.contains(song.id())) chosen.add(song);
            }
            downloads.confirm(chosen, "original", () -> {
                if (selectionRevision != revision) return;
                clearSelection();
                library.selection(false, selectedSongs, batchBusy, -1);
            });
        });
        if (source != 0) action(menu, "喜欢", () -> batchSongs(0, "add", ids, revision));
        if (source >= 0) {
            action(menu, "AI 锐评", this::review);
            String label = source == 0 ? "从喜欢移除" : "从此歌单移除";
            action(menu, label, () -> ui.dialog(label + "？").setMessage("已选择 " + ids.size() + " 首歌曲。")
                    .setPositiveButton("移除", (dialog, which) -> batchSongs(source, "remove", ids, revision))
                    .setNegativeButton(android.R.string.cancel, null).show());
        }
        menu.show();
    }

    private void batchSongs(long collection, String operation, List<Long> ids, int revision) {
        if (batchBusy) return;
        batchBusy = true;
        library.selection(selectionMode, selectedSongs, true, -1);
        request(owner -> api.put(owner, collectionPath(collection) + "/batch",
                json("action", operation, "song_ids", new JSONArray(ids))), result -> {
            batchBusy = false;
            if (selectionRevision == revision) clearSelection();
            refreshCollection(collection);
            renderLibrary(false);
            int changed = result.optInt("changed");
            String message = operation.equals("remove") ? "已移除 " : collection == 0 ? "已喜欢 " : "已加入 ";
            notify(changed > 0 ? message + changed + " 首歌曲" : "所选歌曲已是目标状态");
        }, message -> {
            batchBusy = false;
            library.selection(selectionMode, selectedSongs, false, -1);
            notify(message);
        });
    }

    private void refreshCollection(long collection) {
        if (collection == 0) {
            favoriteRevision++;
            fetchFavorites();
        } else if (playlist != null && playlist.id() == collection) fetchPlaylist();
    }

    @Override public void search(String value) {
        query = value;
        main.removeCallbacks(searchDelay);
        searchPending = true;
        main.postDelayed(searchDelay, 140);
    }

    private void cancelSearchDelay() {
        main.removeCallbacks(searchDelay);
        searchPending = false;
    }

    @Override public void group(LibraryScreen.Group value) {
        clearSelection();
        cancelSearchDelay();
        group = value;
        folder = null;
        playlist = null;
        songFilter = null;
        ++playlistRequest;
        query = "";
        library.animateNavigation(true);
        renderLibrary(true);
    }

    @Override public void back() { goBackFromLibrary(); }

    private boolean goBackFromLibrary() {
        if (home == null) return false;
        if (selectionMode) {
            clearSelection();
            library.selection(false, selectedSongs, batchBusy, -1);
            return true;
        }
        if (tab == R.id.nav_account) { navigation.setSelectedItemId(R.id.nav_library); return true; }
        boolean leavingGroup = query.isEmpty();
        if (!query.isEmpty()) query = "";
        else if (tab == R.id.nav_favorites) { navigation.setSelectedItemId(R.id.nav_library); return true; }
        else if (songFilter != null) songFilter = null;
        else if (folder != null) folder = null;
        else if (playlist != null) { playlist = null; ++playlistRequest; }
        else if (group != LibraryScreen.Group.SONGS) group = LibraryScreen.Group.SONGS;
        else return false;
        cancelSearchDelay();
        library.hideKeyboard();
        if (leavingGroup) library.animateNavigation(false);
        renderLibrary(true);
        return true;
    }

    @Override public void open(LibraryScreen.Row row) {
        if (selectionMode) { select(row); return; }
        location = null;
        library.hideKeyboard();
        if (row.song() != null) {
            List<MusicCatalog.Song> queue = library.visibleSongs();
            playSelection(queue, row.song().id(), true);
        } else if (row.playlist() != null) {
            playlist = row.playlist();
            playlistSongs = Collections.emptyList();
            library.animateNavigation(true);
            fetchPlaylist();
        } else {
            folder = row.folder();
            library.animateNavigation(true);
            renderLibrary(true);
        }
    }

    @Override public void locate() {
        if (current == null) return;
        open(false);
        MediaController controller = player.controller();
        MediaItem live = controller == null ? null : controller.getCurrentMediaItem();
        MusicCatalog.Song song = byId.getOrDefault(current.id(), current);
        // Locate in the full source list. Keep the filtered source for queue restoration.
        PlaybackSource source = PlaybackSource.read(prefs, profile.optLong("UserID"), song, live);
        showLocation(song, source.withoutSearch(), false);
    }

    private PlaybackSource viewSource() {
        if (tab == R.id.nav_favorites) return new PlaybackSource(PlaybackSource.Kind.FAVORITES, 0, "", query);
        if (songFilter != null) return new PlaybackSource(songFilter.field == SongField.ARTIST
                ? PlaybackSource.Kind.ARTIST : PlaybackSource.Kind.ALBUM, 0, songFilter.name, query);
        if (playlist != null) return new PlaybackSource(PlaybackSource.Kind.PLAYLIST, playlist.id(), playlist.name(), query);
        if (folder != null) return new PlaybackSource(PlaybackSource.Kind.FOLDER, 0, folder, query);
        return new PlaybackSource(PlaybackSource.Kind.SONGS, 0, "", query);
    }

    private record Location(MusicCatalog.Song song, PlaybackSource source, boolean restoreQueue) { }

    private void showLocation(MusicCatalog.Song song, PlaybackSource source, boolean restoreQueue) {
        location = null;
        clearSelection();
        cancelSearchDelay();
        library.hideKeyboard();
        int destination = source.kind() == PlaybackSource.Kind.FAVORITES ? R.id.nav_favorites : R.id.nav_library;
        if (tab != destination) navigation.setSelectedItemId(destination);
        boolean samePlaylist = playlist != null && playlist.id() == source.playlistId();
        boolean searchChanged = !query.equals(source.query());
        query = source.query();
        if (destination == R.id.nav_library) {
            folder = source.kind() == PlaybackSource.Kind.FOLDER ? source.name() : null;
            songFilter = switch (source.kind()) {
                case ARTIST -> new SongFilter(SongField.ARTIST, source.name());
                case ALBUM -> new SongFilter(SongField.ALBUM, source.name());
                default -> null;
            };
            group = switch (source.kind()) {
                case FOLDER -> LibraryScreen.Group.FOLDERS;
                case PLAYLIST -> LibraryScreen.Group.PLAYLISTS;
                default -> LibraryScreen.Group.SONGS;
            };
            if (!samePlaylist) {
                ++playlistRequest;
                playlistLoading = false;
                playlistSongs = Collections.emptyList();
                playlist = null;
            }
            if (group == LibraryScreen.Group.PLAYLISTS) {
                playlist = new MusicCatalog.Playlist(source.playlistId(), source.name());
                for (MusicCatalog.Playlist list : playlists) if (list.id() == source.playlistId()) playlist = list;
            }
        }
        location = new Location(song, viewSource(), restoreQueue);
        if (source.kind() == PlaybackSource.Kind.PLAYLIST && !playlistLoading && (!samePlaylist || !playlistError.isEmpty())) {
            fetchPlaylist();
        } else if (destination == R.id.nav_favorites && !favoritesError.isEmpty() && !favoritesLoading) {
            fetchFavorites();
        } else renderLibrary(searchChanged);
    }

    @Override public void more(View anchor, LibraryScreen.Row row) {
        if (row.song() == null) {
            if (row.playlist() != null) extras.deletePlaylist(row.playlist());
            return;
        }
        MusicCatalog.Song song = row.song();
        NativeViews.Popup menu = ui.popup(anchor);
        action(menu, "选择歌曲", () -> select(row));
        TogetherPlayer p = room();
        if (p != null) {
            if (p.can("add")) action(menu, "一起听 · 点歌（排到队尾）", () -> requestTogetherSong(p, song, "ADD"));
            if (p.can("manage")) action(menu, "一起听 · 下一首插播", () -> requestTogetherSong(p, song, "PLAY_NEXT"));
            if (p.can("skip")) action(menu, "一起听 · 立即插播", () -> requestTogetherSong(p, song, "PLAY"));
        }
        action(menu, "下载歌曲", () -> downloads.single(song, "original"));
        if (library != null && library.downloaded(song.id())) {
            action(menu, "删除本地文件", () -> downloads.removeLocal(song.id()));
        }
        action(menu, liked.containsKey(song.id()) ? "取消喜欢" : "喜欢", () -> toggleFavorite(song));
        action(menu, "加入歌单", () -> extras.addToPlaylist(song));
        action(menu, "歌曲信息", () -> extras.songInfo(song));
        if (isAdmin()) action(menu, "自定义封面和歌词", () -> extras.customAssets(song));
        menu.show();
    }

    @Override public void newPlaylist() { extras.newPlaylist(null); }

    void playlistsChanged(long playlistId) {
        playlistRevision++;
        fetchPlaylists();
        if (playlist != null && playlist.id() == playlistId) fetchPlaylist();
    }

    void playlistDeleted(long playlistId) {
        if (playlist != null && playlist.id() == playlistId) { playlist = null; ++playlistRequest; }
        playlistsChanged(playlistId);
    }

    private void playSelection(List<MusicCatalog.Song> queue, long id, boolean play) {
        playSelection(queue, id, play, viewSource());
    }

    private void playSelection(List<MusicCatalog.Song> queue, long id, boolean play, PlaybackSource source) {
        TogetherPlayer p = room();
        if (p != null) {
            if (play) {
                MusicCatalog.Song song = byId.get(id);
                if (song != null) requestTogetherSong(p, song, p.can("skip") ? "PLAY" : "ADD");
                else p.command(p.can("skip") ? "PLAY" : "ADD", "song_id", id);
            }
            return;
        }
        int index = 0;
        while (index < queue.size() && queue.get(index).id() != id) index++;
        if (index == queue.size()) return;
        restoreAttempted = true;
        pending = new Selection(queue, index, play, source);
        if (player.controller() == null) player.connect();
        else applySelection();
    }

    private void applySelection() {
        if (pending == null) return;
        Selection choice = pending;
        pending = null;
        String quality = preferredQuality();
        List<MediaItem> items = new ArrayList<>(choice.queue.size());
        Bundle source = choice.source.metadata(profile.optLong("UserID"));
        for (MusicCatalog.Song song : choice.queue) items.add(song.mediaItem(quality, source));
        player.controller().setVolume(muted ? 0f : 1f);
        player.play(items, choice.index, 0, choice.play, playerMode, speed);
    }

    private void playerConnected() {
        if (shown) observeRoom(PlaybackService.together());
        updatePreview();
        if (pending != null) applySelection();
        else maybeRestore();
    }

    private void playerDisconnected() {
        observeRoom(null);
        if (playback != null) playback.preview.render(null, false, null, 0);
        stopRhythm();
        if (shown && account != null) notify("播放服务连接失败。请再次点选歌曲。");
        updateControls();
    }

    private void maybeRestore() {
        MediaController controller = player.controller();
        if (!libraryLoaded || controller == null || profile == null) return;
        TogetherPlayer p = PlaybackService.together();
        if (p != null) {
            p.bind(api, account, byId);
            if (p.pending()) { restoreAttempted = true; return; }
        }
        if (restoreAttempted) return;
        restoreAttempted = true;
        restorePlayback(controller.getCurrentMediaItem());
    }

    void restorePlayback(MediaItem live) {
        // A recreated activity already knows which page to display. Leave a live queue untouched.
        if (preservePage && live != null) return;
        long user = profile.optLong("UserID");
        long previous = profile.optLong("LastSongID");
        MusicCatalog.Song last = live == null ? byId.get(PlaybackSource.lastSong(prefs, user, previous)) : selectedSong(live);
        if (last == null) last = byId.get(previous);
        if (last == null) { restorePlayerOpen = false; return; }
        PlaybackSource source = PlaybackSource.read(prefs, user, last, live);
        if (preservePage) restorePausedQueue(last, source);
        else showLocation(last, source, live == null);
    }

    private void restorePausedQueue(MusicCatalog.Song song, PlaybackSource source) {
        if (source.kind() == PlaybackSource.Kind.PLAYLIST) {
            request(owner -> MusicCatalog.songs(api.list(owner, collectionPath(source.playlistId()))),
                    result -> restoreQueueFrom(song, source, result, source.playlistId()),
                    message -> restoreQueueFrom(song, PlaybackSource.home(song), songs, -1));
        } else if (source.kind() == PlaybackSource.Kind.FAVORITES) {
            if (favoritesLoading) {
                restoreAttempted = false; // Retry when the in-flight favorites request finishes.
                return;
            }
            restoreQueueFrom(song, source, liked.values(), 0);
        } else {
            restoreQueueFrom(song, source, songs, -1);
        }
    }

    private void restoreQueueFrom(MusicCatalog.Song song, PlaybackSource source,
                                  Iterable<MusicCatalog.Song> tracks, long collection) {
        // A song selected while the playlist was loading takes precedence.
        MediaController controller = player.controller();
        if (pending != null || (controller != null && controller.getCurrentMediaItem() != null)) return;
        String filter = source.query().trim().toLowerCase(Locale.ROOT);
        List<LibraryScreen.Row> rows = new ArrayList<>();
        for (var track : tracks) {
            if (source.includes(track) && track.matches(filter)) addSongRow(rows, track);
        }
        sortOrder(collection).sort(rows);
        List<MusicCatalog.Song> queue = new ArrayList<>(rows.size());
        for (var row : rows) queue.add(row.song());
        if (collection >= 0 && rows.stream().noneMatch(row -> row.song().id() == song.id())) {
            restoreQueueFrom(song, PlaybackSource.home(song), songs, -1);
            return;
        }
        playSelection(queue, song.id(), false, source);
    }

    private void playbackChanged() {
        if (exitRequested || account == null || playback == null) return;
        MediaController controller = player.controller();
        MediaItem item = controller == null ? null : controller.getCurrentMediaItem();
        MusicCatalog.Song song = item == null ? null : selectedSong(item);
        long previous = current == null ? 0 : current.id();
        current = song;
        TogetherPlayer p = room();
        if (song == null) {
            if (p != null) {
                playback.showRoomWaiting(p.can("add"), () -> open(false));
            } else {
                open(false);
                playback.song(null);
            }
        } else {
            playback.song(song);
        }
        long id = song == null ? 0 : song.id();
        if (id != previous) {
            resetAudioQuality();
            settings.refreshQuality();
            loadAudioQuality(false);
            lyricsRequested = false;
            ++lyricRequest;
            playback.lyrics(PlaybackScreen.Lyrics.EMPTY, "正在加载歌词…", false);
            if (location != null && song != null && !location.restoreQueue) location = new Location(song, location.source, false);
            if (!playerOpen && id > 0 && location == null && tab != R.id.nav_account
                    && library.containsSong(id) && viewSource().sameView(PlaybackSource.read(prefs,
                    profile.optLong("UserID"), song, item))) library.reveal(id);
            renderLibrary(false);
        }
        if ((song != null || p != null) && (playerOpen || restorePlayerOpen)) {
            restorePlayerOpen = false;
            open(true);
        }
        updateControls();
    }

    private MusicCatalog.Song selectedSong(MediaItem item) {
        long id = Long.parseLong(item.mediaId);
        MusicCatalog.Song song = byId.get(id);
        if (song != null) return song;
        var data = item.mediaMetadata;
        return new MusicCatalog.Song(id, data.title == null ? "未知歌曲" : data.title.toString(),
                MusicCatalog.artistNames(data), data.albumTitle == null ? "" : data.albumTitle.toString(),
                "", data.artworkUri == null ? "" : data.artworkUri.toString(), 0, false, false, 0);
    }

    @Override public void openArtists() {
        if (current == null || current.artistNames().isEmpty()) return;
        List<String> names = current.artistNames();
        if (names.size() == 1) {
            openSongFilter(new SongFilter(SongField.ARTIST, names.get(0)));
        } else {
            ui.dialog(getString(R.string.choose_artist)).setItems(names.toArray(new String[0]),
                    (dialog, index) -> openSongFilter(new SongFilter(SongField.ARTIST, names.get(index))))
                    .setNegativeButton(android.R.string.cancel, null).show();
        }
    }

    @Override public void openAlbum() {
        if (current != null && !current.album().isEmpty()) {
            openSongFilter(new SongFilter(SongField.ALBUM, current.album()));
        }
    }

    @Override public void songDetails() {
        if (current != null) extras.songInfo(current);
    }

    @Override public void songQuality() {
        loadAudioQuality(true);
    }

    private void openSongFilter(SongFilter filter) {
        clearSelection();
        open(false);
        if (tab != R.id.nav_library) navigation.setSelectedItemId(R.id.nav_library);
        cancelSearchDelay();
        library.hideKeyboard();
        query = "";
        songFilter = filter;
        library.animateNavigation(true);
        renderLibrary(true);
    }

    private enum SongField { ARTIST, ALBUM }

    private record SongFilter(SongField field, String name) {
        boolean matches(MusicCatalog.Song song) {
            return field == SongField.ARTIST ? song.artistNames().contains(name) : song.album().equals(name);
        }
    }

    @Override public void open(boolean open) {
        if (home == null) return;
        if (open && current == null && room() == null) return;
        boolean changed = playerOpen != open || (open && playback.view.getVisibility() != View.VISIBLE);
        playerOpen = open;
        home.setVisibility(open ? View.GONE : View.VISIBLE);
        playback.view.setVisibility(open ? View.VISIBLE : View.GONE);
        if (changed) {
            playback.clearRhythm();
            if (open) {
                library.hideKeyboard();
                ui.enter(playback.view, 0, 20);
                playback.centerLyric();
            } else {
                playback.stopLyricMotion();
                NativeViews.resetMotion(playback.view);
                ui.enter(home, 0, -8);
            }
        }
        if (open) {
            updatePreview();
            fetchLyrics();
        }
    }

    private record LyricResponse(PlaybackScreen.Lyrics content, String revision, JSONObject translations) { }

    private void fetchLyrics() {
        if (current == null || lyricsRequested) return;
        lyricsRequested = true;
        int sequence = ++lyricRequest;
        long id = current.id();
        request(owner -> {
            JSONObject data = api.get(owner, "/api/lyrics/" + id);
            return new LyricResponse(PlaybackScreen.Lyrics.parse(text(data, "lyrics")),
                    text(data, "translation_id"), data.optJSONObject("translations"));
        }, content -> {
            if (sequence != lyricRequest) return;
            playback.lyrics(content.content(), "暂无歌词", false);
            translationId = content.revision();
            translatedRows = content.translations();
            translating = translationFailed = false;
            if (!translationId.isEmpty() && !content.content().lines().isEmpty()) updateTranslation();
        }, message -> {
            if (sequence == lyricRequest) playback.lyrics(PlaybackScreen.Lyrics.EMPTY, message, true);
        });
    }

    @Override public void toggleTranslation() {
        prefs.edit().putBoolean("translateLyrics", !prefs.getBoolean("translateLyrics", false)).apply();
        translationFailed = false;
        updateTranslation();
    }

    private void updateTranslation() {
        boolean enabled = prefs.getBoolean("translateLyrics", false);
        if (enabled && translatedRows == null && !translating && !translationFailed && current != null) {
            translating = true;
            int sequence = lyricRequest;
            long id = current.id();
            String revision = translationId;
            request(owner -> api.translateLyrics(owner, id, revision), result -> {
                if (sequence != lyricRequest) return;
                translating = false;
                if (revision.equals(text(result, "translation_id"))) translatedRows = result.optJSONObject("translations");
                translationFailed = translatedRows == null;
                updateTranslation();
            }, message -> {
                if (sequence != lyricRequest) return;
                translating = false;
                translationFailed = true;
                updateTranslation();
            });
        }
        playback.translation(enabled, translating, translationFailed, translatedRows);
    }

    @Override public void retryLyrics() {
        lyricsRequested = false;
        playback.lyrics(PlaybackScreen.Lyrics.EMPTY, "正在加载歌词…", false);
        fetchLyrics();
    }

    private void updateControls() {
        if (playback == null) return;
        updateRhythmSampling();
        updatePreview();
        MediaController controller = player.controller();
        if (controller == null) return;
        String quality = player.quality();
        boolean autoAdjusted = player.qualityAutoAdjusted();
        var failure = controller.getPlayerError();
        TogetherPlayer together = room();
        if (together != null && together.isWaitingForTrack()) {
            playback.showRoomWaiting(together.can("add"), () -> open(false));
            playback.time(0, 0, false);
            playback.controls(false, false, together.canSkipPrevious() && !together.isSkipPending(), false,
                    playerMode, false, false, "", together.currentHeadingStatus(), "");
            return;
        }
        String soundLabel = quality.isEmpty() ? ""
                : player.localAudio() ? "本地 · " + qualityInfo.label(quality)
                : autoAdjusted ? shortQualityTier(quality) + " · 智能调整" : qualityInfo.label(quality);
        if (together != null) {
            boolean scheduled = together.scheduled();
            boolean skipPending = together.isSkipPending();
            boolean showPlaying = (scheduled || controller.getPlayWhenReady()) && failure == null
                    && controller.getPlaybackState() != Player.STATE_ENDED
                    && !together.gate.hasLocalInterruptionOrPause();
            boolean canNext = together.can("skip") && !skipPending;
            boolean canPrev = together.canSkipPrevious() && !skipPending;
            playback.controls(showPlaying, true, canPrev, canNext, playerMode,
                    current != null && liked.containsKey(current.id()), current != null,
                    soundLabel, together.currentHeadingStatus(),
                    failure == null ? "" : playbackError(failure));
            return;
        }
        boolean buffering = failure == null && controller.getPlaybackState() == Player.STATE_BUFFERING;
        LocalPlaybackGate personalGate = PlaybackService.playbackGate();
        LocalPlaybackGate.HeadingStatus heading = personalGate != null && personalGate.hasLocalInterruptionOrPause()
                && !controller.getPlayWhenReady()
                ? personalGate.headingStatus(false, false, false, false, buffering, false, false)
                : new LocalPlaybackGate.HeadingStatus(getString(R.string.now_playing), buffering ? " · 正在缓冲" : "");
        playback.controls(controller.getPlayWhenReady() && failure == null && controller.getPlaybackState() != Player.STATE_ENDED,
                true, controller.getMediaItemCount() > 1, controller.getMediaItemCount() > 1, playerMode,
                current != null && liked.containsKey(current.id()), current != null,
                soundLabel, heading, failure == null ? "" : playbackError(failure));
    }

    private static String shortQualityTier(String key) {
        return switch (key) {
            case "hires" -> "Hi-Res";
            case "lossless" -> "无损";
            case "high" -> "高品质";
            case "standard" -> "标准";
            default -> "原声";
        };
    }

    private static String playbackError(androidx.media3.common.PlaybackException failure) {
        int status = PlaybackService.httpStatus(failure);
        if (status == 403) return "当前账号无法播放这首歌曲。";
        if (status == 404) return "歌曲文件不可用。";
        if (PlaybackService.canRetry(failure)) return "播放连接中断，正在重试…";
        return "播放失败，点播放重试。";
    }

    private void updateProgress() {
        MediaController controller = player.controller();
        TogetherPlayer p = room();
        if (playback != null && controller != null) {
            if (p != null && p.isWaitingForTrack()) {
                playback.time(0, 0, false);
            } else if (current != null) {
                long duration = NativePlayer.duration(controller);
                long pos = p != null ? p.pendingSeekOrPosition() : controller.getCurrentPosition();
                boolean seekable = p != null ? p.can("seek") : controller.isCurrentMediaItemSeekable();
                playback.time(pos, duration == 0 ? current.durationMs() : duration, seekable);
            }
        }
        if (shown) main.postDelayed(progress, playerOpen ? 200 : 300);
    }

    private void updateRhythmSampling() {
        MediaController controller = player.controller();
        boolean active = shown && visualizer && !muted && playback != null && current != null && controller != null
                && controller.isPlaying() && controller.isSessionCommandAvailable(PlaybackService.SPECTRUM);
        if (active == readingRhythm) return;
        if (active) {
            readingRhythm = true;
            main.post(rhythmTick);
        } else stopRhythm();
    }

    private void readRhythm() {
        int generation = rhythmGeneration;
        if (!player.command(PlaybackService.SPECTRUM, rhythmArguments, result -> {
            if (!readingRhythm || generation != rhythmGeneration) return;
            if (result.resultCode != SessionResult.RESULT_SUCCESS) {
                stopRhythm();
                return;
            }
            byte[] levels = result.extras.getByteArray(PlaybackService.SPECTRUM_LEVELS);
            if (levels != null) playback.rhythmFrame(levels, playerOpen);
            main.postDelayed(rhythmTick, RHYTHM_INTERVAL_MS);
        })) stopRhythm();
    }

    private void stopRhythm() {
        if (playback != null) playback.clearRhythm();
        if (!readingRhythm) return;
        readingRhythm = false;
        rhythmGeneration++;
        main.removeCallbacks(rhythmTick);
        player.command(PlaybackService.SPECTRUM, Bundle.EMPTY, result -> { });
    }

    @Override public void toggle() {
        TogetherPlayer p = room();
        if (p == null) player.toggle(); else p.appTogglePlayPause();
    }
    @Override public void skip(boolean next) {
        TogetherPlayer p = room();
        if (p != null) p.appSkip(next); else player.skip(next);
    }
    @Override public void seek(long position) {
        TogetherPlayer p = room();
        if (p != null) p.appSeek(position); else player.seek(position);
    }

    @Override public void mode() {
        if (room() != null) { together(); return; }
        playerMode = (playerMode + 1) % 3;
        prefs.edit().putInt("mode", playerMode).apply();
        player.mode(playerMode);
        updateControls();
        notify(new String[] { "列表循环", "单曲循环", "随机播放" }[playerMode]);
    }

    @Override public void favorite() { if (current != null) toggleFavorite(current); }

    private void toggleFavorite(MusicCatalog.Song song) {
        if (!changingLikes.add(song.id())) return;
        request(owner -> api.post(owner, "/api/favorites/" + song.id(), json()), result -> {
            changingLikes.remove(song.id());
            favoriteRevision++;
            if (result.optBoolean("is_favorite")) liked.put(song.id(), song);
            else liked.remove(song.id());
            renderLibrary(false);
            updateControls();
            fetchFavorites();
        }, message -> { changingLikes.remove(song.id()); notify(message); });
    }

    @Override public void menu(View anchor) {
        TogetherPlayer p = room();
        if (current == null) {
            if (p == null) return;
            NativeViews.Popup menu = ui.popup(anchor);
            action(menu, "一起听", this::together);
            if (p.can("add")) action(menu, "去点歌", () -> open(false));
            action(menu, "退出一起听", () -> ui.dialog("退出并恢复个人播放？")
                    .setPositiveButton("确认", (d, i) -> p.leave())
                    .setNegativeButton(android.R.string.cancel, null).show());
            menu.show();
            return;
        }
        MusicCatalog.Song song = current;
        NativeViews.Popup menu = ui.popup(anchor);
        if (togetherEnabled || p != null) action(menu, "一起听", this::together);
        if (playback.lyricsVisible()) {
            int sequence = lyricRequest;
            menu.add("复制歌词", !playback.lyricsText().isEmpty(), () -> {
                if (sequence == lyricRequest) copyLyrics();
            });
        }
        action(menu, getString(R.string.locate_track), this::locate);
        action(menu, "加入歌单", () -> extras.addToPlaylist(song));
        action(menu, "歌曲音质", this::songQuality);
        action(menu, "播放速度", this::chooseSpeed);
        action(menu, muted ? "取消静音" : "静音", () -> {
            muted = !muted;
            prefs.edit().putBoolean("muted", muted).apply();
            if (player.controller() != null) player.controller().setVolume(muted ? 0f : 1f);
            updateRhythmSampling();
        });
        action(menu, "下载歌曲", () -> downloads.single(song, "original"));
        if (library != null && library.downloaded(song.id())) {
            action(menu, "删除本地文件", () -> downloads.removeLocal(song.id()));
        }
        action(menu, "歌曲信息", () -> extras.songInfo(song));
        if (isAdmin()) action(menu, "自定义封面和歌词", () -> extras.customAssets(song));
        menu.show();
    }

    AudioQuality audioQuality() { return qualityInfo; }

    private void resetAudioQuality() {
        ++qualityRequest;
        qualityInfo = AudioQuality.UNKNOWN;
        qualityLoading = showQualityWhenLoaded = false;
        if (trackQualityDialog != null) trackQualityDialog.dismiss();
    }

    void loadAudioQuality(boolean showDialog) {
        if (current == null) return;
        if (showDialog && player.localAudio()) {
            ui.dialog("本地播放").setMessage(qualityInfo.label(player.quality())
                    + "\n正在使用已下载的最高音质，网络音质设置不影响本地播放。")
                    .setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        if (qualityInfo != AudioQuality.UNKNOWN) {
            if (showDialog) showTrackQuality();
            return;
        }
        showQualityWhenLoaded |= showDialog;
        if (qualityLoading) return;
        qualityLoading = true;
        int sequence = ++qualityRequest;
        long id = current.id();
        request(owner -> new AudioQuality(api.get(owner, "/api/song_info/" + id)), info -> {
            if (sequence != qualityRequest) return;
            qualityLoading = false;
            qualityInfo = info;
            settings.refreshQuality();
            updateControls();
            if (showQualityWhenLoaded) showTrackQuality();
            showQualityWhenLoaded = false;
        }, message -> {
            if (sequence != qualityRequest) return;
            qualityLoading = false;
            if (showQualityWhenLoaded) notify(message);
            showQualityWhenLoaded = false;
        });
    }

    private void showTrackQuality() {
        long id = current.id();
        List<String> options = qualityInfo.available;
        trackQualityDialog = ui.dialog("歌曲音质").setSingleChoiceItems(qualityInfo.labels(options),
                options.indexOf(player.quality()), (dialog, selected) -> {
            dialog.dismiss();
            if (current == null || current.id() != id) return;
            Bundle args = new Bundle();
            args.putString(PlaybackService.QUALITY, options.get(selected));
            args.putString(PlaybackService.MEDIA_ID, Long.toString(id));
            player.command(PlaybackService.SET_QUALITY, args, result -> { });
        }).setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener(dialog -> trackQualityDialog = null).show();
    }

    private void chooseSpeed() {
        float[] values = { .5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f };
        String[] labels = { "0.5×", "0.75×", "1×", "1.25×", "1.5×", "1.75×", "2×" };
        int selected = 2;
        for (int i = 0; i < values.length; i++) if (values[i] == speed) selected = i;
        ui.dialog("播放速度").setSingleChoiceItems(labels, selected, (dialog, index) -> {
            if (room() != null) { room().command("RATE","playback_rate",values[index]); dialog.dismiss(); return; }
            speed = values[index];
            prefs.edit().putFloat("speed", speed).apply();
            if (player.controller() != null) player.controller().setPlaybackSpeed(speed);
            dialog.dismiss();
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    @Override public void queue() {
        if (room() != null) { together(); return; }
        MediaController controller = player.controller();
        if (controller == null || current == null) return;
        String[] labels = new String[controller.getMediaItemCount()];
        for (int i = 0; i < labels.length; i++) {
            var item = controller.getMediaItemAt(i);
            labels[i] = selectedSong(item).title();
        }
        ui.dialog("播放队列").setSingleChoiceItems(labels, controller.getCurrentMediaItemIndex(), (dialog, index) -> {
            dialog.dismiss();
            if (player.controller() == controller && index < controller.getMediaItemCount()) {
                controller.seekToDefaultPosition(index);
                controller.play();
            }
        }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void copyLyrics() {
        String lyrics = playback.lyricsText();
        if (lyrics.isEmpty()) return;
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            notify("无法访问剪贴板");
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.lyrics), lyrics));
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) notify("歌词已复制");
    }

    static void action(NativeViews.Popup menu, String label, Runnable run) {
        menu.add(label, run);
    }

    long estimatedSongBytes(long id) {
        MusicCatalog.Song song = byId.get(id);
        return song == null ? 0 : song.estimatedBytes();
    }

    String preferredQuality() { return prefs.getString("quality", "original"); }

    void refreshPlaybackPreferences() {
        if (settings != null) settings.refreshPlaybackPreferences();
    }

    void setPreferredQuality(String quality) {
        prefs.edit().putString("quality", quality).apply();
        Bundle arguments = new Bundle();
        arguments.putString(PlaybackService.QUALITY, quality);
        arguments.putBoolean("preferred", true);
        player.command(PlaybackService.SET_QUALITY, arguments, result -> { });
    }

    void saveAttachment(Work<Response> download, String name, long limit) {
        MusicCloudApi.Account owner = account;
        if (owner == null) return;
        notify("正在下载…");
        workers.execute(() -> {
            try {
                var file = NativeFiles.stageAttachment(download.run(owner), getCacheDir(), name, limit);
                main.post(() -> {
                    if (isDestroyed() || account != owner || owner != api.activeAccount()) { file.file().delete(); return; }
                    try {
                        files.save(file.name(), file.mime(), target -> {
                            if (target == null || account != owner) { file.file().delete(); return; }
                            request(ignored -> {
                                try { files.copy(file.file(), target); }
                                finally { java.nio.file.Files.deleteIfExists(file.file().toPath()); }
                                return null;
                            }, ignored -> notify("文件已保存"));
                        });
                    } catch (android.content.ActivityNotFoundException unavailable) {
                        file.file().delete();
                        notify("系统文件选择器不可用。");
                    }
                });
            } catch (Exception error) {
                main.post(() -> { if (!isDestroyed() && account == owner) notify(MusicCloudApi.describe(error)); });
            }
        });
    }

    boolean motionRequested() {
        return prefs.getBoolean("motion", getPreferences(MODE_PRIVATE).getBoolean("ui_effects", false));
    }

    void setMotionRequested(boolean enabled) {
        prefs.edit().putBoolean("motion", enabled).apply();
        if (!enabled && settings != null) NativeViews.resetMotion(settings.view);
    }

    @Override public void toggleVisualizer() { changeVisualizer(!visualizer); }

    void changeVisualizer(boolean enabled) {
        if (savingVisualizer || account == null || enabled == visualizer) return;
        boolean previous = visualizer;
        savingVisualizer = true;
        visualizerRevision++;
        visualizer = enabled;
        syncVisualizerViews();
        request(owner -> api.put(owner, "/api/users/me/visualizer", json("enabled", enabled)), result -> {
            savingVisualizer = false;
            visualizerRevision++;
            visualizer = result.optBoolean("enabled", enabled);
            syncVisualizerViews();
        }, message -> {
            savingVisualizer = false;
            visualizerRevision++;
            visualizer = previous;
            syncVisualizerViews();
            notify(message);
        });
    }

    private void syncVisualizerViews() {
        settings.visualizerPreference(visualizer, savingVisualizer);
        playback.rhythmPreference(visualizer, savingVisualizer);
        updateRhythmSampling();
    }

    void refreshProfile() {
        int revision = visualizerRevision;
        request(owner -> api.get(owner, "/api/users/me"), result -> {
            profile = result;
            if (!savingVisualizer && revision == visualizerRevision) {
                visualizer = profile.optBoolean("VisualizerEnabled", true);
                syncVisualizerViews();
            }
            settings.update();
            if (tab == R.id.nav_account) settings.refreshNetworkInfo();
        });
    }

    boolean isAdmin() { return profile != null && "Admin".equals(text(profile, "Role")); }

    void syncLibrary() {
        request(owner -> api.post(owner, "/api/library/scan", json()), result -> {
            notify(text(result, "message"));
            fetchSongs();
        });
    }

    <T> void submit(androidx.appcompat.app.AlertDialog dialog, Work<T> work, Consumer<T> success) {
        var submit = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
        submit.setEnabled(false);
        request(work, result -> { dialog.dismiss(); success.accept(result); }, message -> {
            submit.setEnabled(true);
            notify(message);
        });
    }

    void assetsChanged(MusicCatalog.Song song, JSONObject assets) {
        MusicCatalog.Song original = byId.getOrDefault(song.id(), song);
        String cover = assets.has("cover_path") ? text(assets, "cover_path") : original.cover();
        MusicCatalog.Song updated = original.withAssets(cover, assets.optBoolean("has_custom_cover", original.customCover()),
                assets.optBoolean("has_custom_lyrics", original.customLyrics()));
        byId.put(song.id(), updated);
        renderLibrary(false);
        if (current != null && current.id() == song.id()) {
            current = updated;
            playback.song(updated);
            if (assets.has("has_custom_lyrics")) retryLyrics();
        }
        if (assets.has("cover_path")) {
            Bundle data = new Bundle();
            data.putString(PlaybackService.MEDIA_ID, Long.toString(song.id()));
            data.putString("cover", updated.cover());
            player.command(PlaybackService.SET_ARTWORK, data, result -> { });
        }
    }

    void signOut() {
        api.signOut();
        endSession("");
    }

    void exitApplication() {
        if (isFinishing() || exitRequested) return;
        exitRequested = true;
        shown = false;
        pending = null;
        player.close();
        PlaybackService.stopForAppExit(this);
        updates.cancelDownload();
        SongDownloadService.pause(this);
        finishAndRemoveTask();
    }

    void openAppUpdates() { updates.open(); }

    private void endSession(String message) {
        stopRhythm();
        coverSettings.accountEnded();
        downloads.close();
        savingVisualizer = false;
        account = null;
        profile = null;
        recoveringLogin = false;
        player.close();
        home = null;
        library = null;
        playback = null;
        if (roomDialog != null) { roomDialog.close(); roomDialog = null; }
        settings = null;
        extras = null;
        songs = Collections.emptyList();
        liked.clear();
        byId.clear();
        changingLikes.clear();
        clearSelection();
        cancelSearchDelay();
        visibleSongIds.clear();
        batchBusy = false;
        playlists = Collections.emptyList();
        playlistSongs = Collections.emptyList();
        tab = R.id.nav_library;
        group = LibraryScreen.Group.SONGS;
        folder = null;
        playlist = null;
        songFilter = null;
        current = null;
        resetAudioQuality();
        pending = null;
        query = "";
        playerOpen = false;
        restorePlayerOpen = false;
        lyricsOpen = false;
        libraryLoaded = false;
        restoreAttempted = false;
        preservePage = false;
        accountScrollY = 0;
        location = null;
        returnToSource = false;
        lyricsRequested = false;
        songsLoading = favoritesLoading = playlistsLoading = playlistLoading = false;
        songsError = favoritesError = playlistsError = playlistError = "";
        showLogin(message);
    }

    void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }

    void notify(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    void coversChanged() {
        if (library != null) library.reloadCovers();
        if (playback != null) playback.reloadCovers();
        storageChanged();
    }

    void storageChanged() {
        if (settings != null) settings.refreshCacheLocation();
        downloads.refreshLocations();
    }

    <T> void request(Work<T> work, Consumer<T> success) { request(work, success, this::notify); }

    <T> void request(Work<T> work, Consumer<T> success, Consumer<String> failure) {
        MusicCloudApi.Account owner = account;
        if (exitRequested || owner == null || owner != api.activeAccount()) return;
        workers.execute(() -> {
            try {
                T value = work.run(owner);
                main.post(() -> {
                    if (!exitRequested && !isDestroyed() && account == owner && owner == api.activeAccount()) success.accept(value);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (exitRequested || isDestroyed() || account != owner) return;
                    if (owner != api.activeAccount()) endSession(MusicCloudApi.describe(error));
                    else failure.accept(MusicCloudApi.describe(error));
                });
            }
        });
    }

    interface Work<T> { T run(MusicCloudApi.Account owner) throws Exception; }

    private record Selection(List<MusicCatalog.Song> queue, int index, boolean play, PlaybackSource source) { }
}

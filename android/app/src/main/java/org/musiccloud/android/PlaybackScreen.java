package org.musiccloud.android;

import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.CharacterStyle;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.core.view.OneShotPreDrawListener;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.musiccloud.android.NativeViews.FILL;
import static org.musiccloud.android.NativeViews.WRAP;

final class PlaybackScreen {
    private static final int EXPANDED_PADDING_DP = 10;

    interface Actions {
        void open(boolean open);
        void toggle();
        void skip(boolean next);
        void seek(long position);
        void mode();
        void favorite();
        void menu(View anchor);
        void queue();
        void openRoomChat();
        void retryLyrics();
        void toggleTranslation();
        void toggleVisualizer();
        void openArtists();
        void openAlbum();
        void songDetails();
        void songQuality();
    }

    final PlaybackPreview preview;
    final LinearLayout mini;
    final LinearLayout view;
    private final NativeViews ui;
    private final CoverImages covers;
    private final ImageView miniCover;
    private final ImageView cover;
    private final TextView miniTitle;
    private final TextView miniArtist;
    private final LinearLayout trackDetails;
    private final TextView title;
    private final TextView artist;
    private final TextView album;
    private final TextView quality;
    private final TextView playbackHeading;
    private final ValueAnimator bufferingMotion = new ValueAnimator();
    private float bufferingProgress;
    private String headingBase = "";
    private String headingSuffix = "";
    private final Actions actions;
    private boolean roomWaitingMode;
    private Runnable waitingAddAction;
    private final TextView playerStatus;
    private final LinearLayout controls;
    private final TextView elapsed;
    private final TextView total;
    private final ImageButton play;
    private final ImageButton miniPlay;
    private final ImageButton previous;
    private final ImageButton next;
    private final ImageButton miniNext;
    private final ImageButton mode;
    private final ImageButton favorite;
    private final SeekBar seek;
    private final LinearProgressIndicator miniProgress;
    private final View artPage;
    private final LinearLayout lyricPage;
    private final RecyclerView lyricList;
    private final LinearLayoutManager lyricLayout;
    private final TextView lyricStatus;
    private final View lyricRetry;
    private final MaterialButton translationToggle;
    private final View follow;
    private final LyricAdapter lyrics;
    private final RhythmBar fullRhythm;
    private final RhythmBar miniRhythm;
    private final MaterialButton lyricToggle;
    private final MaterialButton rhythmToggle;
    private String lyricsText = "";
    private MusicCatalog.Song displayedSong;
    private long duration;
    private boolean dragging;
    private boolean following = true;
    private final PathInterpolator lyricEasing = new PathInterpolator(.22f, .05f, .22f, 1f);
    private OneShotPreDrawListener pendingLyricScroll;

    PlaybackScreen(NativeViews ui, CoverImages covers, Actions actions) {
        this.ui = ui;
        this.covers = covers;
        this.actions = actions;
        this.headingBase = ui.context.getString(R.string.now_playing);
        mini = ui.column();
        mini.setBackground(ui.surface(R.color.music_surface_high, 20));
        mini.setClipToOutline(true);
        mini.setVisibility(View.GONE);
        miniProgress = ui.linearProgress(R.color.music_surface_low);
        miniProgress.setTrackThickness(ui.dp(3));
        miniProgress.setTrackCornerRadius(0);
        miniProgress.setMax(1000);
        LinearLayout strip = ui.row();
        strip.setPadding(ui.dp(10), ui.dp(3), ui.dp(3), ui.dp(3));
        mini.addView(strip);
        mini.addView(miniProgress, new LinearLayout.LayoutParams(FILL, WRAP));
        LinearLayout miniTrack = ui.row();
        miniTrack.setMinimumHeight(ui.dp(52));
        miniCover = ui.cover(12);
        miniTrack.addView(miniCover, new LinearLayout.LayoutParams(ui.dp(46), ui.dp(46)));
        LinearLayout miniLabels = ui.column();
        miniLabels.setPaddingRelative(ui.dp(10), 0, ui.dp(8), 0);
        miniTitle = ui.title("", 15);
        miniArtist = ui.text("", 12, R.color.music_on_variant);
        NativeViews.truncate(miniTitle, 1);
        NativeViews.truncate(miniArtist, 1);
        miniLabels.addView(miniTitle);
        LinearLayout miniDetails = ui.row();
        miniDetails.addView(miniArtist, new LinearLayout.LayoutParams(0, WRAP, 1));
        miniRhythm = new RhythmBar(ui, 8, 3);
        LinearLayout.LayoutParams miniRhythmParams = new LinearLayout.LayoutParams(ui.dp(30), ui.dp(15));
        miniRhythmParams.setMarginStart(ui.dp(6));
        miniDetails.addView(miniRhythm, miniRhythmParams);
        miniLabels.addView(miniDetails);
        miniTrack.addView(miniLabels, new LinearLayout.LayoutParams(0, WRAP, 1));
        ui.clickable(miniTrack, () -> actions.open(true));
        strip.addView(miniTrack, new LinearLayout.LayoutParams(0, WRAP, 1));
        miniPlay = ui.icon(R.drawable.ic_play, ui.context.getString(R.string.play), actions::toggle);
        miniPlay.setBackground(ui.ripple(R.color.music_primary_container, R.color.music_on_primary_container, 20));
        miniNext = ui.icon(R.drawable.ic_next, ui.context.getString(R.string.next_track), () -> actions.skip(true));
        strip.addView(miniPlay, iconSize(48));
        strip.addView(miniNext, iconSize(48));
        strip.addView(ui.icon(R.drawable.ic_queue, "播放列表", actions::queue), iconSize(48));

        view = ui.column();
        view.setBackgroundColor(ui.color(R.color.music_surface));
        LinearLayout header = ui.row();
        header.setPadding(ui.dp(8), 0, ui.dp(8), 0);
        header.addView(ui.icon(R.drawable.ic_down, "收起播放器", () -> actions.open(false)), iconSize(48));
        playbackHeading = ui.title(ui.context.getString(R.string.now_playing), 20);
        playbackHeading.setGravity(Gravity.CENTER);
        playbackHeading.setMaxLines(1);
        playbackHeading.setAutoSizeTextTypeUniformWithConfiguration(12, 20, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        playbackHeading.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        header.addView(playbackHeading, new LinearLayout.LayoutParams(0, WRAP, 1));
        ImageButton options = ui.icon(R.drawable.ic_more, "播放选项", () -> { });
        options.setOnClickListener(actions::menu);
        header.addView(options, iconSize(48));
        view.addView(header);

        FrameLayout body = new FrameLayout(ui.context);
        trackDetails = ui.column();
        trackDetails.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        trackDetails.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(14));
        cover = ui.cover(26);
        trackDetails.addView(cover, iconSize(92));
        cover.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (right - left != oldRight - oldLeft) showArtwork();
        });
        title = ui.title("", 28);
        title.setGravity(Gravity.CENTER);
        NativeViews.truncate(title, 2);
        ui.clickable(title, actions::songDetails);
        ui.add(trackDetails, title, 14);
        artist = metadataLink(16, 2, actions::openArtists);
        album = metadataLink(13, 1, actions::openAlbum);
        quality = ui.text("", 12, R.color.music_on_primary_container);
        quality.setGravity(Gravity.CENTER);
        quality.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        quality.setLines(1);
        quality.setBackground(ui.surface(R.color.music_primary_container, 12));
        ui.clickable(quality, () -> {
            if (roomWaitingMode && waitingAddAction != null) waitingAddAction.run();
            else actions.songQuality();
        });
        quality.setVisibility(View.GONE);
        LinearLayout.LayoutParams qualityParams = new LinearLayout.LayoutParams(WRAP,
                Math.max(ui.dp(36), quality.getLineHeight() + ui.dp(8)));
        qualityParams.topMargin = ui.dp(4);
        trackDetails.addView(quality, qualityParams);
        ScrollView artworkScroll = new ScrollView(ui.context) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec) - trackDetails.getPaddingLeft() - trackDetails.getPaddingRight();
                int available = MeasureSpec.getSize(heightSpec) - trackDetails.getPaddingTop() - trackDetails.getPaddingBottom()
                        - ui.dp(14) - textHeight(title, width) - textHeight(artist, width)
                        - (album.getVisibility() == GONE ? 0 : textHeight(album, width))
                        - qualityParams.height - qualityParams.topMargin;
                int size = Math.max(ui.dp(72), Math.min(ui.dp(400), Math.min(width, available)));
                int spare = Math.max(0, available - size);
                int gap = Math.min(ui.dp(20), spare / 3);
                LinearLayout.LayoutParams artwork = (LinearLayout.LayoutParams) cover.getLayoutParams();
                LinearLayout.LayoutParams heading = (LinearLayout.LayoutParams) title.getLayoutParams();
                int top = (spare - gap) * 3 / 4;
                if (artwork.width != size || artwork.topMargin != top || heading.topMargin != ui.dp(14) + gap) {
                    artwork.width = size;
                    artwork.height = size;
                    artwork.topMargin = top;
                    heading.topMargin = ui.dp(14) + gap;
                    cover.forceLayout();
                    trackDetails.forceLayout();
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        artworkScroll.setFillViewport(true);
        artworkScroll.addView(trackDetails, new ScrollView.LayoutParams(FILL, WRAP));
        artPage = artworkScroll;
        body.addView(artPage, new FrameLayout.LayoutParams(FILL, FILL));

        lyricPage = ui.column();
        lyricPage.setVisibility(View.GONE);
        lyricPage.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        lyricStatus = ui.text("正在加载歌词…", 15, R.color.music_on_variant);
        lyricStatus.setGravity(Gravity.CENTER);
        ui.add(lyricPage, lyricStatus, 18);
        lyricRetry = ui.textButton("重试歌词", actions::retryLyrics);
        lyricRetry.setVisibility(View.GONE);
        lyricPage.addView(lyricRetry);
        translationToggle = ui.toggleButton("中文翻译", actions::toggleTranslation);
        translationToggle.setVisibility(View.GONE);
        var translationParams = new LinearLayout.LayoutParams(WRAP, WRAP);
        translationParams.gravity = Gravity.CENTER_HORIZONTAL;
        lyricPage.addView(translationToggle, translationParams);
        lyricList = new RecyclerView(ui.context);
        lyricLayout = new LinearLayoutManager(ui.context);
        lyricList.setLayoutManager(lyricLayout);
        lyricList.setItemAnimator(null);
        lyrics = new LyricAdapter(actions);
        lyricList.setAdapter(lyrics);
        lyricPage.addView(lyricList, new LinearLayout.LayoutParams(FILL, 0, 1));
        follow = ui.textButton("跟随当前歌词", () -> {
            following = true;
            centerLyric();
            updateFollow();
        });
        lyricPage.addView(follow);
        lyricList.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(RecyclerView list, int state) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING && lyrics.active >= 0) {
                    cancelPendingLyricScroll();
                    following = false;
                    updateFollow();
                }
            }
        });
        follow.setVisibility(View.GONE);
        body.addView(lyricPage, new FrameLayout.LayoutParams(FILL, FILL));

        controls = ui.column();
        preview = new PlaybackPreview(ui, actions::queue, actions::openRoomChat);
        ui.add(controls, preview, 4);
        playerStatus = ui.text("", 13, R.color.music_on_variant);
        playerStatus.setGravity(Gravity.CENTER);
        NativeViews.truncate(playerStatus, 1);
        playerStatus.setLines(1);
        playerStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        playerStatus.setVisibility(View.GONE);
        controls.addView(playerStatus, new LinearLayout.LayoutParams(FILL,
                Math.max(ui.dp(20), playerStatus.getLineHeight() + ui.dp(4))));
        fullRhythm = new RhythmBar(ui, PlaybackSpectrum.BAND_COUNT, 7);
        updateControlsPadding();
        LinearLayout.LayoutParams rhythmParams = new LinearLayout.LayoutParams(FILL, ui.dp(22));
        rhythmParams.setMargins(ui.dp(8), ui.dp(2), ui.dp(8), 0);
        controls.addView(fullRhythm, rhythmParams);
        seek = new SeekBar(ui.context);
        seek.setMax(1000);
        ui.styleSeekBar(seek);
        seek.setContentDescription("播放进度");
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                if (duration > 0) actions.seek(position(bar.getProgress()));
            }
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser || duration <= 0) return;
                updateTime(elapsed, position(progress));
                if (!dragging) actions.seek(position(progress));
            }
        });
        controls.addView(seek, new LinearLayout.LayoutParams(FILL, ui.dp(40)));
        LinearLayout times = ui.row();
        times.setPadding(ui.dp(6), 0, ui.dp(6), 0);
        elapsed = ui.text("0:00", 13, R.color.music_on_variant);
        total = ui.text("0:00", 13, R.color.music_on_variant);
        elapsed.setTypeface(Typeface.MONOSPACE);
        total.setTypeface(Typeface.MONOSPACE);
        times.addView(elapsed, new LinearLayout.LayoutParams(0, WRAP, 1));
        times.addView(total);
        controls.addView(times);

        LinearLayout transport = new LinearLayout(ui.context) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = MeasureSpec.getSize(widthSpec);
                int side = Math.min(ui.dp(48), width / 5);
                int main = ui.dp(64);
                int gap = Math.min(ui.dp(10), Math.max(0, (width - 4 * side - main) / 4));
                for (int index = 0; index < getChildCount(); index++) {
                    LayoutParams params = (LayoutParams) getChildAt(index).getLayoutParams();
                    params.width = index == 2 ? Math.min(main, width - 4 * (side + gap)) : side;
                    params.setMarginStart(index == 0 ? 0 : gap);
                    params.resolveLayoutDirection(getLayoutDirection());
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        transport.setGravity(Gravity.CENTER);
        mode = ui.icon(R.drawable.ic_repeat, "列表循环", actions::mode);
        previous = ui.icon(R.drawable.ic_previous, ui.context.getString(R.string.previous_track), () -> actions.skip(false));
        play = ui.icon(R.drawable.ic_play, ui.context.getString(R.string.play), actions::toggle);
        play.setBackground(ui.ripple(R.color.music_primary, R.color.music_on_primary, 30));
        play.setImageTintList(ColorStateList.valueOf(ui.color(R.color.music_on_primary)));
        next = ui.icon(R.drawable.ic_next, ui.context.getString(R.string.next_track), () -> actions.skip(true));
        favorite = ui.icon(R.drawable.ic_favorite_outline, "喜欢", actions::favorite);
        transport.addView(mode, iconSize(48));
        transport.addView(previous, iconSize(48));
        transport.addView(play, new LinearLayout.LayoutParams(ui.dp(64), ui.dp(56)));
        transport.addView(next, iconSize(48));
        transport.addView(favorite, iconSize(48));
        ui.add(controls, transport, 6);

        LinearLayout shortcuts = ui.row();
        shortcuts.setGravity(Gravity.CENTER);
        lyricToggle = ui.toggleButton(ui.context.getString(R.string.lyrics), () -> showLyrics(!lyricsVisible()));
        shortcuts.addView(lyricToggle, shortcutParams(false));
        var queue = ui.textButton(ui.context.getString(R.string.play_queue), actions::queue);
        queue.setContentDescription("播放队列");
        shortcuts.addView(queue, shortcutParams(true));
        rhythmToggle = ui.toggleButton(ui.context.getString(R.string.rhythm_bar), actions::toggleVisualizer);
        shortcuts.addView(rhythmToggle, shortcutParams(true));
        lyricToggle.setCornerRadius(ui.dp(18));
        queue.setCornerRadius(ui.dp(18));
        rhythmToggle.setCornerRadius(ui.dp(18));
        rhythmToggle.setPaddingRelative(ui.dp(8), rhythmToggle.getPaddingTop(),
                ui.dp(8), rhythmToggle.getPaddingBottom());
        ui.add(controls, shortcuts, 7);

        View dock = ui.scroll(controls);
        dock.setBackground(ui.surface(R.color.music_surface_low, 24));
        dock.setClipToOutline(true);
        view.addView(new PlayerContent(ui, body, dock), new LinearLayout.LayoutParams(FILL, 0, 1));
    }

    private LinearLayout.LayoutParams iconSize(float dp) { return new LinearLayout.LayoutParams(ui.dp(dp), ui.dp(dp)); }

    private static int textHeight(TextView text, int width) {
        int mode = text.getLayoutParams().width == FILL ? View.MeasureSpec.EXACTLY : View.MeasureSpec.AT_MOST;
        text.measure(View.MeasureSpec.makeMeasureSpec(Math.max(0, width), mode),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        return text.getMeasuredHeight();
    }

    private void updateControlsPadding() {
        boolean compact = playerStatus.getVisibility() == View.GONE && fullRhythm.getVisibility() == View.GONE;
        controls.setPadding(ui.dp(12), ui.dp(compact ? 2 : EXPANDED_PADDING_DP), ui.dp(12), ui.dp(7));
    }

    private TextView metadataLink(int textSize, int lines, Runnable action) {
        TextView link = ui.text("", textSize, R.color.music_primary);
        link.setGravity(Gravity.CENTER);
        link.setPadding(ui.dp(12), 0, ui.dp(12), 0);
        link.setMinimumHeight(ui.dp(40));
        link.setMinimumWidth(ui.dp(48));
        link.setPaintFlags(link.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
        NativeViews.truncate(link, lines);
        ui.clickable(link, action);
        trackDetails.addView(link, new LinearLayout.LayoutParams(WRAP, WRAP));
        return link;
    }

    private LinearLayout.LayoutParams shortcutParams(boolean spaced) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, WRAP, 1);
        if (spaced) params.setMarginStart(ui.dp(10));
        return params;
    }

    private final class PlayerContent extends LinearLayout {
        PlayerContent(NativeViews ui, View body, View dock) {
            super(ui.context);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            addView(body, new LayoutParams(FILL, 0, 1));
            LayoutParams dockParams = new LayoutParams(FILL, WRAP);
            dockParams.setMargins(ui.dp(10), ui.dp(2), ui.dp(10), ui.dp(8));
            addView(dock, dockParams);
        }

        private int collapsedHeight(View row) {
            if (row.getVisibility() != GONE) return 0;
            LayoutParams params = (LayoutParams) row.getLayoutParams();
            return params.height + params.topMargin + params.bottomMargin;
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec);
            boolean sideBySide = width >= ui.dp(600) && width > MeasureSpec.getSize(heightSpec);
            setOrientation(sideBySide ? HORIZONTAL : VERTICAL);
            int height = MeasureSpec.getSize(heightSpec);
            preview.compact(height < ui.dp(sideBySide ? 360 : 600));
            // Only the artwork uses the expanded dock as its reference. Lyrics take the full viewport.
            FrameLayout.LayoutParams art = (FrameLayout.LayoutParams) artPage.getLayoutParams();
            art.bottomMargin = sideBySide ? 0 : collapsedHeight(playerStatus) + collapsedHeight(fullRhythm)
                    + ui.dp(EXPANDED_PADDING_DP) - controls.getPaddingTop();
            LayoutParams body = (LayoutParams) getChildAt(0).getLayoutParams();
            body.width = sideBySide ? 0 : FILL;
            body.height = sideBySide ? FILL : 0;
            LayoutParams dock = (LayoutParams) getChildAt(1).getLayoutParams();
            dock.gravity = sideBySide ? Gravity.CENTER_VERTICAL : Gravity.CENTER_HORIZONTAL;
            dock.width = sideBySide ? Math.min(ui.dp(416), Math.max(ui.dp(312), width / 2))
                    : width > ui.dp(580) ? ui.dp(552) : FILL;
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    void song(MusicCatalog.Song song) {
        if (song != null) {
            roomWaitingMode = false;
            waitingAddAction = null;
        }
        if (Objects.equals(displayedSong, song) && !roomWaitingMode) return;
        boolean newTrack = song != null && (displayedSong == null || displayedSong.id() != song.id());
        boolean showMini = displayedSong == null;
        displayedSong = song;
        mini.setVisibility(song == null ? View.GONE : View.VISIBLE);
        showArtwork();
        if (song == null) { clearRhythm(); return; }
        miniTitle.setText(song.title());
        miniArtist.setText(song.artists());
        title.setText(song.title());
        title.setContentDescription(ui.context.getString(R.string.open_song_details, song.title()));
        artist.setText(song.artists());
        boolean hasArtists = !song.artistNames().isEmpty();
        artist.setClickable(hasArtists);
        artist.setFocusable(hasArtists);
        artist.setTextColor(ui.color(hasArtists ? R.color.music_primary : R.color.music_on_variant));
        artist.setPaintFlags(hasArtists ? artist.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG
                : artist.getPaintFlags() & ~Paint.UNDERLINE_TEXT_FLAG);
        artist.setContentDescription(hasArtists ? ui.context.getString(R.string.open_artist, song.artists()) : null);
        album.setText(song.album());
        album.setContentDescription(ui.context.getString(R.string.open_album, song.album()));
        album.setVisibility(song.album().isEmpty() ? View.GONE : View.VISIBLE);
        covers.show(miniCover, song.cover(), R.drawable.ic_music_note);
        if (newTrack) {
            clearRhythm();
            if (showMini && mini.isShown()) ui.enter(mini, 0, 8);
            else if (miniTitle.isShown()) ui.enter(miniTitle, 6, 0);
            if (artPage.isShown()) ui.enter(trackDetails, 0, 8);
        }
    }

    /** P0-05: Keeps PlaybackScreen and mini bar intact when a Together room queue drains. */
    void showRoomWaiting(boolean canAdd, Runnable goAddSong) {
        roomWaitingMode = true;
        waitingAddAction = goAddSong;
        displayedSong = null;
        clearRhythm();
        mini.setVisibility(View.VISIBLE);
        miniTitle.setText("大家点的歌已播完");
        miniArtist.setText("一起听 · 等待下一次点歌");
        covers.cancel(miniCover);
        miniCover.setImageResource(R.drawable.ic_music_note);
        miniCover.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        showArtwork();
        title.setText("大家点的歌已播完");
        title.setContentDescription("大家点的歌已播完");
        artist.setText("等待下一次点歌");
        artist.setClickable(false);
        artist.setFocusable(false);
        artist.setTextColor(ui.color(R.color.music_on_variant));
        artist.setPaintFlags(artist.getPaintFlags() & ~Paint.UNDERLINE_TEXT_FLAG);
        artist.setContentDescription(null);
        album.setText("");
        album.setVisibility(View.GONE);
        seek.setEnabled(false);
        seek.setProgress(0);
        miniProgress.setProgress(0);
        play.setEnabled(false);
        miniPlay.setEnabled(false);
        next.setEnabled(false);
        miniNext.setEnabled(false);
        favorite.setEnabled(false);
        if (canAdd) {
            quality.setText("＋ 去点歌");
            quality.setContentDescription("去点歌");
            quality.setVisibility(View.VISIBLE);
        } else {
            quality.setText("");
            quality.setVisibility(View.GONE);
        }
    }

    private void showArtwork() {
        covers.show(cover, displayedSong == null ? "" : displayedSong.cover(), R.drawable.ic_music_note, cover.getWidth());
    }

    void reloadCovers() {
        if (displayedSong == null) return;
        covers.cancel(cover);
        covers.cancel(miniCover);
        showArtwork();
        covers.show(miniCover, displayedSong.cover(), R.drawable.ic_music_note);
    }

    void controls(boolean playing, boolean canSkip, int playbackMode, boolean liked, String sound, boolean buffering, String error) {
        controls(playing, true, canSkip, canSkip, playbackMode, liked, !roomWaitingMode, sound,
                new LocalPlaybackGate.HeadingStatus(ui.context.getString(R.string.now_playing),
                        buffering ? " · 正在缓冲" : ""), error);
    }

    void controls(boolean playing, boolean canPlay, boolean canPrevious, boolean canNext, int playbackMode,
                  boolean liked, boolean canFavorite, String sound, LocalPlaybackGate.HeadingStatus heading, String error) {
        int icon = playing ? R.drawable.ic_pause : R.drawable.ic_play;
        String label = ui.context.getString(playing ? R.string.pause : R.string.play);
        miniPlay.setImageResource(icon);
        miniPlay.setContentDescription(label);
        miniPlay.setEnabled(canPlay);
        play.setImageResource(icon);
        play.setContentDescription(label);
        play.setEnabled(canPlay);
        previous.setEnabled(canPrevious);
        next.setEnabled(canNext);
        miniNext.setEnabled(canNext);
        int[] modes = { R.drawable.ic_repeat, R.drawable.ic_repeat_one, R.drawable.ic_shuffle };
        String[] modeLabels = { "列表循环", "单曲循环", "随机播放" };
        mode.setImageResource(modes[playbackMode]);
        mode.setContentDescription(modeLabels[playbackMode]);
        favorite.setImageResource(liked ? R.drawable.ic_favorite : R.drawable.ic_favorite_outline);
        favorite.setContentDescription(liked ? "取消喜欢" : "喜欢");
        favorite.setEnabled(canFavorite);
        if (!roomWaitingMode) {
            if (!sound.contentEquals(quality.getText())) {
                quality.setText(sound);
                quality.setContentDescription(ui.context.getString(R.string.open_song_quality, sound));
            }
            quality.setVisibility(sound.isEmpty() ? View.GONE : View.VISIBLE);
        }
        updateHeadingStatus(heading);
        if (!error.contentEquals(playerStatus.getText())) playerStatus.setText(error);
        playerStatus.setVisibility(error.isEmpty() ? View.GONE : View.VISIBLE);
        updateControlsPadding();
    }

    private void updateHeadingStatus(LocalPlaybackGate.HeadingStatus status) {
        String base = status == null ? ui.context.getString(R.string.now_playing) : status.baseTitle();
        String suffix = status == null ? "" : status.suffix();
        boolean show = !suffix.isEmpty();
        boolean animate = playbackHeading.isShown() && playbackHeading.isLaidOut() && ui.motionEnabled();
        if (base.equals(headingBase) && suffix.equals(headingSuffix) && (animate || !bufferingMotion.isStarted())) {
            return;
        }
        bufferingMotion.cancel();
        bufferingMotion.removeAllUpdateListeners();
        boolean replace = !base.equals(headingBase) || playbackHeading.getAlpha() < 1f
                || (show && bufferingProgress > 0f && !(base + suffix).contentEquals(playbackHeading.getText()));
        headingBase = base;
        headingSuffix = suffix;

        if (!animate) {
            settleHeading();
            return;
        }
        if (replace) {
            // Fade the old line out before changing its text and centered width.
            float alpha = playbackHeading.getAlpha();
            bufferingMotion.setInterpolator(new android.view.animation.LinearInterpolator());
            bufferingMotion.setFloatValues(-alpha, 1f);
            bufferingMotion.setDuration(Math.round(130 * (alpha + 1f)));
            bufferingMotion.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                boolean swapped;
                @Override public void onAnimationUpdate(ValueAnimator animation) {
                    float phase = (float) animation.getAnimatedValue();
                    if (!swapped && phase >= 0f) {
                        settleHeading();
                        swapped = true;
                    }
                    playbackHeading.setAlpha(Math.abs(phase));
                }
            });
            bufferingMotion.setCurrentFraction(0f);
            bufferingMotion.start();
            return;
        }
        if (show && bufferingProgress == 0f) applyHeadingSpannable(base, suffix);
        float target = show ? 1f : 0f;
        if (bufferingProgress == target) {
            drawBuffering(target);
            return;
        }
        // Reverse from the current frame if the player changes state mid-transition.
        bufferingMotion.setInterpolator(new PathInterpolator(.2f, 0f, .2f, 1f));
        bufferingMotion.addUpdateListener(animation -> drawBuffering((float) animation.getAnimatedValue()));
        bufferingMotion.setFloatValues(bufferingProgress, target);
        bufferingMotion.setDuration(Math.round((show ? 230 : 180) * Math.abs(target - bufferingProgress)));
        bufferingMotion.setCurrentFraction(0f);
        bufferingMotion.start();
    }

    private void settleHeading() {
        bufferingProgress = headingSuffix.isEmpty() ? 0f : 1f;
        applyHeadingSpannable(headingBase, headingSuffix);
        playbackHeading.setAlpha(1f);
        playbackHeading.setTranslationX(0f);
    }

    private void applyHeadingSpannable(String base, String suffix) {
        if (suffix.isEmpty()) {
            playbackHeading.setText(base);
            return;
        }
        SpannableString title = new SpannableString(base + suffix);
        int start = base.length();
        title.setSpan(new android.text.style.RelativeSizeSpan(0.8f), start, title.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        title.setSpan(new CharacterStyle() {
            @Override public void updateDrawState(TextPaint paint) {
                paint.setAlpha(Math.round(paint.getAlpha() * bufferingProgress));
                paint.baselineShift += Math.round(ui.dp(4) * (1f - bufferingProgress));
            }
        }, start, title.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        playbackHeading.setText(title);
    }

    private void drawBuffering(float progress) {
        bufferingProgress = progress;
        if (headingSuffix.isEmpty() && progress == 0f) {
            playbackHeading.setText(headingBase);
        }
        // Offset the centered line by half the hidden suffix to keep the main title in place.
        CharSequence title = playbackHeading.getText();
        int start = Math.min(headingBase.length(), title.length());
        float width = android.text.Layout.getDesiredWidth(title, start, title.length(), playbackHeading.getPaint());
        playbackHeading.setTranslationX(width * .5f * (1f - progress));
        playbackHeading.invalidate();
    }

    void time(long position, long duration, boolean canSeek) {
        this.duration = Math.max(0, duration);
        seek.setEnabled(canSeek && duration > 0);
        int progress = duration <= 0 ? 0 : (int) Math.min(1000, Math.max(0, position * 1000d / duration));
        if (!dragging) {
            seek.setProgress(progress);
            updateTime(elapsed, position);
        }
        updateTime(total, duration);
        miniProgress.setProgress(progress);
        if (lyricsVisible() && lyrics.select(position) && following) centerLyric();
    }

    private long position(int progress) { return Math.round(duration * (progress / 1000d)); }

    private static void updateTime(TextView view, long time) {
        long seconds = Math.max(0, time) / 1000;
        if (Long.valueOf(seconds).equals(view.getTag())) return;
        view.setTag(seconds);
        view.setText(MusicCatalog.clock(time));
    }

    boolean lyricsVisible() { return lyricPage.getVisibility() == View.VISIBLE; }

    String lyricsText() { return lyricsText; }

    void showLyrics(boolean show) {
        if (lyricsVisible() == show) return;
        artPage.setVisibility(show ? View.GONE : View.VISIBLE);
        lyricPage.setVisibility(show ? View.VISIBLE : View.GONE);
        lyricToggle.setChecked(show);
        if (view.isShown()) ui.enter(show ? lyricPage : artPage, show ? 12 : -12, 0);
        if (show && following) centerLyric();
        if (!show) stopLyricMotion();
    }

    void lyrics(Lyrics content, String status, boolean failed) {
        stopLyricMotion();
        following = true;
        translationToggle.setVisibility(View.GONE);
        lyrics.translations = null;
        lyricsText = content.text();
        lyrics.setLines(content.lines());
        lyricLayout.scrollToPositionWithOffset(0, 0);
        lyricStatus.setText(status);
        lyricStatus.setVisibility(content.lines().isEmpty() ? View.VISIBLE : View.GONE);
        lyricRetry.setVisibility(failed ? View.VISIBLE : View.GONE);
        updateFollow();
        if (!content.lines().isEmpty() && lyricList.isShown()) ui.enter(lyricList, 0, 8);
    }

    void translation(boolean enabled, boolean loading, boolean failed, JSONObject lines) {
        translationToggle.setVisibility(View.VISIBLE);
        translationToggle.setChecked(enabled);
        translationToggle.setText(!enabled ? "中文翻译 · 关" : loading ? "翻译中…"
                : failed ? "翻译失败 · 关闭" : "中文翻译 · 开");
        JSONObject visible = enabled ? lines : null;
        if (lyrics.translations == visible) return;
        lyrics.translations = visible;
        lyrics.notifyItemRangeChanged(0, lyrics.getItemCount());
        if (following && lyricsVisible()) centerLyric();
    }

    private void cancelPendingLyricScroll() {
        if (pendingLyricScroll != null) pendingLyricScroll.removeListener();
        pendingLyricScroll = null;
    }

    void stopLyricMotion() {
        cancelPendingLyricScroll();
        lyricList.stopScroll();
        NativeViews.resetMotion(lyricList);
    }

    void centerLyric() {
        if (!following || !lyricsVisible() || lyrics.lines.isEmpty()) return;
        cancelPendingLyricScroll();
        lyricList.stopScroll();
        int index = lyrics.active;
        int offset = lyricList.getHeight() / 3;
        if (index < 0) {
            lyricLayout.scrollToPositionWithOffset(0, 0);
        } else if (!lyricList.isShown() || !ui.motionEnabled() || lyricLayout.findViewByPosition(index) == null) {
            // Don't animate through a whole song on a seek or when restoring playback.
            lyricLayout.scrollToPositionWithOffset(index, offset);
        } else {
            // The active typeface and translated lines can both change row heights.
            // Measure after RecyclerView has applied the pending adapter updates.
            pendingLyricScroll = OneShotPreDrawListener.add(lyricList, () -> {
                pendingLyricScroll = null;
                if (!following || index != lyrics.active || !lyricList.isShown()) return;
                View line = lyricLayout.findViewByPosition(index);
                int anchor = lyricList.getHeight() / 3;
                if (line == null || !ui.motionEnabled()) {
                    lyricLayout.scrollToPositionWithOffset(index, anchor);
                    return;
                }
                int distance = lyricLayout.getDecoratedTop(line) - lyricList.getPaddingTop() - anchor;
                if (Math.abs(distance) < 2 || !lyricList.canScrollVertically(Integer.signum(distance))) return;
                long gap = index + 1 < lyrics.lines.size()
                        ? lyrics.lines.get(index + 1).time - lyrics.lines.get(index).time : 1000;
                int millis = (int) Math.max(120, Math.min(320, gap * .65));
                lyricList.smoothScrollBy(0, distance, lyricEasing, millis);
            });
            lyricList.invalidate();
        }
    }

    private void updateFollow() { follow.setVisibility(following ? View.GONE : View.VISIBLE); }

    void rhythmPreference(boolean enabled, boolean saving) {
        rhythmToggle.setEnabled(true);
        rhythmToggle.setChecked(enabled);
        rhythmToggle.setEnabled(!saving);
        fullRhythm.setVisibility(enabled ? View.VISIBLE : View.GONE);
        miniRhythm.setVisibility(enabled ? View.VISIBLE : View.GONE);
        updateControlsPadding();
    }

    void rhythmFrame(byte[] levels, boolean fullScreen) {
        (fullScreen ? fullRhythm : miniRhythm).setLevels(levels);
    }

    void clearRhythm() {
        fullRhythm.clear();
        miniRhythm.clear();
    }

    record Lyric(long time, String text, String row) { }

    record Lyrics(List<Lyric> lines, String text) {
        static final Lyrics EMPTY = new Lyrics(Collections.emptyList(), "");
        private static final Pattern TIME = Pattern.compile("\\[(\\d{1,5}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
        private static final Pattern OFFSET = Pattern.compile("(?im)^\\s*\\[offset:([+-]?\\d{1,8})]\\s*$");
        private static final Pattern METADATA = Pattern.compile("\\[[A-Za-z]+:.*]");

        static Lyrics parse(String lrc) {
            if (lrc.startsWith("\uFEFF")) lrc = lrc.substring(1);
            Matcher offsetTag = OFFSET.matcher(lrc);
            long offset = offsetTag.find() ? Long.parseLong(offsetTag.group(1)) : 0;
            List<Lyric> timed = new ArrayList<>();
            List<Lyric> untimed = new ArrayList<>();
            List<String> plain = new ArrayList<>();
            int index = 0;
            for (String line : lrc.split("\\r\\n|\\n|\\r", -1)) {
                String row = Integer.toString(index++);
                List<Long> times = new ArrayList<>();
                Matcher tags = TIME.matcher(line);
                int end = 0;
                while (tags.find() && line.substring(end, tags.start()).trim().isEmpty()) {
                    String fraction = tags.group(3);
                    long milliseconds = fraction == null ? 0 : Long.parseLong((fraction + "00").substring(0, 3));
                    long base = Long.parseLong(tags.group(1)) * 60_000 + Long.parseLong(tags.group(2)) * 1000;
                    times.add(Math.max(0, base + milliseconds - offset));
                    end = tags.end();
                }
                String text = line.substring(end);
                String words = text.trim();
                if (times.isEmpty() && METADATA.matcher(words).matches()) continue;
                plain.add(text);
                if (words.isEmpty()) continue;
                if (times.isEmpty()) untimed.add(new Lyric(-1, words, row));
                for (long time : times) timed.add(new Lyric(time, words, row));
            }
            if (timed.isEmpty() && untimed.isEmpty()) return EMPTY;
            timed.sort(Comparator.comparingLong(Lyric::time));
            return new Lyrics(timed.isEmpty() ? untimed : timed, String.join("\n", plain));
        }
    }

    private final class LyricAdapter extends RecyclerView.Adapter<LyricHolder> {
        private final Actions actions;
        private List<Lyric> lines = Collections.emptyList();
        private JSONObject translations;
        int active = -1;

        LyricAdapter(Actions actions) { this.actions = actions; }

        void setLines(List<Lyric> values) {
            active = -1;
            int previousCount = lines.size();
            lines = Collections.emptyList();
            if (previousCount > 0) notifyItemRangeRemoved(0, previousCount);
            lines = values;
            if (!values.isEmpty()) notifyItemRangeInserted(0, values.size());
        }

        boolean select(long position) {
            if (lines.isEmpty() || lines.get(0).time < 0) return false;
            int low = 0;
            int high = lines.size();
            while (low < high) {
                int mid = (low + high) / 2;
                if (lines.get(mid).time <= position) low = mid + 1;
                else high = mid;
            }
            int current = low - 1;
            if (current == active) return false;
            int previous = active;
            active = current;
            if (previous >= 0) notifyItemChanged(previous);
            if (active >= 0) notifyItemChanged(active);
            return true;
        }

        @Override public int getItemCount() { return lines.size(); }

        @Override public LyricHolder onCreateViewHolder(ViewGroup parent, int type) {
            TextView line = ui.text("", 18, R.color.music_on_variant);
            line.setLayoutParams(new RecyclerView.LayoutParams(FILL, WRAP));
            line.setGravity(Gravity.CENTER);
            line.setPadding(ui.dp(8), ui.dp(13), ui.dp(8), ui.dp(13));
            LyricHolder holder = new LyricHolder(line);
            ui.clickable(line, () -> {
                int index = holder.getBindingAdapterPosition();
                if (index != RecyclerView.NO_POSITION && lines.get(index).time >= 0) actions.seek(lines.get(index).time);
            });
            return holder;
        }

        @Override public void onBindViewHolder(LyricHolder holder, int position) {
            Lyric line = lines.get(position);
            String translation = translations == null ? "" : translations.optString(line.row, "");
            if (translation.isEmpty()) {
                holder.line.setText(line.text);
            } else {
                SpannableString pair = new SpannableString(line.text + "\n" + translation);
                pair.setSpan(new RelativeSizeSpan(.82f), line.text.length() + 1, pair.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                holder.line.setText(pair);
            }
            holder.line.setClickable(line.time >= 0);
            holder.line.setTypeface(null, position == active ? Typeface.BOLD : Typeface.NORMAL);
            holder.line.setTextColor(ui.color(position == active ? R.color.music_primary : R.color.music_on_variant));
        }
    }

    private static final class LyricHolder extends RecyclerView.ViewHolder {
        final TextView line;
        LyricHolder(TextView line) { super(line); this.line = line; }
    }

}

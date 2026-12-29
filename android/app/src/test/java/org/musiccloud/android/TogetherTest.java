package org.musiccloud.android;

import android.os.Looper;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.function.BooleanSupplier;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import static org.robolectric.Shadows.shadowOf;
import static org.musiccloud.android.MusicCloudApi.json;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class TogetherTest {
    @Test public void helpOpensWithoutClosingRoomOrStartingNetwork() {
        var app=org.robolectric.RuntimeEnvironment.getApplication();
        shadowOf(app).declareComponentUnbindable(new android.content.ComponentName(app,PlaybackService.class));
        var service=org.robolectric.Robolectric.buildService(PlaybackService.class).create();
        try (var host=org.robolectric.Robolectric.buildActivity(MainActivity.class).setup()) {
            TogetherPlayer player=PlaybackService.together();
            player.wire=new TogetherWire(null,(r,l)->{throw new AssertionError("unexpected network");},player);
            var panel=new TogetherDialog(host.get(),player,java.util.Map.of());
            panel.show();
            var dialog=(androidx.appcompat.app.AlertDialog)org.robolectric.shadows.ShadowDialog.getLatestDialog();
            assertTrue(dialog.isShowing());
            var help=dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL);
            assertEquals("玩法与规则",help.getText().toString());
            help.performClick();
            shadowOf(Looper.getMainLooper()).idle();
            var guide=(androidx.appcompat.app.AlertDialog)org.robolectric.shadows.ShadowDialog.getLatestDialog();
            assertNotSame(dialog,guide);
            assertTrue(guide.isShowing());
            guide.dismiss();
            assertTrue(dialog.isShowing());
            assertFalse(player.pending());
            panel.close();
        } finally {
            service.destroy();
        }
    }

    @Test public void serviceOwnsMediaSessionAndReleasesTransport() {
        var service = org.robolectric.Robolectric.buildService(PlaybackService.class).create();
        try {
            TogetherPlayer player=PlaybackService.together();
            assertNotNull(player);
            assertFalse(player.active());
            assertFalse(player.pending());
            assertNotNull(player.getAvailableCommands());
        } finally {
            service.destroy();
        }
        assertNull(PlaybackService.together());
    }

    @Test public void voteDisplayCountsOnlineAccountsAndRespectsRadio() {
        var members=new org.json.JSONArray();
        for(int i=1;i<=6;i++) members.put(json("user_id",i,"online",i<=4,"devices",2,
                "role",i==1?"owner":i==2?"admin":"member"));
        assertEquals(3,TogetherDialog.majority(members));
        var state=json("members",members,"preset","radio");
        assertTrue(TogetherDialog.canVote(state,1));
        assertTrue(TogetherDialog.canVote(state,2));
        assertFalse(TogetherDialog.canVote(state,3));
        assertTrue(TogetherDialog.canVote(json("members",members,"preset","host"),3));
    }

    @Test public void filtersClockAndTracksPause() {
        TogetherClock clock = new TogetherClock();
        clock.sample(0,10020,40);
        clock.sample(100,10119,140);
        clock.sample(200,10220,240);
        clock.sample(300,11900,2850);
        assertEquals(10000,clock.offset);
        JSONObject s=json("position_ms",500,"updated_at_ms",10000,"playing",true,
                "playback_rate",1,"current",json("duration_ms",10000000));
        assertEquals(7200500,clock.target(s,7200000));
        JSONObject waiting=json("position_ms",0,"updated_at_ms",11500,"start_at_ms",11500,
                "playing",false,"current",json("duration_ms",60000));
        assertEquals(900,clock.startDelay(waiting,600));
        assertEquals(0,clock.target(waiting,1499));
        assertEquals(0,clock.startDelay(waiting,1500));
        assertEquals(50,clock.target(waiting,1550));
        assertEquals(1f,TogetherClock.factor(70,true),.001f);
        assertEquals(1f,TogetherClock.factor(-240,false),.001f);
        assertTrue(TogetherClock.factor(-240,true)<1);
        assertTrue(TogetherClock.factor(400,true)>1);
    }

    @Test public void commandsAreVersioned() {
        JSONObject state=json("room_id","123","revision",12,"queue_revision",3,"playback_id","a");
        JSONObject message=TogetherWire.command(state,"SEEK","position_ms",63000L);
        assertEquals(12,message.optInt("revision"));
        assertEquals(3,message.optInt("queue_revision"));
        assertEquals(63000,message.optInt("position_ms"));
        assertEquals("a",message.optString("playback_id"));
        assertFalse(message.has("access_token"));
    }

    @Test public void inboxCountsOnlyAvailableNewPeerMessagesAcrossSnapshots() throws Exception {
        TogetherInbox inbox = new TogetherInbox();
        var events = new org.json.JSONArray().put(json("id", "a", "kind", "CHAT", "user_id", 2, "text", "old"));
        var state = json("room_id", "one", "events", events);
        inbox.update(state, 1, true);
        assertEquals(0, inbox.count());
        events.put(json("id", "b", "kind", "CHAT", "user_id", 2, "text", "hi"));
        events.put(json("id", "c", "kind", "CHAT", "user_id", 1, "text", "mine"));
        events.put(json("id", "d", "kind", "EMOJI", "user_id", 3, "name", "Lin", "text", "🎶"));
        events.put(json("id", "e", "kind", "REQUEST", "user_id", 2));
        inbox.update(state, 1, true);
        inbox.update(new JSONObject(state.toString()), 1, true);
        assertEquals(2, inbox.count());
        assertEquals("Lin：🎶", inbox.latest);
        events.remove(3);
        inbox.update(state, 1, true);
        assertEquals(1, inbox.count());
        assertEquals("我：mine", inbox.latest);
        inbox.read();
        inbox.update(state, 1, true);
        assertEquals(0, inbox.count());
        events.put(json("id", "f", "kind", "CHAT", "user_id", 2, "text", "hi"));
        inbox.update(state, 1, true);
        assertEquals(1, inbox.count());
        inbox.update(state, 1, false);
        assertEquals("", inbox.latest);
        assertEquals(0, inbox.count());
        inbox.update(state, 1, true);
        assertEquals(0, inbox.count());
        inbox.update(json("room_id", "two", "events", events), 1, true);
        assertEquals(0, inbox.count());
        inbox.update(null, 1, true);
        assertEquals("", inbox.latest);
    }

    @Test public void playlistAndTelegramChatKeepPinnedFooterAndJumpToLatest() {
        var app = org.robolectric.RuntimeEnvironment.getApplication();
        shadowOf(app).declareComponentUnbindable(new android.content.ComponentName(app, PlaybackService.class));
        var service = org.robolectric.Robolectric.buildService(PlaybackService.class).create();
        try (var host = org.robolectric.Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = host.get();
            activity.ui = new NativeViews(activity, new ThemeColors(activity, "#3c6cb4"), () -> false);

            TogetherPlayer player = PlaybackService.together();
            player.uid = 1L;
            player.wire = new TogetherWire(null, (r, l) -> { throw new AssertionError("unexpected socket"); }, player);
            player.wire.status = "已连接";

            java.util.Map<Long, MusicCatalog.Song> catalog = new java.util.HashMap<>();
            var queue = new org.json.JSONArray();
            for (int i = 1; i <= 40; i++) {
                catalog.put((long) i, new MusicCatalog.Song(i, "Song " + i, java.util.List.of("Artist " + i),
                        "Album", "", "", 210_000L, false, false, 0));
                queue.put(json("entry_id", "e" + i, "song_id", i, "duration_ms", 210_000L,
                        "user_id", 1, "name", "Alice"));
            }
            var events = new org.json.JSONArray();
            events.put(json("id", "ev0", "at_ms", 1000, "kind", "JOINED", "user_id", 1, "name", "Alice", "text", ""));
            for (int i = 1; i <= 24; i++) {
                events.put(json("id", "ev" + i, "at_ms", 1000 + i * 1000L, "kind", "CHAT",
                        "user_id", i % 2 == 0 ? 1 : 2, "name", i % 2 == 0 ? "Alice" : "Bob", "text", "Msg " + i));
            }
            var members = new org.json.JSONArray()
                    .put(json("user_id", 1, "name", "Alice", "avatar", "", "role", "owner", "online", true, "devices", 1))
                    .put(json("user_id", 2, "name", "Bob", "avatar", "", "role", "member", "online", true, "devices", 1));

            player.state = json("room_id", "0123456789abcdef0123", "owner_id", 1, "created_at_ms", 500,
                    "capacity", 10, "seq", 1, "revision", 1, "queue_revision", 1, "preset", "host",
                    "rights", new org.json.JSONArray().put("add"), "chat", true, "mode", "loop",
                    "song_id", 1, "playback_id", "p1", "playing", true, "playback_rate", 1,
                    "position_ms", 0, "updated_at_ms", 500, "members", members, "queue", queue,
                    "current", queue.optJSONObject(0), "next", queue.optJSONObject(1),
                    "history", new org.json.JSONArray(), "votes", new org.json.JSONArray(), "events", events);

            var panel = new TogetherDialog(activity, player, catalog);
            panel.show();
            shadowOf(Looper.getMainLooper()).idle();

            // 40 queued tracks live inside the dedicated playlist RecyclerView
            assertEquals(40, panel.queueList.getAdapter().getItemCount());
            assertEquals(android.text.TextUtils.TruncateAt.MARQUEE, panel.nowAccess.getEllipsize());
            assertTrue(panel.nowAccess.isSelected());
            assertEquals(android.text.TextUtils.TruncateAt.MARQUEE, panel.nowSub.getEllipsize());
            assertTrue(panel.nowSub.isSelected());
            CharSequence subtitle = panel.nowSub.getText();
            assertTrue(subtitle.toString().contains("Alice 点播 · 下一首 Song 2"));
            player.changed();
            assertSame(subtitle, panel.nowSub.getText());

            // Switch to Telegram-style chat tab
            panel.selectSection(2);
            panel.chatList.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY));
            panel.chatList.layout(0, 0, 1080, 600);
            shadowOf(Looper.getMainLooper()).idle();

            assertEquals(25, panel.chatList.getAdapter().getItemCount());
            // View types: 0 = centered system pill, 1 = peer left bubble, 2 = self right bubble
            assertEquals(0, panel.chatList.getAdapter().getItemViewType(0));
            assertEquals(1, panel.chatList.getAdapter().getItemViewType(1));
            assertEquals(2, panel.chatList.getAdapter().getItemViewType(2));

            // Typing draft is preserved across incoming room STATE refreshes
            panel.chatInput.requestFocus();
            panel.chatInput.setText("草稿不丢失");
            panel.setTyping(true);
            assertFalse(panel.nowAccess.isShown());
            assertTrue(panel.chatInput.isShown());
            assertTrue(panel.chatList.isShown());
            android.view.View decor = panel.chatInput.getRootView();
            int width = activity.ui.dp(340), height = activity.ui.dp(300);
            decor.measure(android.view.View.MeasureSpec.makeMeasureSpec(width, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(height, android.view.View.MeasureSpec.AT_MOST));
            decor.layout(0, 0, width, decor.getMeasuredHeight());
            assertTrue(panel.chatList.getHeight() >= activity.ui.dp(80));
            android.graphics.Rect input = new android.graphics.Rect();
            panel.chatInput.getDrawingRect(input);
            ((android.view.ViewGroup) decor).offsetDescendantRectToMyCoords(panel.chatInput, input);
            assertTrue(input.top > 0 && input.bottom <= height);
            player.changed();
            assertEquals("草稿不丢失", panel.chatInput.getText().toString());
            panel.setTyping(false);
            assertTrue(panel.nowAccess.isShown());

            // Scroll up to top -> floating "↓ 最新消息" button appears; new peer message updates unread count
            panel.chatList.scrollToPosition(0);
            panel.chatList.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY));
            panel.chatList.layout(0, 0, 1080, 600);
            events.put(json("id", "ev25", "at_ms", 30_000L, "kind", "CHAT",
                    "user_id", 2, "name", "Bob", "text", "New incoming!"));
            player.changed();
            assertEquals(android.view.View.VISIBLE, panel.jumpLatest.getVisibility());
            assertTrue(panel.jumpLatest.getText().toString().contains("1 条新消息"));
            assertEquals(1, player.inbox.count());

            // Tap floating button -> jumps to latest and hides itself
            panel.jumpLatest.performClick();
            assertEquals(android.view.View.GONE, panel.jumpLatest.getVisibility());

            panel.close();
            shadowOf(Looper.getMainLooper()).idle();
            player.readChat();
            int[] observed = {0};
            player.previewListener = () -> observed[0] = player.inbox.count();
            events.put(json("id", "ev26", "kind", "CHAT", "user_id", 2, "name", "Bob", "text", "Hi"));
            player.changed();
            assertEquals(1, observed[0]);
            var reopened = new TogetherDialog(activity, player, catalog);
            reopened.show();
            assertEquals(1, player.inbox.count());
            reopened.selectSection(2);
            shadowOf(Looper.getMainLooper()).idle();
            // Robolectric does not give a newly opened dialog window focus automatically.
            var list = reopened.chatList;
            var root = list.getRootView();
            Object info = org.robolectric.util.ReflectionHelpers.getField(list, "mAttachInfo");
            org.robolectric.util.ReflectionHelpers.setField(info, "mHasWindowFocus", false);
            list.measure(android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY));
            list.layout(0, 0, 1080, 600);
            root.getViewTreeObserver().dispatchOnPreDraw();
            assertEquals(1, observed[0]);
            org.robolectric.util.ReflectionHelpers.setField(info, "mHasWindowFocus", true);
            root.getViewTreeObserver().dispatchOnPreDraw();
            assertTrue("focus", list.hasWindowFocus());
            assertTrue("shown", list.isShown());
            assertFalse("pending", list.hasPendingAdapterUpdates());
            assertFalse("scrolled up", list.canScrollVertically(1));
            assertEquals(0, observed[0]);
            reopened.close();
        } finally {
            service.destroy();
        }
    }

    @Test public void progressBarsAndSeekBarMatchSelectedThemeColor() throws Exception {
        var activity = org.robolectric.Robolectric.buildActivity(MainActivity.class).get();
        activity.setTheme(R.style.MusicCloudTheme);
        int defaultGreenPrimary = activity.getColor(R.color.music_primary);
        int defaultGreenTrack = activity.getColor(R.color.music_secondary_container);

        ThemeColors blueTheme = new ThemeColors(activity, "#3c6cb4");
        NativeViews ui = new NativeViews(activity, blueTheme, () -> false);
        int expectedPrimary = blueTheme.color(R.color.music_primary);
        assertNotEquals(defaultGreenPrimary, expectedPrimary);

        var linear = ui.linearProgress();
        assertEquals(expectedPrimary, linear.getIndicatorColor()[0]);
        assertEquals(androidx.core.graphics.ColorUtils.setAlphaComponent(expectedPrimary, 56), linear.getTrackColor());
        assertNotEquals(defaultGreenTrack, linear.getTrackColor());

        var circular = ui.circularProgress();
        assertEquals(expectedPrimary, circular.getIndicatorColor()[0]);

        activity.getSharedPreferences("native_preferences", android.content.Context.MODE_PRIVATE)
                .edit().putString("theme", "#3c6cb4").apply();
        assertEquals(expectedPrimary, ThemeColors.current(activity).color(R.color.music_primary));

        var radio = new com.google.android.material.radiobutton.MaterialRadioButton(activity);
        ui.styleCompound(radio);
        assertEquals(expectedPrimary, radio.getButtonTintList().getColorForState(
                new int[]{android.R.attr.state_checked}, 0));

        var field = ui.field("搜索", android.text.InputType.TYPE_CLASS_TEXT, "abc");
        assertEquals(androidx.core.graphics.ColorUtils.setAlphaComponent(expectedPrimary, 72),
                field.getEditText().getHighlightColor());

        PlaybackScreen screen = new PlaybackScreen(ui, new CoverImages(MusicCloudApi.get(activity)), new PlaybackScreen.Actions() {
            public void open(boolean o) {} public void toggle() {} public void skip(boolean n) {}
            public void seek(long p) {} public void mode() {} public void favorite() {}
            public void menu(android.view.View a) {} public void queue() {} public void openRoomChat() {} public void retryLyrics() {}
            public void toggleTranslation() {} public void toggleVisualizer() {} public void openArtists() {}
            public void openAlbum() {} public void songDetails() {} public void songQuality() {}
        });
        var seekField = PlaybackScreen.class.getDeclaredField("seek");
        seekField.setAccessible(true);
        android.widget.SeekBar seek = (android.widget.SeekBar) seekField.get(screen);
        assertEquals(expectedPrimary, seek.getProgressTintList().getDefaultColor());
        assertEquals(expectedPrimary, seek.getThumbTintList().getDefaultColor());
        assertEquals(androidx.core.graphics.ColorUtils.setAlphaComponent(expectedPrimary, 64),
                seek.getProgressBackgroundTintList().getDefaultColor());
        assertEquals(androidx.core.graphics.ColorUtils.setAlphaComponent(expectedPrimary, 112),
                seek.getSecondaryProgressTintList().getDefaultColor());
    }

    @Test public void longThreeButtonDialogNeverClipsStackedButtons() {
        var activity = org.robolectric.Robolectric.buildActivity(MainActivity.class).get();
        activity.setTheme(R.style.MusicCloudTheme);
        NativeViews ui = new NativeViews(activity, new ThemeColors(activity, "#3c6cb4"), () -> false);

        StringBuilder longNotes = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            longNotes.append("• 第 ").append(i).append(" 条更新说明：长内容测试确保底部三个操作按钮完整显示不被挤压截断。\n");
        }
        var dialog = ui.dialog("发现新版本")
                .setMessage(longNotes.toString())
                .setNeutralButton(R.string.update_ignore_version, null)
                .setNegativeButton(R.string.update_skip, null)
                .setPositiveButton(R.string.update_install, null)
                .create();
        dialog.show();

        android.view.View parentPanel = dialog.findViewById(androidx.appcompat.R.id.parentPanel);
        android.view.View buttonPanel = dialog.findViewById(androidx.appcompat.R.id.buttonPanel);
        android.view.View contentPanel = dialog.findViewById(androidx.appcompat.R.id.contentPanel);
        assertNotNull(parentPanel);
        assertNotNull(buttonPanel);
        assertNotNull(contentPanel);

        // Constrain to a compact 320dp x 580dp viewport so the 3 buttons stack vertically
        int w = ui.dp(320);
        int h = ui.dp(580);
        parentPanel.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.AT_MOST));
        parentPanel.layout(0, 0, parentPanel.getMeasuredWidth(), parentPanel.getMeasuredHeight());

        var positive = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        var negative = dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE);
        var neutral = dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL);

        assertTrue(parentPanel.getMeasuredHeight() <= h);
        assertTrue(contentPanel.getBottom() <= buttonPanel.getTop());
        assertTrue(buttonPanel.getBottom() <= parentPanel.getHeight());
        // ButtonBarLayout's full height must fit inside buttonPanel (no 16dp peek clipping)
        android.view.View bar = (android.view.View) positive.getParent();
        assertTrue("Stacked button bar must not exceed buttonPanel height",
                bar.getMeasuredHeight() <= buttonPanel.getHeight());
        assertTrue(positive.getBottom() <= bar.getHeight());
        assertTrue(negative.getBottom() <= bar.getHeight());
        assertTrue(neutral.getBottom() <= bar.getHeight());
        dialog.dismiss();
    }

    private static final class Client implements TogetherWire.Sink {
        final TogetherWire wire;
        JSONObject state;
        String error="";
        int updates;
        Client(String origin, String name, long id) throws Exception {
            OkHttpClient http=new OkHttpClient();
            String access;
            try(Response r=http.newCall(new Request.Builder().url(origin+"/test-login/"+name).build()).execute()) {
                access=new JSONObject(r.body().string()).getString("access");
            }
            wire = new TogetherWire(new TogetherWire.Credentials() {
                public long userId(){ return id; }
                public String token(){ return access; }
                public void refresh(String expired){ fail("Unexpected refresh"); }
            },(req,listener)->http.newWebSocket(req.newBuilder().url(origin+"/api/ws").build(),listener),this);
        }
        @Override public void changed() {}
        @Override public void packet(JSONObject packet) {
            if(packet.has("state")) {state=packet.optJSONObject("state");updates++;}
            if(packet.has("code")) error=packet.optString("code");
        }
    }

    private static void until(BooleanSupplier done, Client a, Client b) throws Exception {
        long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
        while(!done.getAsBoolean()) {
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals("",a.error+b.error);
            assertTrue("Timed out waiting for server snapshot",System.nanoTime()<limit);
            Thread.sleep(15);
        }
    }

    @Test public void webAndTwoJavaClients() throws Exception {
        String origin=System.getenv("TOGETHER_TEST_ORIGIN");
        assumeTrue(origin!=null);
        assertTrue(origin.matches("http://127[.]0[.]0[.]1:[0-9]+"));
        String[] invite=System.getenv("TOGETHER_TEST_INVITE").split("[.]");
        Client a=new Client(origin,"alice",7), b=new Client(origin,"bob",8);
        try {
            JSONObject join=json("type","JOIN","room_id",invite[0],"invite",invite[1]);
            a.wire.start(join);
            b.wire.start(join);
            until(()->a.state!=null && b.state!=null && a.state.optJSONArray("members").length()==3
                    && b.state.optJSONArray("members").length()==3,a,b);
            a.wire.send(TogetherWire.command(a.state,"NEXT"));
            until(()->b.state.optInt("song_id")==2 && a.state.optInt("song_id")==2,a,b);
            assertFalse(a.state.optBoolean("playing"));
            assertTrue(a.state.optLong("start_at_ms") > 0);
            assertEquals(a.state.optLong("start_at_ms"), b.state.optLong("start_at_ms"));
            until(()->a.state.optBoolean("playing") && b.state.optBoolean("playing"),a,b);
            b.wire.send(TogetherWire.command(b.state,"PAUSE"));
            until(()->!a.state.optBoolean("playing") && !b.state.optBoolean("playing"),a,b);
            b.wire.send(TogetherWire.command(b.state,"SEEK","position_ms",18400));
            until(()->a.state.optInt("position_ms")==18400,a,b);
            int before=b.updates;
            b.wire.networkChanged();
            until(()->b.wire.ready && b.updates>before && b.state.optInt("position_ms")==18400,a,b);
            assertEquals(3,b.state.optJSONArray("members").length());
            a.wire.send(TogetherWire.command(a.state,"CHAT","text","JVM_OK"));
            until(()->a.state.optBoolean("playing") && b.state.optBoolean("playing"),a,b);
            assertEquals(a.state.optString("playback_id"),b.state.optString("playback_id"));
        } finally { a.wire.stop(); b.wire.stop(); }
    }
}

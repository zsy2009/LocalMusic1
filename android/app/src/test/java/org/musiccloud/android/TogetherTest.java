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

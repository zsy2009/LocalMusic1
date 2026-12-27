package org.musiccloud.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.appcompat.app.AlertDialog;
import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import static org.musiccloud.android.MusicCloudApi.json;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

@OptIn(markerClass = UnstableApi.class)
final class TogetherDialog {
    private static final String[] PRESETS = {"host","shared","radio"};
    private static final String[] PRESET_NAMES = {"房主控制","共同听歌","私人电台"};
    private static final String[] MODES = {"loop","order","shuffle","one","turn"};
    private static final String[] MODE_NAMES = {"列表循环","顺序播放","随机播放","单曲循环","轮流点歌"};
    private static final String[] RIGHTS = {"add","pause","skip","seek","manage"};
    private static final String[] LABELS = {"点歌","播放和暂停","切歌","拖动进度","管理队列"};
    private final MainActivity activity;
    private final NativeViews ui;
    private final TogetherPlayer room;
    private final Map<Long, MusicCatalog.Song> songs;
    private final SharedPreferences prefs;
    private final Runnable update = this::render;
    private final LinearLayout fields;
    private final AlertDialog dialog;
    private int section, preset;
    private boolean inherit;

    TogetherDialog(MainActivity activity, TogetherPlayer room, Map<Long, MusicCatalog.Song> songs) {
        this.activity = activity;
        this.ui = activity.ui;
        this.room = room;
        this.songs = songs;
        prefs = activity.getSharedPreferences("native_preferences",Context.MODE_PRIVATE);
        fields = ui.form();
        dialog = ui.dialog("一起听").setView(ui.scroll(fields)).setNegativeButton("收起",null).create();
        dialog.setOnDismissListener(d -> { if (room.listener == update) room.listener = null; });
    }

    void show() { room.listener = update; render(); dialog.show(); }
    void close() { dialog.dismiss(); }
    private void label(String s) { ui.add(fields,ui.text(s,14,R.color.music_on_variant),8); }
    private void action(String title, Runnable click) { ui.add(fields,ui.textButton(title,click),6); }
    private void check(String title, boolean value, Consumer<Boolean> callback) {
        CheckBox box = new CheckBox(activity);
        box.setText(title);
        box.setChecked(value);
        box.setOnCheckedChangeListener((v,on) -> callback.accept(on));
        ui.add(fields,box,4);
    }
    private void choose(String title, String[] labels, IntConsumer select) {
        ui.dialog(title).setItems(labels,(d,i)->select.accept(i)).setNegativeButton("取消",null).show();
    }
    private void confirm(String text, Runnable action) {
        ui.dialog(text).setPositiveButton("确认",(d,i)->action.run()).setNegativeButton("取消",null).show();
    }
    private void input(String title, Consumer<String> callback) {
        LinearLayout container = ui.form();
        EditText text = new EditText(activity);
        text.setMaxLines(4);
        container.addView(text);
        ui.formDialog(title,container,"确定", d -> {
            String content = text.getText().toString().trim();
            if (!content.isEmpty()) { d.dismiss(); callback.accept(content); }
        });
    }
    private String song(JSONObject item) {
        if (item == null) return "—";
        MusicCatalog.Song song = songs.get(item.optLong("song_id"));
        return song == null ? "歌曲 #" + item.optLong("song_id") : song.title();
    }

    private void render() {
        if (room.wire == null || activity.isDestroyed()) { close(); return; }
        fields.removeAllViews();
        JSONObject s = room.state;
        if (s == null) {
            if (room.pending()) {
                label(room.wire.status);
                action("取消连接",room::leave);
            } else {
                action(PRESET_NAMES[preset],()->choose("选择房间模式",PRESET_NAMES,i->{preset=i;render();}));
                check("导入个人播放队列（最多 200 首）",inherit,v->inherit=v);
                ui.add(fields,ui.button("创建房间",()->room.create(inherit,PRESETS[preset])),6);
                action("加入房间",()->input("粘贴私密邀请链接",room::join));
                action("恢复当前账号的房间",()->room.wire.start(json("type","RECOVER")));
            }
            return;
        }
        boolean owner = s.optLong("owner_id") == room.uid;
        JSONObject current=s.optJSONObject("current");
        JSONArray members=s.optJSONArray("members");
        long seconds = Math.max(0,SystemClock.elapsedRealtime()+room.wire.clock.offset-s.optLong("created_at_ms"))/1000;
        label(room.wire.status + " · " + members.length() + "/" + s.optInt("capacity") + " 人 · " + seconds/60 + " 分钟");
        ui.add(fields,ui.title(current == null ? "等待点歌" : song(current)+" · "+current.optString("name")+" 点播",16),8);
        label("下一首  "+song(s.optJSONObject("next")));
        LinearLayout tabs=ui.row();
        String[] titles={"队列","成员","聊天","设置"};
        for(int i=0;i<titles.length;i++) {
            int page=i;
            var b=ui.toggleButton(titles[i],()->{section=page;render();});
            b.setChecked(i==section);
            b.setPadding(0,0,0,0);
            b.setMinWidth(0);
            tabs.addView(b,new LinearLayout.LayoutParams(0,-2,1));
        }
        ui.add(fields,tabs,10);
        switch (section) {
            case 0 -> queue(s);
            case 1 -> members(members,owner);
            case 2 -> chat(s,owner);
            case 3 -> settings(s,owner);
        }
        action(room.away ? "重新同步" : "暂时离开",()->room.localPause(!room.away));
        if(owner) action("复制邀请链接",()->room.command("INVITE"));
        action("退出房间",()->confirm("退出并恢复个人播放？",room::leave));
        if(owner) action("解散房间",()->confirm("为所有成员解散房间？",()->room.command("CLOSE")));
    }

    private void queue(JSONObject s) {
        if (room.can("add")) action("到曲库点歌",()->{close();activity.open(false);});
        action("投票切歌 · "+s.optJSONArray("votes").length()+" 票",()->room.command("VOTE"));
        JSONArray queue=s.optJSONArray("queue");
        for(int i=0;i<queue.length();i++) {
            JSONObject entry=queue.optJSONObject(i);
            String id=entry.optString("entry_id");
            int index=i;
            action((i+1)+". "+song(entry)+" · "+entry.optString("name"),()-> {
                long revision=s.optLong("queue_revision");
                choose(song(entry),new String[]{"立即播放","上移","下移","移除"},n->{
                    if (!room.active() || revision!=room.state.optLong("queue_revision")) {
                        activity.notify("队列已变化，请重试"); return;
                    }
                    if (n==0) room.command("SELECT","entry_id",id);
                    else if(n==3) room.command("REMOVE","entry_id",id);
                    else room.command("MOVE","entry_id",id,"index",Math.max(0,Math.min(queue.length()-1,index+(n==1?-1:1))));
                });
            });
        }
        if (room.can("manage")) action("清空队列",()->confirm("清空所有点歌？",()->room.command("CLEAR")));
        JSONArray history=s.optJSONArray("history");
        if (history.length()>0) label("播放历史");
        for(int i=history.length()-1;i>=0;i--) label(song(history.optJSONObject(i)));
    }

    private void members(JSONArray members, boolean owner) {
        boolean admin=false;
        for (int i=0;i<members.length();i++) {
            JSONObject m=members.optJSONObject(i);
            if (m.optLong("user_id")==room.uid) admin="admin".equals(m.optString("role"));
        }
        for(int i=0;i<members.length();i++) {
            JSONObject m=members.optJSONObject(i);
            long uid=m.optLong("user_id");
            String role=m.optString("role"), name=m.optString("name");
            LinearLayout line=ui.row();
            ImageView avatar=ui.cover(18);
            line.addView(avatar,new LinearLayout.LayoutParams(ui.dp(36),ui.dp(36)));
            activity.covers.show(avatar,m.optString("avatar"),R.drawable.ic_person);
            TextView member=ui.text("  "+name+" · "+(role.equals("owner")?"房主":role.equals("admin")?"管理":"成员")
                    +(m.optBoolean("online")?" · 在线":" · 离线"),14,R.color.music_on_surface);
            line.addView(member,new LinearLayout.LayoutParams(0,-2,1));
            if (uid!=room.uid && (owner || (admin && role.equals("member")))) {
                line.addView(ui.textButton("管理",()->choose(name,owner?new String[]{"移出房间","转让房主",
                        role.equals("admin")?"撤销管理员":"设为管理员"}:new String[]{"移出房间"},n->{
                    if (n==0) confirm("移出成员并撤销旧邀请？",()->room.command("KICK","user_id",uid));
                    if (n==1) confirm("转让房主？",()->room.command("TRANSFER","user_id",uid));
                    if (n==2) room.command("ADMIN","user_id",uid,"enabled",!role.equals("admin"));
                })));
            }
            ui.add(fields,line,8);
        }
    }

    private void chat(JSONObject s, boolean owner) {
        check("显示房间消息",prefs.getBoolean("together_messages",true),enabled->{
            prefs.edit().putBoolean("together_messages",enabled).apply(); render();
        });
        if(s.optBoolean("chat")) {
            action("发送消息",()->input("房间消息",text->room.command("CHAT","text",text)));
            String[] emoji={"👏","❤️","🎧","✨","👍"};
            action("即时表情",()->choose("选择表情",emoji,i->room.command("EMOJI","text",emoji[i])));
        }
        if(!prefs.getBoolean("together_messages",true)) return;
        JSONArray events=s.optJSONArray("events");
        for(int i=events.length()-1;i>=0;i--) {
            JSONObject e=events.optJSONObject(i);
            String kind=e.optString("kind");
            String content=e.optString("name")+" · "+switch(kind) {
                case "JOINED" -> "加入房间";
                case "LEFT" -> "离开房间";
                case "OWNER" -> "成为房主";
                case "REQUEST" -> "点播了 "+song(json("song_id",e.optLong("text")));
                default -> e.optString("text");
            };
            if ((owner || room.uid==e.optLong("user_id")) && (kind.equals("CHAT")||kind.equals("EMOJI")))
                action(content,()->confirm("删除消息？",()->room.command("DELETE_MESSAGE","id",e.optString("id"))));
            else label(content);
        }
    }

    private void settings(JSONObject s, boolean owner) {
        check("动态变速校准",prefs.getBoolean("together_dynamic",true),
                v->prefs.edit().putBoolean("together_dynamic",v).apply());
        if(room.can("manage")) action("播放模式",()->choose("播放模式",MODE_NAMES,i->room.command("MODE","mode",MODES[i])));
        if (!owner) return;
        action("成员权限预设",()->choose("房间模式",PRESET_NAMES,i->room.command("SETTINGS","preset",PRESETS[i])));
        JSONArray old=s.optJSONArray("rights");
        for(int i=0;i<RIGHTS.length;i++) {
            String key=RIGHTS[i];
            boolean allowed=false;
            for(int j=0;j<old.length();j++) if(key.equals(old.optString(j))) allowed=true;
            check(LABELS[i],allowed,on->{
                JSONArray next=new JSONArray();
                for(int j=0;j<old.length();j++) if(!key.equals(old.optString(j))) next.put(old.optString(j));
                if(on) next.put(key);
                room.command("SETTINGS","rights",next);
            });
        }
        check("允许聊天",s.optBoolean("chat"),on->room.command("SETTINGS","chat",on,"rights",old));
        action("撤销旧邀请并复制新链接",()->room.command("ROTATE_INVITE"));
    }
}

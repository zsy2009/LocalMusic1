package org.musiccloud.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.text.InputType;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.appcompat.app.AlertDialog;
import androidx.media3.common.util.UnstableApi;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

import static org.musiccloud.android.MusicCloudApi.json;

@OptIn(markerClass = UnstableApi.class)
final class TogetherDialog {
    private static final String[] PRESETS = {"host","shared","radio"};
    private static final String[] PRESET_NAMES = {"房主控制","共同听歌","私人电台"};
    private static final String[] HINTS = {
        "成员可以点歌，房主和管理员控制播放与队列。",
        "成员都能点歌、暂停、拖动进度、切歌和整理队列。",
        "成员只能收听，不能点歌、控制播放或投票切歌。"
    };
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
        dialog = ui.dialog("一起听").setView(ui.scroll(fields))
                .setNeutralButton("玩法与规则",null).setNegativeButton("收起",null).create();
        dialog.setOnDismissListener(d -> { if (room.listener == update) room.listener = null; });
    }

    void show() {
        room.listener = update;
        render();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> guide());
    }
    void close() { dialog.dismiss(); }
    private void guide() {
        LinearLayout content = ui.form();
        String[][] sections = {
            {"邀请朋友", "登录后选好歌曲和房间模式，点「创建并进入」。房主点「复制邀请链接」私发给朋友。收到链接后，打开「一起听 → 加入房间」，粘贴完整链接。"},
            {"谁能控制播放？", "房主控制 · " + HINTS[0] + "\n共同听歌 · " + HINTS[1] + "\n私人电台 · " + HINTS[2]},
            {"权限和管理", "房主在「设置」调整成员权限，在「成员」任命管理员或转让房主。管理员可移出普通成员。只有房主能解散房间。"},
            {"点歌和投票", "在曲库打开歌曲的更多菜单。「点歌」排到队尾，「下一首」插播，「立即播放」让全房切歌。每个在线账号一票，过半就切歌，例如 4 人在线需要 3 票。"},
            {"只想自己停一下？", "点「暂时离开」，回来点「重新同步」。音量和音质只影响自己。有控制权限时，暂停或拖动进度会影响全房。"},
            {"私密邀请", "每房最多 10 个账号。邀请自生成起 24 小时内有效，请勿公开转发。房主可在设置更换链接，移出成员也会使旧链接失效。"},
            {"聊天礼仪", "尊重他人，不刷屏，不发隐私或账号凭据。每条最多 240 字，文字和表情合计每 5 秒最多 4 条。仅保留最近 40 条消息和动态，解散即清空。"},
            {"离开和重连", "一个账号可用多台设备加入同一房间。退出只影响本机并恢复个人播放。全部设备断线后，成员保留 30 秒，房主保留 60 秒，超时优先由在线管理员接任。服务重启会结束房间。"}
        };
        for (String[] section : sections) {
            ui.add(content,ui.title(section[0],16),14);
            TextView body=ui.text(section[1],14,R.color.music_on_variant);
            body.setLineSpacing(ui.dp(3),1);
            ui.add(content,body,5);
        }
        ui.dialog("玩法与规则").setView(ui.scroll(content)).setPositiveButton("返回一起听",null).show();
    }

    private LinearLayout summary(String title, String body) {
        LinearLayout card = ui.column();
        card.setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12));
        card.setBackground(ui.surface(R.color.music_surface_low,18));
        ui.add(card,ui.title(title,16),0);
        ui.add(card,ui.text(body,14,R.color.music_on_variant),6);
        ui.add(fields,card,6);
        return card;
    }

    private void label(String s) { ui.add(fields,ui.text(s,14,R.color.music_on_variant),8); }
    private void action(String title, Runnable click) { ui.add(fields,ui.textButton(title,click),6); }
    private void check(String title, boolean value, Consumer<Boolean> callback) {
        CheckBox box = new CheckBox(activity);
        box.setText(title);
        box.setTextColor(ui.color(R.color.music_on_surface));
        box.setButtonTintList(ui.selectionColors());
        box.setMinHeight(ui.dp(44));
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
        boolean joining = title.equals("加入房间");
        var field=ui.field(joining ? "粘贴完整邀请链接或邀请码" : "说点什么…",
                joining ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI : NativeViews.MULTILINE,"");
        field.setHelperText(joining ? "邀请自生成起 24 小时有效，仅分享给受邀者。" : "最多 240 字，每 5 秒最多 4 条，含表情。");
        ui.add(container,field,4);
        ui.formDialog(title,container,joining ? "加入" : "发送", d -> {
            String content = NativeViews.value(field).trim();
            if (content.isEmpty()) { field.setError(joining ? "请粘贴邀请链接" : "请输入消息"); return; }
            if (!joining && content.codePointCount(0,content.length())>240) {
                field.setError("消息超过 240 字"); return;
            }
            d.dismiss();
            callback.accept(content);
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
                label(BuildConfig.VERSION_NAME + BuildConfig.RELEASE_SUFFIX + "  ·  私密房间  ·  最多 10 人");
                var card=summary("创建房间", "沿用当前歌曲和进度，也可以先建空房再点歌。");
                ui.add(card,ui.textButton("模式 · "+PRESET_NAMES[preset],()->choose("选择房间模式",PRESET_NAMES,
                        i->{preset=i;render();})),9);
                ui.add(card,ui.text(HINTS[preset],13,R.color.music_on_variant),4);
                check("导入个人播放队列（最多 200 首）",inherit,v->inherit=v);
                ui.add(fields,ui.button("创建并进入",()->room.create(inherit,PRESETS[preset])),6);
                label("进房后点「复制邀请链接」，私发给朋友。");
                ui.add(fields,ui.title("有朋友邀请你？",16),18);
                action("加入房间",()->input("加入房间",room::join));
                action("恢复当前账号的房间",()->room.wire.start(json("type","RECOVER")));
            }
            return;
        }
        boolean owner = s.optLong("owner_id") == room.uid;
        JSONObject current=s.optJSONObject("current");
        JSONArray members=s.optJSONArray("members");
        long seconds = Math.max(0,SystemClock.elapsedRealtime()+room.wire.clock.offset-s.optLong("created_at_ms"))/1000;
        label(room.wire.status + " · " + members.length() + "/" + s.optInt("capacity") + " 人 · " + seconds/60 + " 分钟");
        String role = "成员";
        for (int i=0;i<members.length();i++) {
            JSONObject m=members.optJSONObject(i);
            if (m.optLong("user_id")==room.uid && "admin".equals(m.optString("role"))) role="管理员";
        }
        if (owner) role="房主";
        int mode = Math.max(0,java.util.Arrays.asList(PRESETS).indexOf(s.optString("preset")));
        var card=summary(current == null ? "等待点歌" : song(current),
                current == null ? "点歌后会在这里显示" : current.optString("name")+" 点播 · 下一首 "+song(s.optJSONObject("next")));
        ArrayList<String> rights=new ArrayList<>();
        for(int i=0;i<RIGHTS.length;i++) if(room.can(RIGHTS[i])) rights.add(LABELS[i]);
        String access="成员".equals(role) ? (rights.isEmpty() ? "仅收听" : "可"+String.join("、",rights)) : "可控制全房播放";
        ui.add(card,ui.text(PRESET_NAMES[mode]+" · "+role+" · "+access,13,R.color.music_primary),7);
        if (owner) ui.add(fields,ui.button("复制邀请链接",()->room.command("INVITE")),8);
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
        if(owner && section==3) label("更换邀请链接后，请把新的链接发给受邀者。");
        action("退出房间",()->confirm("退出并恢复个人播放？",room::leave));
        if(owner) action("解散房间",()->confirm("为所有成员解散房间？",()->room.command("CLOSE")));
    }

    static int majority(JSONArray members) {
        int online=0;
        for(int i=0;i<members.length();i++) if(members.optJSONObject(i).optBoolean("online")) online++;
        return online/2+1;
    }

    static boolean canVote(JSONObject s, long uid) {
        JSONArray members=s.optJSONArray("members");
        for(int i=0;i<members.length();i++) {
            JSONObject m=members.optJSONObject(i);
            if(m.optLong("user_id")==uid) return !"radio".equals(s.optString("preset"))
                    || !"member".equals(m.optString("role"));
        }
        return false;
    }

    private void queue(JSONObject s) {
        if (room.can("add")) action("到曲库点歌",()->{close();activity.open(false);});
        if (s.optJSONObject("current")!=null && canVote(s,room.uid)) {
            JSONArray votes=s.optJSONArray("votes");
            boolean voted=false;
            for(int i=0;i<votes.length();i++) if(votes.optLong(i)==room.uid) voted=true;
            String count=votes.length()+"/"+majority(s.optJSONArray("members"));
            if(voted) label("已投票 · "+count);
            else action("投票切歌 · "+count,()->room.command("VOTE"));
        }
        JSONArray queue=s.optJSONArray("queue");
        for(int i=0;i<queue.length();i++) {
            JSONObject entry=queue.optJSONObject(i);
            String id=entry.optString("entry_id");
            int index=i;
            String title=(i+1)+". "+song(entry)+" · "+entry.optString("name");
            var options=new ArrayList<String>();
            if(room.can("skip")) options.add("立即播放");
            if(room.can("manage")) {
                if(i>0) options.add("上移");
                if(i+1<queue.length()) options.add("下移");
                options.add("移除");
            }
            if(options.isEmpty()) { label(title); continue; }
            action(title,()-> {
                long revision=s.optLong("queue_revision");
                choose(song(entry),options.toArray(new String[0]),n->{
                    if (!room.active() || revision!=room.state.optLong("queue_revision")) {
                        activity.notify("队列已变化，请重试"); return;
                    }
                    switch(options.get(n)) {
                        case "立即播放" -> room.command("SELECT","entry_id",id);
                        case "移除" -> room.command("REMOVE","entry_id",id);
                        case "上移" -> room.command("MOVE","entry_id",id,"index",index-1);
                        case "下移" -> room.command("MOVE","entry_id",id,"index",index+1);
                    }
                });
            });
        }
        if (queue.length()>0 && room.can("manage")) action("清空队列",()->confirm("清空所有点歌？",()->room.command("CLEAR")));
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
        else label("房主已关闭聊天。");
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
        label("切换模式会重置下方成员权限。");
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
        action("更换邀请链接",()->confirm("原链接将立即失效，确认更换并复制新链接？",()->room.command("ROTATE_INVITE")));
    }
}

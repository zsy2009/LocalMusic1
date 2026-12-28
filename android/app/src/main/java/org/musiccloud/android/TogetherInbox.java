package org.musiccloud.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;

/** Main-thread, session-only read state. Only count messages still available in the room. */
final class TogetherInbox {
    private String room;
    private Set<String> previous = Set.of();
    private final Set<String> unread = new HashSet<>();
    String latest = "";

    int count() { return unread.size(); }
    void read() { unread.clear(); }

    void update(JSONObject state, long me, boolean visible) {
        String id = state == null || !visible ? null : state.optString("room_id");
        boolean continuing = id != null && id.equals(room);
        if (!continuing) read();
        room = id;
        latest = "";
        JSONArray events = id == null ? null : state.optJSONArray("events");
        Set<String> current = new HashSet<>();
        for (int i = 0; events != null && i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event == null) continue;
            String kind = event.optString("kind");
            if (!"CHAT".equals(kind) && !"EMOJI".equals(kind)) continue;
            String key = event.optString("id");
            if (key.isEmpty()) continue;
            current.add(key);
            boolean self = event.optLong("user_id") == me;
            if (continuing && !self && !previous.contains(key)) unread.add(key);
            String name = self ? "我" : event.optString("name", "成员");
            if (name.codePointCount(0, name.length()) > 6)
                name = name.substring(0, name.offsetByCodePoints(0, 6)) + "…";
            latest = name + "：" + event.optString("text").replace('\n', ' ').replace('\r', ' ');
        }
        unread.retainAll(current);
        previous = current;
    }
}

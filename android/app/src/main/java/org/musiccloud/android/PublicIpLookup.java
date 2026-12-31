package org.musiccloud.android;

import android.content.SharedPreferences;
import com.google.common.net.InetAddresses;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONException;
import org.json.JSONObject;

import static org.musiccloud.android.MusicCloudApi.json;
import static org.musiccloud.android.MusicCloudApi.text;

final class PublicIpLookup {
    static final long INTERVAL = TimeUnit.MINUTES.toMillis(15);
    private static final int MAX_BYTES = 16384;
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .callTimeout(4, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build();

    record Result(String v4, String v6, long time) {
        boolean empty() { return v4.isEmpty() && v6.isEmpty(); }
        String summary() {
            if (empty()) return "未查询到公网地址，点击查看详情";
            return (!v4.isEmpty() ? v4 : v6).split("\\n", 2)[0];
        }
        String details() {
            return "IPv4\n" + display(v4) + "\n\nIPv6\n" + display(v6)
                    + "\n\n查询时间  " + new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA)
                            .format(new java.util.Date(time))
                    + (empty() ? "\n请检查网络，1 分钟后可重试。" : "\n每 15 分钟可刷新一次，切换网络后可能显示上次结果。");
        }
        private String display(String value) { return value.isEmpty() ? "当前网络或查询服务未返回地址" : value; }
        long remaining(long now) {
            if (now < time) return 0;
            return Math.max(0, (empty() ? 60000 : INTERVAL) - (now - time));
        }
    }

    static Result cached(SharedPreferences prefs) {
        return new Result(prefs.getString("ip4", ""), prefs.getString("ip6", ""), prefs.getLong("ip_time", 0));
    }

    static synchronized Result current(SharedPreferences prefs, MusicCloudApi api, MusicCloudApi.Account owner) {
        Result previous = cached(prefs);
        if (previous.remaining(System.currentTimeMillis()) > 0) return previous;
        // Only anonymous requests go to external providers. Query both families independently.
        var ipv6 = CompletableFuture.supplyAsync(() -> lookup(true));
        String v4 = lookup(false);
        String v6 = ipv6.join();
        if (v4.isEmpty() && v6.isEmpty()) {
            try {
                JSONObject data = api.get(owner, "/api/get-ip-info?observed_only=true");
                String ip = text(data, "ip");
                if (data.optBoolean("observed") && InetAddresses.isInetAddress(ip)) {
                    if (ip.contains(":")) v6 = describe(ip, data);
                    else v4 = describe(ip, data);
                }
            } catch (IOException ignored) { }
        }
        long now = System.currentTimeMillis();
        prefs.edit().putString("ip4", v4).putString("ip6", v6).putLong("ip_time", now).apply();
        return new Result(v4, v6, now);
    }

    static String address(String raw, boolean ipv6) {
        String ip = raw.trim();
        if (!InetAddresses.isInetAddress(ip) || ip.contains(":") != ipv6 || ip.contains("%")) return "";
        var addr = InetAddresses.forString(ip);
        if (addr.isLoopbackAddress() || addr.isSiteLocalAddress() || addr.isLinkLocalAddress()
                || addr.isAnyLocalAddress() || addr.isMulticastAddress()) return "";
        return ip;
    }

    private static String lookup(boolean ipv6) {
        String ip = address(fetch(ipv6 ? "https://ipv6.icanhazip.com/" : "https://ipv4.icanhazip.com/"), ipv6);
        if (ip.isEmpty()) ip = address(fetch(ipv6 ? "https://api6.ipify.org/" : "https://api.ipify.org/"), ipv6);
        if (ip.isEmpty()) return "";
        JSONObject data = json();
        try {
            JSONObject payload = new JSONObject(fetch("https://uapis.cn/api/v1/network/ipinfo?ip=" + ip));
            data = payload.optJSONObject("data");
            if (data == null) data = payload;
        } catch (JSONException ignored) { }
        return describe(ip, data);
    }

    static String describe(String ip, JSONObject data) {
        String region = text(data, "region").trim();
        if (region.isEmpty()) region = (text(data, "country") + " " + text(data, "prov") + " " + text(data, "city")).trim();
        String isp = text(data, "isp").trim();
        if (isp.isEmpty()) isp = text(data, "operator").trim();
        if (isp.isEmpty()) isp = text(data, "llc").trim();
        if (isp.isEmpty()) isp = text(data, "org").trim();
        return ip + "\n归属地  " + (region.isEmpty() ? "未知" : region)
                + "\n运营商  " + (isp.isEmpty() ? "未知" : isp);
    }

    private static String fetch(String endpoint) {
        Request request = new Request.Builder().url(endpoint).header("Connection", "close")
                .header("Cache-Control", "no-cache").build();
        try (Response response = CLIENT.newCall(request).execute()) {
            var body = response.body();
            if (!response.isSuccessful() || body == null || body.contentLength() > MAX_BYTES) return "";
            var source = body.source();
            return source.request(MAX_BYTES + 1L) ? "" : source.readUtf8();
        } catch (IOException ignored) { return ""; }
    }
}

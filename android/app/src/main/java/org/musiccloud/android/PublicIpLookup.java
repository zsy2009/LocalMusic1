package org.musiccloud.android;

import com.google.common.net.InetAddresses;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;
import org.json.JSONException;
import org.json.JSONObject;

final class PublicIpLookup {
    private static final String UAPI = "https://uapis.cn/api/v1/network/myip";
    private static final String IPIFY = "https://api64.ipify.org?format=json";
    private static final int MAX_RESPONSE_BYTES = 8192;

    // These requests use the phone's connection to the IP providers.
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .protocols(Collections.singletonList(Protocol.HTTP_1_1))
            .callTimeout(3, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build();

    static String current() throws IOException {
        String value = lookup(UAPI);
        if (value == null) value = lookup(IPIFY);
        if (value == null) throw new IOException("公网 IP 暂时无法查询。");
        return value;
    }

    private static String lookup(String endpoint) {
        // Refreshes after a network switch must open a connection on the current network.
        Request request = new Request.Builder().url(endpoint)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .header("Connection", "close")
                .build();
        try (Response response = CLIENT.newCall(request).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null || body.contentLength() > MAX_RESPONSE_BYTES) return null;
            BufferedSource source = body.source();
            if (source.request(MAX_RESPONSE_BYTES + 1L)) return null;

            JSONObject payload = new JSONObject(source.readUtf8());
            JSONObject nested = payload.optJSONObject("data");
            JSONObject data = nested == null ? payload : nested;
            String ip = data.optString("ip", "").trim();
            if (!InetAddresses.isInetAddress(ip)) return null;

            String region = MusicCloudApi.text(data, "region").trim();
            return region.isEmpty() ? ip : ip + " · " + region;
        } catch (IOException | JSONException ignored) {
            return null;
        }
    }

}

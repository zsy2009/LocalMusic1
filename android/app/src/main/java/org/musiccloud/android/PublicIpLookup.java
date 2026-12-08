package org.musiccloud.android;

import android.webkit.WebResourceResponse;

import com.google.common.net.InetAddresses;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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

    // The native client follows the phone's network, independently of the WebView tunnel.
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .protocols(Collections.singletonList(Protocol.HTTP_1_1))
            .callTimeout(3, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build();

    static WebResourceResponse response() {
        byte[] body = lookup(UAPI);
        if (body == null) body = lookup(IPIFY);
        return body == null ? json(502, "Bad Gateway", new byte[0]) : json(200, "OK", body);
    }

    private static byte[] lookup(String endpoint) {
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

            JSONObject result = new JSONObject().put("ip", ip);
            if (data.opt("region") instanceof String region && !region.trim().isEmpty()) {
                result.put("region", region.trim());
            }
            return result.toString().getBytes(StandardCharsets.UTF_8);
        } catch (IOException | JSONException ignored) {
            return null;
        }
    }

    private static WebResourceResponse json(int status, String reason, byte[] body) {
        return new WebResourceResponse("application/json", "UTF-8", status, reason,
                Collections.singletonMap("Cache-Control", "no-store"), new ByteArrayInputStream(body));
    }
}

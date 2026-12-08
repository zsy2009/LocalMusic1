package org.musiccloud.android;

import android.net.Uri;

import okhttp3.HttpUrl;

final class MusicCloudEndpoint {
    static final String ORIGIN = "https://" + BuildConfig.HTTPS_HOST;

    static boolean matches(Uri uri) {
        return "https".equals(uri.getScheme()) && BuildConfig.HTTPS_HOST.equalsIgnoreCase(uri.getHost())
                && (uri.getPort() == -1 || uri.getPort() == 443) && uri.getUserInfo() == null;
    }

    static boolean matches(HttpUrl url) {
        return url.isHttps() && BuildConfig.HTTPS_HOST.equals(url.host()) && url.port() == 443
                && url.username().isEmpty() && url.password().isEmpty();
    }

    private MusicCloudEndpoint() { }
}

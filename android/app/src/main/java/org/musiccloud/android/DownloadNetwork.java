package org.musiccloud.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import static android.net.NetworkCapabilities.*;

enum DownloadNetwork {
    WIFI("仅非计费 Wi-Fi"), ASK("使用移动数据前询问"), ANY("Wi-Fi 和移动数据均可");

    final String label;
    DownloadNetwork(String label) { this.label = label; }

    static DownloadNetwork read(Context context, long owner) {
        String value = context.getSharedPreferences("song_download_network", Context.MODE_PRIVATE)
                .getString(Long.toString(owner), WIFI.name());
        try { return valueOf(value); }
        catch (IllegalArgumentException ignored) { return WIFI; }
    }

    void save(Context context, long owner) {
        context.getSharedPreferences("song_download_network", Context.MODE_PRIVATE)
                .edit().putString(Long.toString(owner), name()).apply();
        SongDownloadService.policyChanged(owner);
    }

    record Route(Network network, boolean freeWifi) {
        boolean allowed(DownloadNetwork mode, boolean granted) {
            return network != null && (freeWifi || mode == ANY || (mode == ASK && granted));
        }
    }

    static Route current(Context context) {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        Network network = manager.getActiveNetwork();
        return classify(network, manager.getNetworkCapabilities(network));
    }

    static Route classify(Network network, NetworkCapabilities caps) {
        if (network == null || caps == null || !caps.hasCapability(NET_CAPABILITY_INTERNET)
                || !caps.hasCapability(NET_CAPABILITY_VALIDATED)) return new Route(null, false);
        return new Route(network, caps.hasTransport(TRANSPORT_WIFI) && !caps.hasTransport(TRANSPORT_CELLULAR)
                && caps.hasCapability(NET_CAPABILITY_NOT_METERED));
    }
}

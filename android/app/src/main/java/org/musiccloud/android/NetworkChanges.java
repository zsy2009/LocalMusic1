package org.musiccloud.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;

/** Notifies the owner when a new default route is ready to replace the old one. */
final class NetworkChanges extends ConnectivityManager.NetworkCallback implements AutoCloseable {
    private final ConnectivityManager connectivity;
    private final Runnable onChanged;
    private Network current;
    private boolean closed;

    NetworkChanges(Context context, Handler handler, Runnable onChanged) {
        this.onChanged = onChanged;
        connectivity = context.getSystemService(ConnectivityManager.class);
        current = connectivity.getActiveNetwork();
        connectivity.registerDefaultNetworkCallback(this, handler);
    }

    @Override public void onAvailable(Network network) {
        if (closed || network.equals(current)) return;
        current = network;
        onChanged.run();
    }

    @Override public void onLost(Network network) {
        if (network.equals(current)) current = null;
    }

    @Override public void close() {
        closed = true;
        connectivity.unregisterNetworkCallback(this);
    }
}

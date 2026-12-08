package org.musiccloud.android;

import com.jcraft.jsch.ChannelDirectTCPIP;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UserInfo;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;

final class MusicCloudProxy implements Closeable {
    private static final String LOOPBACK = "127.0.0.1";
    private static final int TIMEOUT = 10_000;
    private static final int CHANNEL_TIMEOUT = 6_000;
    private final Activation.Settings settings;
    private final String relayAddress;
    private final int sshPort;
    private final ServerSocket listener;
    private final ExecutorService forwarding = Executors.newCachedThreadPool();
    private final Semaphore connectionSlots = new Semaphore(24);
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private volatile Session ssh;
    private volatile boolean channelUnavailable;
    private volatile boolean closed;
    private Exception dialError;
    private long retryAfter;
    private int dialFailures;

    static final class IdentityError extends IOException {}
    static final class AuthorizationError extends IOException {}

    static MusicCloudProxy open(Activation.Settings settings, String host, int port)
            throws IOException, JSchException {
        MusicCloudProxy proxy = new MusicCloudProxy(settings, host, port);
        try {
            proxy.probe();
            return proxy;
        } catch (IOException | JSchException error) {
            proxy.close();
            throw error;
        }
    }

    MusicCloudProxy(Activation.Settings settings, String host, int port) throws IOException {
        this.settings = settings;
        relayAddress = host;
        sshPort = port;
        listener = new ServerSocket(0, 24, InetAddress.getByName(LOOPBACK));
        forwarding.execute(this::accept);
    }

    private synchronized Session session() throws IOException, JSchException {
        if (closed) throw new IOException("The local proxy is closed");
        if (ssh != null && ssh.isConnected()) return ssh;
        if (dialError != null && retryAfter - System.nanoTime() > 0) {
            if (dialError instanceof IOException error) throw error;
            throw (JSchException) dialError;
        }
        try {
            ssh = dial();
            dialError = null;
            dialFailures = 0;
            return ssh;
        } catch (IOException | JSchException error) {
            dialError = error;
            retryAfter = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(retryDelay(dialFailures));
            dialFailures = Math.min(4, dialFailures + 1);
            throw error;
        }
    }

    static long retryDelay(int failedAttempts) {
        return 500L << Math.min(4, failedAttempts);
    }

    private Session dial() throws IOException, JSchException {
        JSch jsch = new JSch();
        PinnedHost pin = new PinnedHost(settings.fingerprint);
        jsch.setHostKeyRepository(pin);
        Session newSession = jsch.getSession(settings.username, relayAddress, sshPort);
        newSession.setPassword(settings.password);
        RelayBanner banner = new RelayBanner();
        newSession.setUserInfo(banner);
        newSession.setConfig("StrictHostKeyChecking", "yes");
        newSession.setConfig("server_host_key", "ecdsa-sha2-nistp256");
        newSession.setConfig("kex", "ecdh-sha2-nistp256,diffie-hellman-group14-sha256");
        newSession.setConfig("PreferredAuthentications", "password");
        newSession.setServerAliveInterval(12_000);
        newSession.setServerAliveCountMax(2);
        newSession.setDaemonThread(true);
        try {
            newSession.connect(TIMEOUT);
            return newSession;
        } catch (JSchException error) {
            newSession.disconnect();
            if (pin.mismatch) throw new IdentityError();
            String message = error.getMessage();
            if (!banner.homeUnavailable && message != null
                    && (message.startsWith("Auth fail") || message.startsWith("Auth cancel"))) {
                throw new AuthorizationError();
            }
            throw error;
        }
    }

    static boolean isCertificateError(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertificateException || cause instanceof CertPathValidatorException
                    || cause instanceof SSLPeerUnverifiedException) return true;
        }
        return false;
    }

    static boolean isAuthorizationError(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof AuthorizationError || cause instanceof IdentityError) return true;
        }
        return false;
    }

    int port() {
        return listener.getLocalPort();
    }

    boolean needsProbe() {
        Session current = ssh;
        return !closed && (channelUnavailable || current == null || !current.isConnected());
    }

    void ensureConnected() throws IOException, JSchException {
        session();
    }

    void probe() throws IOException, JSchException {
        ensureConnected();
        URL url = new URL("https", settings.httpsHost, "/api/android/ready");
        Proxy proxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress(LOOPBACK, port()));
        HttpsURLConnection request = (HttpsURLConnection) url.openConnection(proxy);
        request.setConnectTimeout(TIMEOUT);
        request.setReadTimeout(TIMEOUT);
        request.setInstanceFollowRedirects(false);
        request.setUseCaches(false);
        request.setRequestProperty("Connection", "close");
        try {
            if (request.getResponseCode() != 200) throw new IOException("MusicCloud HTTPS is unavailable");
            try (InputStream body = request.getInputStream()) {
                byte[] bytes = new byte[256];
                int size = 0;
                int count;
                while (size < bytes.length && (count = body.read(bytes, size, bytes.length - size)) != -1) {
                    size += count;
                }
                String reply = new String(bytes, 0, size, StandardCharsets.UTF_8);
                if (!reply.contains("\"service\":\"MusicCloud\"") || !reply.contains("\"protocol\":1")) {
                    throw new IOException("Unexpected HTTPS service");
                }
            }
        } finally {
            request.disconnect();
        }
    }

    private void accept() {
        while (!closed) {
            try {
                Socket client = listener.accept();
                if (!connectionSlots.tryAcquire()) {
                    closeSocket(client);
                    continue;
                }
                clients.add(client);
                try {
                    forwarding.execute(() -> handle(client));
                } catch (RejectedExecutionException stopped) {
                    clients.remove(client);
                    connectionSlots.release();
                    closeSocket(client);
                }
            } catch (IOException error) {
                close();
            }
        }
    }

    private void handle(Socket client) {
        ChannelDirectTCPIP channel = null;
        Future<?> sending = null;
        try (Socket socket = client) {
            socket.setSoTimeout(TIMEOUT);
            socket.setTcpNoDelay(true);
            InputStream browser = new BufferedInputStream(socket.getInputStream());
            OutputStream response = socket.getOutputStream();
            String request = readHeaders(browser);
            String[] line = request.substring(0, request.indexOf("\r\n")).split(" ");
            if (line.length != 3 || !"CONNECT".equals(line[0])
                    || !(settings.httpsHost + ":443").equalsIgnoreCase(line[1])) {
                reply(response, "403 Forbidden");
                return;
            }
            Session active;
            try {
                active = session();
                channel = (ChannelDirectTCPIP) active.openChannel("direct-tcpip");
                channel.setHost(LOOPBACK);
                channel.setPort(settings.relayPort);
                channel.setOrgIPAddress(LOOPBACK);
                channel.setOrgPort(socket.getPort());
            } catch (IOException | JSchException unavailable) {
                channelUnavailable = true;
                reply(response, "502 Bad Gateway");
                return;
            }
            try (InputStream fromHome = channel.getInputStream(); OutputStream toHome = channel.getOutputStream()) {
                long started = System.nanoTime();
                try {
                    channel.connect(CHANNEL_TIMEOUT);
                } catch (JSchException unavailable) {
                    channelUnavailable = true;
                    if (System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(CHANNEL_TIMEOUT)) {
                        retireSession(active);
                    }
                    reply(response, "502 Bad Gateway");
                    return;
                }
                channelUnavailable = false;
                socket.setSoTimeout(0);
                reply(response, "200 Connection established");
                sending = forwarding.submit(() -> {
                    try (OutputStream output = toHome) {
                        transfer(browser, output);
                    } catch (IOException ignored) {
                        closeSocket(socket);
                    }
                });
                transfer(fromHome, response);
            }
        } catch (IOException | RejectedExecutionException ignored) {
            // Closing the streams lets WebView report an interrupted request.
        } finally {
            if (channel != null) channel.disconnect();
            if (sending != null) sending.cancel(true);
            clients.remove(client);
            connectionSlots.release();
        }
    }

    private static String readHeaders(InputStream input) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int end = 0;
        for (int next; data.size() < 8192 && (next = input.read()) != -1;) {
            data.write(next);
            end = (end << 8) | next;
            if (end == 0x0d0a0d0a) return new String(data.toByteArray(), StandardCharsets.US_ASCII);
        }
        throw new IOException("Incomplete proxy request");
    }

    private static void reply(OutputStream output, String status) throws IOException {
        output.write(("HTTP/1.1 " + status + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private static void transfer(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
            output.flush();
        }
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }

    /** Retire the old network's SSH session while keeping the loopback proxy address. */
    synchronized void networkChanged() {
        dialError = null;
        dialFailures = 0;
        retireSession(ssh);
    }

    private synchronized void retireSession(Session old) {
        if (old == null || ssh != old) return;
        ssh = null;
        old.disconnect();
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try { listener.close(); } catch (IOException ignored) {}
        for (Socket client : clients) closeSocket(client);
        forwarding.shutdownNow();
        networkChanged();
    }

    private static final class PinnedHost implements HostKeyRepository {
        private final String expected;
        private boolean mismatch;

        PinnedHost(String expected) {
            this.expected = expected;
        }

        @Override
        public int check(String host, byte[] presented) {
            try {
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(presented);
                String fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(hash);
                mismatch = !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                        fingerprint.getBytes(StandardCharsets.US_ASCII));
                return mismatch ? CHANGED : OK;
            } catch (NoSuchAlgorithmException impossible) {
                return NOT_INCLUDED;
            }
        }

        @Override public void add(HostKey hostkey, UserInfo ui) {}
        @Override public void remove(String host, String type) {}
        @Override public void remove(String host, String type, byte[] key) {}
        @Override public String getKnownHostsRepositoryID() { return "MusicCloud activation"; }
        @Override public HostKey[] getHostKey() { return new HostKey[0]; }
        @Override public HostKey[] getHostKey(String host, String type) { return new HostKey[0]; }
    }

    private static final class RelayBanner implements UserInfo {
        private boolean homeUnavailable;

        @Override public String getPassphrase() { return null; }
        @Override public String getPassword() { return null; }
        @Override public boolean promptPassword(String message) { return false; }
        @Override public boolean promptPassphrase(String message) { return false; }
        @Override public boolean promptYesNo(String message) { return false; }
        @Override public void showMessage(String message) {
            if (message.trim().equals("MUSICCLOUD_HOME_UNREACHABLE")) homeUnavailable = true;
        }
    }
}

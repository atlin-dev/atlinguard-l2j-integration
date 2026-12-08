package com.atlinguard.integration;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.SocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Optional AtlinGuard account/HWID integration for L2J GameServers.
 *
 * Reports each accepted login to the AtlinGateway and, when the GameServer passes a
 * {@link Listener}, hands the HWID of that connection back to it. Nothing here blocks a game
 * thread, throws, or decides a login.
 */
public final class AtlinGuardHwid {

    /** Receives the HWID of one authenticated connection. */
    public interface Listener {

        /** True while the connection that logged in is still open and authenticated. */
        boolean alive();

        /** Called at most once, from the adapter thread, with the HWID of this connection. */
        void hwid(String hwid);
    }

    private static final Logger LOGGER = Logger.getLogger(AtlinGuardHwid.class.getName());
    private static final String CONFIG_FILE = "./config/AtlinGuard.ini";
    private static final int MAX_PENDING = 8192;
    private static final int MAX_FAILURES = 40;
    private static final int MAX_UNKNOWN_PEER = 3;
    private static final long[] BACKOFF_MS = {1000, 1000, 2000, 2000, 5000, 5000, 10000, 15000};

    private static final AtomicInteger PENDING = new AtomicInteger();
    private static final Object LOG_LOCK = new Object();

    private static volatile ScheduledThreadPoolExecutor executor;
    private static volatile URL loginEndpoint;
    private static volatile URL sessionEndpoint;
    private static volatile URL pendingEndpoint;
    private static volatile String authorization;
    private static int lastLoginStatus = 202;
    private static String lastLookup = "ok";

    private AtlinGuardHwid() {
    }

    /** Starts the adapter after the game listener is open, when the config names a token file. */
    public static synchronized void start() {

        if (executor != null) {
            return;
        }

        try {

            final Path file = Paths.get(CONFIG_FILE);
            final Properties config = new Properties();

            if (Files.isRegularFile(file)) {
                try (Reader input = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    config.load(input);
                }
            }

            final String tokenFile = config.getProperty("AccountAdapterTokenFile", "").trim();
            if (tokenFile.isEmpty()) {
                LOGGER.info("AtlinGuard: HWID history disabled (AccountAdapterTokenFile is not set).");
                return;
            }

            final String token = new String(Files.readAllBytes(Paths.get(tokenFile).toAbsolutePath()), StandardCharsets.UTF_8).trim();
            if (token.isEmpty() || (token.indexOf('\r') >= 0) || (token.indexOf('\n') >= 0)) {
                LOGGER.warning("AtlinGuard: HWID history unavailable (the token file must hold one line); login is unaffected.");
                return;
            }

            final int port = Integer.parseInt(config.getProperty("AtlinGatewayPort", "28930").trim());
            authorization = "Bearer " + token;
            loginEndpoint = new URL("http", "127.0.0.1", port, "/internal/v1/account-hwid/login");
            sessionEndpoint = new URL("http", "127.0.0.1", port, "/internal/v1/account-hwid/session");
            pendingEndpoint = new URL("http", "127.0.0.1", port, "/internal/v1/account-hwid/session/pending");

            final ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, task -> {
                final Thread thread = new Thread(task, "AtlinGuard-hwid");
                thread.setDaemon(true);
                return thread;
            });
            pool.setRemoveOnCancelPolicy(true);
            executor = pool;

            LOGGER.info("AtlinGuard: HWID history enabled.");

        } catch (Exception e) {

            executor = null;
            LOGGER.warning("AtlinGuard: HWID history unavailable (" + e.getClass().getSimpleName() + "); login is unaffected.");

        }
    }

    /** Reports a login the LoginServer has just accepted. */
    public static void authenticated(String account, SocketAddress peer) {

        final String report = report(account, peer);
        if (report == null) {
            return;
        }
        submit(() -> {
            try {
                final int status = post(loginEndpoint, report).status;
                synchronized (LOG_LOCK) {
                    if (status != lastLoginStatus) {
                        if (status == 202) {
                            LOGGER.info("AtlinGuard: login reports accepted again.");
                        } else {
                            LOGGER.warning("AtlinGuard: login report not accepted (" + (status < 0 ? "AtlinGateway unreachable" : "HTTP " + status) + ").");
                        }
                        lastLoginStatus = status;
                    }
                }
            } finally {
                PENDING.decrementAndGet();
            }
        });
    }

    /**
     * Reports a login the LoginServer has just accepted and asks for the HWID of its connection.
     * Returns at once; the listener is called later from the adapter thread, or never.
     */
    public static void authenticated(String account, SocketAddress peer, Listener listener) {

        final String report = report(account, peer);
        if ((report == null) || (listener == null)) {
            return;
        }
        submit(new Lookup(report, listener));
    }

    /** Builds the login report, or returns null when the adapter is off or the input is unusable. */
    private static String report(String account, SocketAddress peer) {

        if ((executor == null) || (account == null) || !(peer instanceof InetSocketAddress)) {
            return null;
        }

        final InetSocketAddress address = (InetSocketAddress) peer;
        if (address.getAddress() == null) {
            return null;
        }

        String host = address.getAddress().getHostAddress();
        if (host.indexOf(':') >= 0) {
            host = "[" + host + "]";
        }

        final String escaped = account.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"version\":1,\"account\":\"" + escaped + "\",\"proxyPeer\":\"" + host + ":" + address.getPort() + "\"}";
    }

    private static void submit(Runnable task) {

        final ScheduledThreadPoolExecutor pool = executor;
        if (pool == null) {
            return;
        }
        if (PENDING.incrementAndGet() > MAX_PENDING) {
            PENDING.decrementAndGet();
            lookupState("busy", "AtlinGuard: too many logins waiting for the AtlinGateway; new logins are not reported.");
            return;
        }
        try {
            pool.execute(task);
        } catch (RuntimeException e) {
            PENDING.decrementAndGet();
        }
    }

    /** One login with a listener: the first report, then pending lookups until a HWID, a closed connection or a limit. */
    private static final class Lookup implements Runnable {

        private final String report;
        private final Listener listener;
        private String handle;
        private int failures;
        private int unknownPeer;
        private int step;

        Lookup(String report, Listener listener) {
            this.report = report;
            this.listener = listener;
        }

        @Override
        public void run() {

            boolean again = false;

            try {

                if (!listener.alive()) {
                    return;
                }

                final Response response = (handle == null)
                    ? post(sessionEndpoint, report)
                    : post(pendingEndpoint, "{\"version\":1,\"handle\":\"" + handle + "\"}");

                if ((response.status == 200) && (response.hwid != null)) {
                    lookupState("ok", "AtlinGuard: HWID lookups answered again.");
                    if (listener.alive()) {
                        listener.hwid(response.hwid);
                    }
                } else if ((response.status == 202) && ((response.handle != null) || (handle != null))) {
                    lookupState("ok", "AtlinGuard: HWID lookups answered again.");
                    if (response.handle != null) {
                        handle = response.handle;
                    }
                    failures = 0;
                    again = schedule(response.retryAfterMs);
                } else if (response.status == 410) {
                    // The proxied connection is gone; nothing left to look up.
                } else if ((response.status == 409) && (handle == null) && (++unknownPeer < MAX_UNKNOWN_PEER)) {
                    again = schedule(0);
                } else if ((response.status == 400) || (response.status == 401) || (response.status == 404) || (response.status == 409)) {
                    lookupState("refused", "AtlinGuard: HWID lookup refused (HTTP " + response.status + "); login is unaffected.");
                } else if (++failures < MAX_FAILURES) {
                    lookupState("unreachable", "AtlinGuard: HWID lookup failed (" + (response.status < 0 ? "AtlinGateway unreachable" : "HTTP " + response.status) + "); retrying, login is unaffected.");
                    again = schedule(0);
                }

            } catch (Throwable t) {
                // A listener or parsing failure must never reach the GameServer.
            } finally {
                if (!again) {
                    PENDING.decrementAndGet();
                }
            }
        }

        private boolean schedule(long retryAfterMs) {
            final ScheduledThreadPoolExecutor pool = executor;
            if (pool == null) {
                return false;
            }
            final long backoff = BACKOFF_MS[Math.min(step++, BACKOFF_MS.length - 1)];
            try {
                pool.schedule(this, Math.max(backoff, Math.min(retryAfterMs, 60000)), TimeUnit.MILLISECONDS);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
    }

    private static final class Response {

        final int status;
        final String hwid;
        final String handle;
        final long retryAfterMs;

        Response(int status, String body) {
            this.status = status;
            this.hwid = token(field(body, "hwid"), 128);
            this.handle = hex(field(body, "handle"));
            long retry = 0;
            final String value = number(body, "retryAfterMs");
            if (value != null) {
                try {
                    retry = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    retry = 0;
                }
            }
            this.retryAfterMs = retry;
        }
    }

    private static void lookupState(String state, String message) {
        synchronized (LOG_LOCK) {
            if (!state.equals(lastLookup)) {
                lastLookup = state;
                if ("ok".equals(state)) {
                    LOGGER.info(message);
                } else {
                    LOGGER.warning(message);
                }
            }
        }
    }

    /** Sends one request and returns its status and body; status -1 when the AtlinGateway is unreachable. */
    private static Response post(URL endpoint, String body) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) endpoint.openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(2000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Authorization", authorization);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(bytes);
            }
            final int status = connection.getResponseCode();
            String text = "";
            if ((status == 200) || (status == 202)) {
                try (InputStream input = connection.getInputStream()) {
                    text = read(input);
                }
            }
            return new Response(status, text);
        } catch (Exception e) {
            return new Response(-1, "");
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String read(InputStream input) throws java.io.IOException {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        final byte[] buffer = new byte[512];
        int count;
        while ((count = input.read(buffer)) > 0) {
            if (output.size() + count > 4096) {
                return "";
            }
            output.write(buffer, 0, count);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Returns the string value of a top-level field; the AtlinGateway never escapes these values. */
    private static String field(String body, String name) {
        final String key = "\"" + name + "\":\"";
        final int start = body.indexOf(key);
        if (start < 0) {
            return null;
        }
        final int from = start + key.length();
        final int end = body.indexOf('"', from);
        return (end < 0) ? null : body.substring(from, end);
    }

    private static String number(String body, String name) {
        final String key = "\"" + name + "\":";
        final int start = body.indexOf(key);
        if (start < 0) {
            return null;
        }
        int end = start + key.length();
        while ((end < body.length()) && Character.isDigit(body.charAt(end))) {
            end++;
        }
        return (end == start + key.length()) ? null : body.substring(start + key.length(), end);
    }

    private static String token(String value, int max) {
        if ((value == null) || value.isEmpty() || (value.length() > max)) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            if (!(((c >= '0') && (c <= '9')) || ((c >= 'a') && (c <= 'z')) || ((c >= 'A') && (c <= 'Z')) || (c == '-') || (c == '_'))) {
                return null;
            }
        }
        return value;
    }

    private static String hex(String value) {
        if ((value == null) || (value.length() != 32)) {
            return null;
        }
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            if (!(((c >= '0') && (c <= '9')) || ((c >= 'a') && (c <= 'f')))) {
                return null;
            }
        }
        return value;
    }
}

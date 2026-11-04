package com.atlinguard.integration;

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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.logging.Logger;

/**
 * Optional AtlinGuard account/HWID history for L2J GameServers
 */
public final class AtlinGuardHwid {

    private static final Logger LOGGER = Logger.getLogger(AtlinGuardHwid.class.getName());
    private static final String CONFIG_FILE = "./config/AtlinGuard.ini";
    private static final BlockingQueue<String> QUEUE = new ArrayBlockingQueue<>(1024);

    private static volatile URL endpoint;
    private static volatile String authorization;

    /** Starts the adapter after the game listener is open, when the config names a token file. */
    public static synchronized void start() {

        if (endpoint != null) {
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

            final int port = Integer.parseInt(config.getProperty("TenantServerPort", "28930").trim());
            authorization = "Bearer " + token;
            endpoint = new URL("http", "127.0.0.1", port, "/internal/v1/account-hwid/login");

            final Thread worker = new Thread(AtlinGuardHwid::run, "AtlinGuard-hwid");

            worker.setDaemon(true);
            worker.start();

            LOGGER.info("AtlinGuard: HWID history enabled.");

        } catch (Exception e) {

            endpoint = null;
            LOGGER.warning("AtlinGuard: HWID history unavailable (" + e + "); login is unaffected.");

        }
    }

    /** Reports a login the LoginServer has just accepted. */
    public static void authenticated(String account, SocketAddress peer) {

        if ((endpoint == null) || (account == null) || !(peer instanceof InetSocketAddress)) {
            return;
        }

        final InetSocketAddress address = (InetSocketAddress) peer;
        if (address.getAddress() == null) {
            return;
        }

        String host = address.getAddress().getHostAddress();
        if (host.indexOf(':') >= 0) {
            host = "[" + host + "]";
        }

        final String escaped = account.replace("\\", "\\\\").replace("\"", "\\\"");
        QUEUE.offer("{\"version\":1,\"account\":\"" + escaped + "\",\"gatewayPeer\":\"" + host + ":" + address.getPort() + "\"}");
    }

    /** Sends queued reports one at a time and logs only when the result changes. */
    private static void run() {
        int lastStatus = 202;
        while (true) {

            final String body;

            try {
                body = QUEUE.take();
            } catch (InterruptedException e) {
                return;
            }

            final int status = post(body);
            if (status != lastStatus) {
                if (status == 202) {
                    LOGGER.info("AtlinGuard: login reports accepted again.");
                } else {
                    LOGGER.warning("AtlinGuard: login report not accepted (" + (status < 0 ? "TenantServer unreachable" : "HTTP " + status) + ").");
                }
                lastStatus = status;
            }
        }
    }

    /** Sends one report and returns the HTTP status, or -1 when the TenantServer is unreachable. */
    private static int post(String body) {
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
            return connection.getResponseCode();
        } catch (Exception e) {
            return -1;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}

package com.mikhail.common.broker;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.TrustManagerFactory;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Arrays;
import java.util.function.Function;

/** Dedicated workload channel. TLS peer identity is not authorization for a user, deposit, or run. */
public final class BrokerPeer implements AutoCloseable {
    private static final String PATH = "/broker-peer/v1";
    private static final int LIMIT = 32_768;
    public static final int PORTFOLIO_REPLY_LIMIT = 256 * 1024;
    private final HttpClient client;
    private final URI endpoint;

    public BrokerPeer(URI base, SSLContext tls) {
        if (!"https".equals(base.getScheme()) || base.getHost() == null || base.getPort() < 1
                || base.getUserInfo() != null || !base.getPath().isEmpty() || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("Expected a dedicated HTTPS workload origin");
        }
        endpoint = base.resolve(PATH);
        client = HttpClient.newBuilder().sslContext(tls).proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(2)).build();
    }

    public String[] call(String action, String... data) {
        var fields = new String[data.length + 1];
        fields[0] = action;
        System.arraycopy(data, 0, fields, 1, data.length);
        try {
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/octet-stream").POST(HttpRequest.BodyPublishers.ofByteArray(encode(fields, LIMIT))).build();
            // Bound the completed body under the request deadline, including chunked responses.
            int limit = replyLimit(action);
            var response = client.send(request, HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), limit));
            if (response.statusCode() != 200) throw unavailable();
            return decode(response.body(), limit);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | RuntimeException failed) {
            throw unavailable();
        }
    }

    @Override public void close() { client.shutdownNow(); }

    public static SSLContext tls(Path keyStorePath, Path passwordPath, Path peerPath) throws Exception {
        char[] password = Files.readString(passwordPath).stripTrailing().toCharArray();
        try {
            var keys = KeyStore.getInstance("PKCS12");
            try (var in = Files.newInputStream(keyStorePath)) { keys.load(in, password); }
            var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            km.init(keys, password);
            var trust = KeyStore.getInstance("PKCS12");
            trust.load(null, null);
            trust.setCertificateEntry("peer", certificate(peerPath));
            var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tm.init(trust);
            var context = SSLContext.getInstance("TLS");
            context.init(km.getKeyManagers(), tm.getTrustManagers(), null);
            return context;
        } finally { Arrays.fill(password, '\0'); }
    }

    public static Listener listen(InetSocketAddress bind, SSLContext tls, Path peerPath,
                                  Function<String[], String[]> handler) throws Exception {
        var expected = certificate(peerPath);
        var server = HttpsServer.create(bind, 32);
        server.setHttpsConfigurator(new HttpsConfigurator(tls) {
            @Override public void configure(HttpsParameters parameters) {
                var settings = getSSLContext().getDefaultSSLParameters();
                settings.setNeedClientAuth(true);
                parameters.setSSLParameters(settings);
            }
        });
        var workers = java.util.concurrent.Executors.newFixedThreadPool(8);
        server.setExecutor(workers);
        server.createContext(PATH, exchange -> {
            try (exchange) {
                var target = exchange.getRequestURI();
                if (!PATH.equals(target.getRawPath()) || target.getRawQuery() != null || target.getRawAuthority() != null
                        || !"POST".equals(exchange.getRequestMethod()) || !(exchange instanceof HttpsExchange https)
                        || !matches(https, expected)) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] result;
                try {
                    var fields = decode(exchange.getRequestBody().readNBytes(LIMIT + 1), LIMIT);
                    result = encode(handler.apply(fields), fields.length == 0 ? LIMIT : replyLimit(fields[0]));
                } catch (IOException | RuntimeException failed) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, result.length);
                exchange.getResponseBody().write(result);
            }
        });
        server.start();
        return new Listener(server, workers);
    }

    private static boolean matches(HttpsExchange exchange, Certificate certificate) {
        try { return certificate.equals(exchange.getSSLSession().getPeerCertificates()[0]); }
        catch (SSLPeerUnverifiedException absent) { return false; }
    }

    private static Certificate certificate(Path path) throws Exception {
        try (var in = Files.newInputStream(path)) { return CertificateFactory.getInstance("X.509").generateCertificate(in); }
    }

    private static int replyLimit(String action) { return "portfolio".equals(action) ? PORTFOLIO_REPLY_LIMIT : LIMIT; }

    /** Split the portfolio JSON below the modified UTF-8 limit per field. Framing still bounds the complete reply. */
    public static String[] portfolioFields(String json) {
        if (json.isEmpty() || json.length() > PORTFOLIO_REPLY_LIMIT) throw unavailable();
        int chunk = 16_384;
        var fields = new String[(json.length() + chunk - 1) / chunk];
        for (int i = 0; i < fields.length; i++) fields[i] = json.substring(i * chunk, Math.min(json.length(), (i + 1) * chunk));
        return fields;
    }

    private static byte[] encode(String[] fields, int limit) throws IOException {
        if (fields.length > 256) throw unavailable();
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeShort(fields.length);
            for (String field : fields) {
                out.writeUTF(field);
                if (bytes.size() > limit) throw unavailable();
            }
        }
        return bytes.toByteArray();
    }

    private static String[] decode(byte[] raw, int limit) throws IOException {
        if (raw.length > limit) throw unavailable();
        try (var in = new DataInputStream(new ByteArrayInputStream(raw))) {
            var size = in.readUnsignedShort();
            if (size > 256) throw unavailable();
            var fields = new String[size];
            for (int i = 0; i < size; i++) fields[i] = in.readUTF();
            if (in.read() != -1) throw unavailable();
            return fields;
        }
    }

    private static IllegalStateException unavailable() { return new IllegalStateException("Broker workload route unavailable"); }

    public record Listener(HttpsServer server, java.util.concurrent.ExecutorService workers) implements AutoCloseable {
        public URI uri() { return URI.create("https://127.0.0.1:" + server.getAddress().getPort()); }
        @Override public void close() { server.stop(0); workers.shutdownNow(); }
    }
}

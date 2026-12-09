package com.mikhail.brokersync.credentials;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.net.ssl.SSLContext;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import static org.junit.jupiter.api.Assertions.*;

class BrokerPeerTest {
    @TempDir Path temp;
    @Test void onlyThePinnedPeerCanReachTheWorkloadHandler() throws Exception {
        var hits = new AtomicInteger();
        Class<?> peer;
        try { peer = Class.forName("com.mikhail.common.broker.BrokerPeer"); }
        catch (ClassNotFoundException missing) { throw new AssertionError("Broker mTLS transport is absent", missing); }
        for (String name : new String[]{"portfolio", "broker", "other"}) cert(temp, name);
        var server = peer.getMethod("listen", InetSocketAddress.class, SSLContext.class, Path.class, Function.class);
        var tls = peer.getMethod("tls", Path.class, Path.class, Path.class);
        Path pass = Files.writeString(temp.resolve("pass"), "fixture-p12-password");
        var broker = (SSLContext) tls.invoke(null, temp.resolve("broker.p12"), pass, temp.resolve("portfolio.cer"));
        var portfolio = (SSLContext) tls.invoke(null, temp.resolve("portfolio.p12"), pass, temp.resolve("broker.cer"));
        var outsider = (SSLContext) tls.invoke(null, temp.resolve("other.p12"), pass, temp.resolve("broker.cer"));
        var request = peer.getMethod("call", String.class, String[].class);
        Function<String[], String[]> handle = fields -> { hits.incrementAndGet(); return new String[]{fields[0]}; };
        try (var listener = (AutoCloseable) server.invoke(null, new InetSocketAddress("127.0.0.1", 0), broker,
                temp.resolve("portfolio.cer"), handle)) {
            var uri = (URI) listener.getClass().getMethod("uri").invoke(listener);
            for (SSLContext context : new SSLContext[]{outsider, portfolio}) {
                try (var client = (AutoCloseable) peer.getConstructor(URI.class, SSLContext.class).newInstance(uri, context)) {
                    if (context == outsider) {
                        var failure = assertThrows(java.lang.reflect.InvocationTargetException.class,
                                () -> request.invoke(client, "health", new String[0]));
                        assertInstanceOf(IllegalStateException.class, failure.getCause());
                        assertEquals(0, hits.get());
                    } else {
                        assertArrayEquals(new String[]{"health"}, (String[]) request.invoke(client, "health", new String[0]));
                        assertEquals(1, hits.get());
                    }
                }
            }
        }
    }

    static void cert(Path dir, String name) throws Exception {
        var keytool = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
        var store = dir.resolve(name + ".p12").toString();
        run(keytool, "-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=" + name,
                "-ext", "SAN=ip:127.0.0.1", "-validity", "1", "-storetype", "PKCS12", "-keystore", store,
                "-storepass", "fixture-p12-password", "-noprompt");
        run(keytool, "-exportcert", "-alias", name, "-keystore", store, "-storepass", "fixture-p12-password", "-file", dir.resolve(name + ".cer").toString());
    }

    private static void run(Path binary, String... args) throws Exception {
        var command = new java.util.ArrayList<String>();
        command.add(binary.toString());
        command.addAll(java.util.List.of(args));
        var p = new ProcessBuilder(command).redirectErrorStream(true).start();
        assertTrue(p.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue());
    }
}

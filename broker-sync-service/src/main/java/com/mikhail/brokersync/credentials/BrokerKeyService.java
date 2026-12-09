package com.mikhail.brokersync.credentials;

import com.mikhail.common.broker.BrokerPeer;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;

/** Separate process: its private identity and KEK store must not be mounted in either application. */
public final class BrokerKeyService {
    private static final Pattern VERSION = Pattern.compile("[a-z0-9._-]{1,128}");
    private BrokerKeyService() {}

    public static void main(String[] args) throws Exception {
        var config = System.getenv();
        try (var listener = listen(new InetSocketAddress(config.get("E52_KEYS_BIND"), Integer.parseInt(config.get("E52_KEYS_PORT"))),
                Path.of(config.get("E52_KEYS_TLS")), Path.of(config.get("E52_KEYS_TLS_PASSWORD_FILE")),
                Path.of(config.get("E52_KEYS_BROKER_CERT")), Path.of(config.get("E52_KEYS_MATERIAL")),
                Path.of(config.get("E52_KEYS_MATERIAL_PASSWORD_FILE")), config.get("E52_KEYS_SANDBOX_VERSION"),
                config.get("E52_KEYS_PRODUCTION_VERSION"))) {
            var stopped = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> { listener.close(); stopped.countDown(); }));
            stopped.await();
        } catch (Exception failed) { throw new IllegalStateException("Key service did not start"); }
    }

    public static BrokerPeer.Listener listen(InetSocketAddress bind, Path identity, Path password, Path brokerCert,
                                              Path material, String sandbox, String production) throws Exception {
        return listen(bind, identity, password, brokerCert, material, password, sandbox, production);
    }

    public static BrokerPeer.Listener listen(InetSocketAddress bind, Path identity, Path tlsPassword, Path brokerCert,
                                              Path material, Path materialPassword, String sandbox, String production) throws Exception {
        var active = Map.of(BrokerCredentialVault.Environment.SANDBOX, checked(sandbox),
                BrokerCredentialVault.Environment.PRODUCTION, checked(production));
        var keys = readKeys(material, materialPassword);
        for (var entry : active.entrySet()) if (!keys.containsKey(alias(entry.getKey(),entry.getValue()))) throw unavailable();
        return BrokerPeer.listen(bind, BrokerPeer.tls(identity,tlsPassword,brokerCert), brokerCert, request -> {
            try {
                var environment = BrokerCredentialVault.Environment.valueOf(request[1]);
                if (request.length == 2 && request[0].equals("active")) return new String[]{active.get(environment)};
                if (request.length != 4) throw unavailable();
                var key = keys.get(alias(environment, checked(request[2])));
                if (key == null) throw unavailable();
                var data = Base64.getDecoder().decode(request[3]);
                byte[] result = null;
                try {
                    var cipher = Cipher.getInstance("AESWrap");
                    if (request[0].equals("wrap") && data.length == 32) {
                        cipher.init(Cipher.WRAP_MODE,key);
                        result = cipher.wrap(new SecretKeySpec(data,"AES"));
                    } else if (request[0].equals("unwrap") && data.length == 40) {
                        cipher.init(Cipher.UNWRAP_MODE,key);
                        result = cipher.unwrap(data,"AES",Cipher.SECRET_KEY).getEncoded();
                    } else throw unavailable();
                    return new String[]{Base64.getEncoder().encodeToString(result)};
                } finally { Arrays.fill(data,(byte)0); if (result != null) Arrays.fill(result,(byte)0); }
            } catch (Exception rejected) { throw unavailable(); }
        });
    }

    public static BrokerCredentialVault.WrappingKeys client(BrokerPeer peer) {
        return new BrokerCredentialVault.WrappingKeys() {
            public String activeVersion(BrokerCredentialVault.Environment e) { return checked(single(peer.call("active", e.name()))); }
            public byte[] wrap(BrokerCredentialVault.Environment e, String version, byte[] dek) {
                return bytes(peer, "wrap", e, version, dek, 40);
            }
            public byte[] unwrap(BrokerCredentialVault.Environment e, String version, byte[] wrapped) {
                return bytes(peer, "unwrap", e, version, wrapped, 32);
            }
        };
    }

    private static byte[] bytes(BrokerPeer peer, String action, BrokerCredentialVault.Environment e, String version, byte[] raw, int size) {
        var result = Base64.getDecoder().decode(single(peer.call(action, e.name(), checked(version), Base64.getEncoder().encodeToString(raw))));
        if (result.length != size) { Arrays.fill(result,(byte)0); throw unavailable(); }
        return result;
    }
    private static String single(String[] result) { if (result.length != 1) throw unavailable(); return result[0]; }
    private static String alias(BrokerCredentialVault.Environment e, String version) { return e.name().toLowerCase(Locale.ROOT) + '.' + version; }
    private static String checked(String version) { if (version == null || !VERSION.matcher(version).matches()) throw unavailable(); return version; }
    private static Map<String,SecretKey> readKeys(Path path, Path passwordPath) throws Exception {
        var password = Files.readString(passwordPath).stripTrailing().toCharArray();
        try {
            var store = KeyStore.getInstance("PKCS12");
            try (var in = Files.newInputStream(path)) { store.load(in,password); }
            var map = new java.util.HashMap<String,SecretKey>();
            for (var aliases = store.aliases(); aliases.hasMoreElements();) {
                var alias = aliases.nextElement();
                if (!(store.getKey(alias,password) instanceof SecretKey key) || !"AES".equals(key.getAlgorithm())) throw unavailable();
                var raw = key.getEncoded();
                try { if (raw.length != 32) throw unavailable(); } finally { Arrays.fill(raw,(byte)0); }
                map.put(alias,key);
            }
            return Map.copyOf(map);
        } finally { Arrays.fill(password,'\0'); }
    }
    private static IllegalStateException unavailable() { return new IllegalStateException("Versioned wrapping key unavailable"); }
}

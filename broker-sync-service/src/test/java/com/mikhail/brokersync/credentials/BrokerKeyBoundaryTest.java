package com.mikhail.brokersync.credentials;

import com.mikhail.common.broker.BrokerPeer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.crypto.KeyGenerator;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

class BrokerKeyBoundaryTest {
    @TempDir Path temp;
    @Test void versionedKeysAreUsedThroughSeparateAuthenticatedServiceOnly() throws Exception {
        final Class<?> endpoint;
        try { endpoint = Class.forName("com.mikhail.brokersync.credentials.BrokerKeyService"); }
        catch (ClassNotFoundException missing) { throw new AssertionError("Separate key service is absent", missing); }
        BrokerPeerTest.cert(temp,"broker"); BrokerPeerTest.cert(temp,"keys");
        var pass = Files.writeString(temp.resolve("pass"), "fixture-p12-password");
        var password = "fixture-p12-password".toCharArray();
        var store = KeyStore.getInstance("PKCS12"); store.load(null, password);
        var gen = KeyGenerator.getInstance("AES"); gen.init(256);
        for (String id : new String[]{"sandbox.v1", "sandbox.v2", "production.v1"}) store.setKeyEntry(id, gen.generateKey(), password, null);
        var material = temp.resolve("separate-kek.p12");
        try (var out = Files.newOutputStream(material)) { store.store(out, password); }
        Arrays.fill(password,'\0');
        var start = endpoint.getMethod("listen", InetSocketAddress.class, Path.class, Path.class, Path.class, Path.class, String.class, String.class);
        var env = BrokerCredentialVault.Environment.SANDBOX;
        byte[] dek = gen.generateKey().getEncoded();
        try (var listener = (BrokerPeer.Listener) start.invoke(null, new InetSocketAddress("127.0.0.1",0),
                temp.resolve("keys.p12"), pass, temp.resolve("broker.cer"), material, "v2", "v1");
             var peer = new BrokerPeer(listener.uri(), BrokerPeer.tls(temp.resolve("broker.p12"),pass,temp.resolve("keys.cer")))) {
            var client = (BrokerCredentialVault.WrappingKeys) endpoint.getMethod("client", BrokerPeer.class).invoke(null,peer);
            assertEquals("v2",client.activeVersion(env));
            byte[] v1 = client.wrap(env,"v1",dek);
            byte[] v2 = client.wrap(env,"v2",dek);
            assertFalse(Arrays.equals(v1,v2));
            assertTrue(Arrays.equals(dek,client.unwrap(env,"v1",v1)),"Exact version did not unwrap");
            assertTrue(Arrays.equals(dek,client.unwrap(env,"v2",v2)),"Rotated version did not unwrap");
            assertThrows(IllegalStateException.class, () -> client.unwrap(BrokerCredentialVault.Environment.PRODUCTION,"v1",v1));
            assertThrows(IllegalStateException.class, () -> client.unwrap(env,"missing",v1));
        } finally { Arrays.fill(dek,(byte)0); }
    }
}

package com.mikhail.marketdata.reference;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.support.TransactionTemplate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;

@Configuration
class McftrReferenceConfiguration {
    private static final URI ISS = URI.create("https://iss.moex.com/iss/history/engines/stock/markets/index/securities/MCFTR.json");
    private static final String ROOT_SHA256 = "d26d2d0231b7c39f92cc738512ba54103519e4405d68b5bd703e9788ca8ecf31";

    @Bean
    McftrReferenceService mcftrReferenceService(@Value("${mcftr-reference.enabled:false}") boolean enabled,
                                                @Value("${mcftr-reference.root-pem:}") String rootPath) {
        return new McftrReferenceService(ISS, Clock.systemUTC(), client(enabled, rootPath));
    }

    @Bean
    McftrHistoryService mcftrHistoryService(@Value("${mcftr-reference.enabled:false}") boolean enabled,
                                            @Value("${mcftr-reference.root-pem:}") String rootPath,
                                            McftrHistoryRepository repository,
                                            TransactionTemplate transactions) {
        return new McftrHistoryService(ISS, Clock.systemUTC(), client(enabled, rootPath), repository, transactions);
    }

    static HttpClient client(boolean enabled, String rootPath) {
        if (!enabled || rootPath == null || rootPath.isBlank()) return null;
        try (var input = Files.newInputStream(Path.of(rootPath))) {
            var certificate = CertificateFactory.getInstance("X.509").generateCertificate(input);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
            if (!ROOT_SHA256.equals(hash)) return null;
            var trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            trust.setCertificateEntry("nuc-root", certificate);
            var manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            manager.init(trust);
            var ssl = SSLContext.getInstance("TLS");
            ssl.init(null, manager.getTrustManagers(), null);
            return HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(3))
                    .followRedirects(HttpClient.Redirect.NEVER).build();
        } catch (Exception invalidRoot) {
            return null;
        }
    }
}

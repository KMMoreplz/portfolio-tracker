package com.mikhail.marketdata.tracking;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Shadow-only reader for the producer's one-page contract. Does not select a quote or news source. */
final class PortfolioTrackingShadowReader {
    private static final String PATH = "/internal/market/tracked-instruments";
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private final RestClient client;
    private final ObjectReader json;
    private final PortfolioInstrumentProjection projection;
    private final Clock clock;

    PortfolioTrackingShadowReader(RestClient.Builder builder, ObjectMapper json, URI origin, String key,
                                  PortfolioInstrumentProjection projection, Clock clock) {
        this(builder,json,origin,key,projection,clock,false);
    }

    PortfolioTrackingShadowReader(RestClient.Builder builder,ObjectMapper json,URI origin,String key,
                                 PortfolioInstrumentProjection projection,Clock clock,boolean localCompose) {
        requireOrigin(origin,localCompose);
        if (key == null || !key.matches("pt-market-tracked-[A-Za-z0-9_-]{32,}")) {
            throw new IllegalArgumentException("Invalid tracked:read workload key configuration");
        }
        var factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String method) throws IOException {
                super.prepareConnection(connection, method);
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.client = builder.clone().baseUrl(origin.toString()).requestFactory(factory)
                .defaultHeader("X-Service-Key", key).build();
        this.json = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.projection = projection;
        this.clock = clock;
    }

    boolean poll() {
        try {
            var page = client.get().uri(PATH).exchange((request, response) -> {
                if (response.getStatusCode().value() != 200) return null;
                var body = response.getBody().readNBytes(MAX_RESPONSE_BYTES + 1);
                if (body.length > MAX_RESPONSE_BYTES) return null;
                return decode(json.readTree(body));
            });
            // Measure age after the response, not before the producer can make its observation.
            return page != null && projection.publish(List.of(page), clock.instant());
        } catch (RestClientException | JacksonException | IllegalArgumentException | DateTimeParseException invalid) {
            return false;
        }
    }

    private static PortfolioInstrumentProjection.Page decode(JsonNode n) {
        if (n == null || !n.isObject() || n.size() != (n.path("schemaVersion").asInt()==2 ? 12 : 11)) return null;
        for (String f : List.of("namespace", "epoch", "snapshotId", "confirmedAsOf", "setDigest")) {
            if (!n.path(f).isTextual()) return null;
        }
        for (String f : List.of("schemaVersion", "pageIndex", "totalCount")) {
            if (!n.path(f).isIntegralNumber() || !n.path(f).canConvertToInt()) return null;
        }
        if (!n.path("throughSeq").isIntegralNumber() || !n.path("throughSeq").canConvertToLong()
                || !n.path("complete").isBoolean() || !n.path("ids").isArray()) {
            return null;
        }
        long unbound = 0;
        if (n.path("schemaVersion").intValue() == 2) {
            var count = n.path("unboundCount");
            if (!count.isIntegralNumber() || !count.canConvertToLong() || count.longValue() < 0) return null;
            unbound = count.longValue();
        }
        var ids = new ArrayList<String>();
        for (var id : n.get("ids")) {
            if (!id.isTextual()) return null;
            ids.add(id.asText());
        }
        return new PortfolioInstrumentProjection.Page(n.get("schemaVersion").intValue(), n.get("namespace").asText(),
                uuid(n.get("epoch").asText()), uuid(n.get("snapshotId").asText()), n.get("throughSeq").longValue(),
                Instant.parse(n.get("confirmedAsOf").asText()), n.get("pageIndex").intValue(), ids,
                n.get("totalCount").intValue(), n.get("setDigest").asText(), n.get("complete").booleanValue(), unbound);
    }

    private static UUID uuid(String value) {
        var id = UUID.fromString(value);
        if (!value.equals(id.toString())) throw new IllegalArgumentException("Noncanonical snapshot identifier");
        return id;
    }

    private static void requireOrigin(URI uri, boolean localCompose) {
        boolean secure = "https".equalsIgnoreCase(uri.getScheme());
        boolean loopback = "http".equalsIgnoreCase(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
        boolean localService = localCompose && "http".equalsIgnoreCase(uri.getScheme())
                && "portfolio-service".equals(uri.getHost()) && uri.getPort()==8080;
        if (!(secure || loopback || localService) || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
            throw new IllegalArgumentException("Tracked snapshot origin must be HTTPS or test-only IPv4 loopback HTTP");
        }
    }
}

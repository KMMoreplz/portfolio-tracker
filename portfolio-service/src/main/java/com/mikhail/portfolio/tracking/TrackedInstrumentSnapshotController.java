package com.mikhail.portfolio.tracking;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

@RestController
public class TrackedInstrumentSnapshotController {
    public static final String PATH = "/internal/market/tracked-instruments";
    private final TrackedInstrumentSnapshotService service;
    private final UUID epoch;
    private final byte[] readKey;

    TrackedInstrumentSnapshotController(TrackedInstrumentSnapshotService service,
            @Value("${app.market-tracked.epoch:}") String epoch,
            @Value("${app.market-tracked.read-key:}") String readKey) {
        this.service = service;
        this.epoch = parseEpoch(epoch);
        this.readKey = readKey.matches("pt-market-tracked-[A-Za-z0-9_-]{32,}")
                ? readKey.getBytes(StandardCharsets.UTF_8) : null;
    }

    @GetMapping(PATH)
    ResponseEntity<?> snapshot(HttpServletRequest request) {
        if (!authorized(request)) return response(HttpStatus.UNAUTHORIZED);
        if (request.getQueryString() != null || !request.getParameterMap().isEmpty()) {
            return response(HttpStatus.BAD_REQUEST);
        }
        var snapshot = service.reconcile(epoch);
        return snapshot.isPresent() ? ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(snapshot.get())
                : response(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @org.springframework.web.bind.annotation.ExceptionHandler(TrackedInstrumentSnapshotService.LegacyBindingRequired.class)
    ResponseEntity<?> unboundLegacy(TrackedInstrumentSnapshotService.LegacyBindingRequired missing) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).cacheControl(CacheControl.noStore())
                .body(java.util.Map.of("reason","LEGACY_BINDING_REQUIRED","unresolvedCount",missing.count));
    }

    private boolean authorized(HttpServletRequest request) {
        if (epoch == null || readKey == null || request.getHeader(HttpHeaders.AUTHORIZATION) != null) return false;
        var keys = request.getHeaders("X-Service-Key");
        if (!keys.hasMoreElements()) return false;
        var provided = keys.nextElement();
        return !keys.hasMoreElements() && MessageDigest.isEqual(readKey, provided.getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseEntity<Void> response(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).build();
    }

    private static UUID parseEpoch(String value) {
        try {
            var id = UUID.fromString(value);
            return id.toString().equals(value) ? id : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}

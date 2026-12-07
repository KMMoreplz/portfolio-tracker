package com.mikhail.events;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** Call from the same DB transaction as the local effect. An exact replay is a no-op. */
public final class Inbox {
    public enum Seen { FIRST, REPEAT, CONFLICT }
    private final JdbcClient jdbc;
    private final String table;

    public Inbox(JdbcClient jdbc, String table) {
        if (!table.matches("[a-z_]+(?:\\.[a-z_]+)?")) throw new IllegalArgumentException("Invalid inbox relation");
        this.jdbc=jdbc; this.table=table;
    }

    public Seen observe(UUID id,String key,String payload) {
        var digest=hash(key.length()+":"+key+payload);
        int inserted=jdbc.sql("INSERT INTO " + table + "(event_id,content_digest) VALUES(:id,:digest) ON CONFLICT DO NOTHING")
                .param("id",id).param("digest",digest).update();
        if (inserted==1) return Seen.FIRST;
        var prior=jdbc.sql("SELECT content_digest FROM "+table+" WHERE event_id=:id").param("id",id).query(String.class).single();
        return prior.equals(digest) ? Seen.REPEAT : Seen.CONFLICT;
    }

    public static String hash(String content) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}

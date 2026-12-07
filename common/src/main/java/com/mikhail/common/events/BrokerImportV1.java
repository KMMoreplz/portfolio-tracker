package com.mikhail.common.events;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Observations are not postings. Context and digests refer to the committed, authorized source snapshot. */
public record BrokerImportV1(int schemaVersion, UUID eventId, UUID accountId, UUID runId, long generation,
                             UUID correlationId, String contextDigest, String mode, int sequence,
                             String previousDigest, String digest, List<Observation> observations,
                             boolean lastPage, boolean coverageProved, List<String> manifest, String chainTip) {
    public BrokerImportV1(int schemaVersion, UUID eventId, UUID accountId, UUID runId, long generation,
                          UUID correlationId, String contextDigest, String mode, int sequence,
                          String previousDigest, String digest, List<Observation> observations,
                          boolean lastPage, boolean coverageProved, List<String> manifest) {
        this(schemaVersion,eventId,accountId,runId,generation,correlationId,contextDigest,mode,sequence,
                previousDigest,digest,observations,lastPage,coverageProved,manifest,null);
    }
    public static final String PAGE = "broker-operation-observed.v1";
    public static final String TERMINAL = "broker-import-progress.v1";
    public static final String CONFLICT = "broker-import-conflict.v1";
    public static final String ACK = "broker-import-ack.v1";
    public static final int MAX_OBSERVATIONS = 100;
    public static final long MAX_GENERATION = Integer.MAX_VALUE;
    public static final int MAX_WIRE_BYTES = 800_000;

    public record Observation(UUID observationId, String evidenceDigest) {}
    public record Ack(int schemaVersion,UUID eventId,UUID accountId,UUID runId,long generation,UUID sourceEventId,
                      String sourceDigest,String status) {}

    public boolean shape(String topic) {
        if (schemaVersion!=1 || eventId==null || accountId==null || runId==null || correlationId==null
                || (generation<=0 || generation>MAX_GENERATION) || !hex(contextDigest) || mode==null || !Set.of("bootstrap","live","replay").contains(mode)
                || sequence<1 || !hex(digest) || observations==null || manifest==null) return false;
        if (PAGE.equals(topic)) return chainTip==null && manifest.isEmpty() && !coverageProved && observations.size()<=MAX_OBSERVATIONS
                && (sequence==1 ? previousDigest==null : hex(previousDigest))
                && observations.stream().allMatch(o -> o!=null && o.observationId()!=null && hex(o.evidenceDigest()))
                && observations.stream().map(Observation::observationId).distinct().count()==observations.size();
        if (CONFLICT.equals(topic)) return chainTip==null && previousDigest==null && observations.isEmpty() && manifest.isEmpty()
                && !lastPage && !coverageProved && sequence==1;
        return TERMINAL.equals(topic) && previousDigest==null && observations.isEmpty() && lastPage
                && (chainTip!=null ? manifest.isEmpty() && hex(chainTip)
                        : manifest.size()==sequence && manifest.stream().allMatch(BrokerImportV1::hex));
    }

    public String key() { return accountId.toString(); }
    public static boolean hex(String value) { return value!=null && value.matches("[0-9a-f]{64}"); }
}

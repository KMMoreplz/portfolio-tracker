package com.mikhail.events;

import com.mikhail.common.events.BrokerImportV1;
import java.util.List;
import java.util.stream.Collectors;

/** Versioned, ordered canonicalization; no numeric or economic normalization of payloads. */
public final class ImportDigests {
    private ImportDigests() {}
    public static String page(String context,int sequence,String previous,boolean last,List<BrokerImportV1.Observation> observations) {
        return Inbox.hash("page-v1\n"+context+"\n"+sequence+"\n"+(previous==null?"-":previous)+"\n"+last+"\n"
                +observations.stream().map(o -> o.observationId()+":"+o.evidenceDigest()).collect(Collectors.joining("\n")));
    }
    public static String conflict(String context) { return Inbox.hash("conflict-v1\n"+context); }

    /** The last canonical page digest commits to every ordered predecessor, recursively. */
    public static String terminalChain(String context, boolean coverage, int count, String tip) {
        return Inbox.hash("terminal-chain-v1\n"+context+"\n"+coverage+"\n"+count+"\n"+tip);
    }

    public static String terminal(String context,boolean coverage,List<String> pages) {
        return Inbox.hash("terminal-v1\n"+context+"\n"+coverage+"\n"+String.join("\n",pages));
    }
}

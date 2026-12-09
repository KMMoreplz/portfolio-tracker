package com.mikhail.portfolio.ledger;

import com.mikhail.portfolio.events.PayoutCandidateOutbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

public final class ImportLedgerFixture {
    private ImportLedgerFixture() {}
    public static BrokerLedgerService service(JdbcClient jdbc,ObjectMapper json) {
        var repo=new ManualLedgerRepository(jdbc);
        var gaps=new LedgerHistoryGaps(jdbc);
        return new BrokerLedgerService(jdbc,repo,new ManualLedgerService(repo,gaps),new LedgerReplayRepository(jdbc),gaps,json,
                new PayoutCandidateOutbox(jdbc,json));
    }
}

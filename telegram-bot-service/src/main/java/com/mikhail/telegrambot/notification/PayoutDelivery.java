package com.mikhail.telegrambot.notification;

import com.mikhail.telegrambot.bot.TelegramGateway;
import com.mikhail.telegrambot.db.ChatBinding;
import com.mikhail.telegrambot.db.ChatBindingStore;
import com.mikhail.telegrambot.error.TokenExpiredException;
import com.mikhail.telegrambot.error.PortfolioServiceUnavailableException;
import com.mikhail.telegrambot.portfolio.PortfolioClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.UUID;

/** Deliberately never retries an uncertain external delivery automatically. */
@Service
public class PayoutDelivery {
    private record Candidate(long owner,UUID effect,String kind) {}
    private final JdbcClient jdbc;
    private final ChatBindingStore bindings;
    private final PortfolioClient portfolio;
    private final TelegramGateway gateway;

    public PayoutDelivery(JdbcClient jdbc,ChatBindingStore bindings,PortfolioClient portfolio,TelegramGateway gateway) {
        this.jdbc=jdbc; this.bindings=bindings; this.portfolio=portfolio; this.gateway=gateway;
    }

    public void tick() {
        var candidates=jdbc.sql("""
                SELECT c.owner_id,c.effect_id,c.kind FROM payout_candidates c
                WHERE NOT EXISTS (SELECT FROM payout_delivery_result r WHERE r.owner_id=c.owner_id AND r.effect_id=c.effect_id AND r.kind=c.kind)
                ORDER BY c.last_checked_at NULLS FIRST,c.created_at,c.effect_id FETCH FIRST 16 ROWS ONLY
                """).query((r,i) -> new Candidate(r.getLong(1),r.getObject(2,UUID.class),r.getString(3))).list();
        for (var candidate:candidates) {
            var route=bindings.findAll().stream().filter(ChatBinding::alertsEnabled)
                    .filter(binding->Objects.equals(binding.userId(),candidate.owner())).findFirst();
            if (route.isEmpty()) { claim(candidate,"suppressed"); continue; }
            var binding=route.get();
            try {
                // The normal scoped backend call rejects detached or rotated grants. Do not send on authority failures.
                portfolio.listPortfolios(binding);
            } catch (TokenExpiredException revoked) {
                claim(candidate,"suppressed"); continue;
            } catch (PortfolioServiceUnavailableException unavailable) {
                jdbc.sql("UPDATE payout_candidates SET last_checked_at=CURRENT_TIMESTAMP WHERE owner_id=:owner AND effect_id=:effect AND kind=:kind")
                        .param("owner",candidate.owner()).param("effect",candidate.effect()).param("kind",candidate.kind()).update();
                continue;
            }
            if (!claim(candidate,"unconfirmed")) continue;
            var confirmed=gateway.sendPayoutOnce(binding.chatId(),candidate.kind().equals("coupon") ? "Зачислен купон." : "Зачислен дивиденд.");
            if (confirmed) jdbc.sql("UPDATE payout_delivery_result SET outcome='accepted' WHERE owner_id=:owner AND effect_id=:effect AND kind=:kind")
                    .param("owner",candidate.owner()).param("effect",candidate.effect()).param("kind",candidate.kind()).update();
        }
    }

    private boolean claim(Candidate candidate,String outcome) {
        try {
            return jdbc.sql("INSERT INTO payout_delivery_result(owner_id,effect_id,kind,outcome) VALUES(:owner,:effect,:kind,:outcome)")
                    .param("owner",candidate.owner()).param("effect",candidate.effect()).param("kind",candidate.kind())
                    .param("outcome",outcome).update()==1;
        } catch (DuplicateKeyException duplicate) { return false; }
    }
}

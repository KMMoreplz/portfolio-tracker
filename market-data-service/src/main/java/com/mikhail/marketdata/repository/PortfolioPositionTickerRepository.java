package com.mikhail.marketdata.repository;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.List;

/** Temporary E3.1 exception: only the column public.position.ticker is readable by market. */
@Repository
public class PortfolioPositionTickerRepository {
    private final JdbcClient jdbcClient;

    public PortfolioPositionTickerRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<String> findTickers() {
        // A standalone market test may not have migrated portfolio yet. Never cache a negative result.
        boolean tableExists = jdbcClient.sql("SELECT to_regclass('public.position') IS NOT NULL")
                .query(Boolean.class).single();
        if (!tableExists) return List.of();
        return findExistingTickers();
    }

    public List<String> findExistingTickers() {
        // Missing table or permission failure is not evidence that the portfolio universe is empty.
        return jdbcClient.sql("SELECT DISTINCT ticker FROM public.position ORDER BY ticker")
                .query(String.class).list();
    }
}

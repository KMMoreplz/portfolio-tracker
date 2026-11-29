package com.mikhail.portfolio.repository;

import com.mikhail.portfolio.model.Portfolio;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public class PortfolioRepository {

    private static final String COLUMNS = "id, name, base_currency, created_at";

    private static final RowMapper<Portfolio> ROW_MAPPER = (rs, rowNum) -> new Portfolio(
            rs.getLong("id"),
            rs.getString("name"),
            rs.getString("base_currency"),
            rs.getObject("created_at", OffsetDateTime.class));

    private final JdbcClient jdbcClient;

    public PortfolioRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public Portfolio insert(long ownerId, String name, String baseCurrency) {
        return jdbcClient.sql("""
                INSERT INTO portfolio (owner_id, name, base_currency)
                VALUES (:ownerId, :name, :baseCurrency)
                RETURNING %s
                """.formatted(COLUMNS))
                .param("name", name)
                .param("baseCurrency", baseCurrency)
                .param("ownerId", ownerId)
                .query(ROW_MAPPER)
                .single();
    }

    public Optional<Portfolio> findByIdAndOwnerId(Long id, long ownerId) {
        return jdbcClient.sql("SELECT %s FROM portfolio WHERE id = :id AND owner_id = :ownerId".formatted(COLUMNS))
                .param("id", id)
                .param("ownerId", ownerId)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<Portfolio> findByIdAndOwnerIdForUpdate(Long id, long ownerId) {
        return jdbcClient.sql("""
                SELECT %s FROM portfolio WHERE id = :id AND owner_id = :ownerId FOR UPDATE
                """.formatted(COLUMNS))
                .param("id", id)
                .param("ownerId", ownerId)
                .query(ROW_MAPPER)
                .optional();
    }

    public List<Portfolio> findByOwnerId(long ownerId) {
        return jdbcClient.sql("SELECT %s FROM portfolio WHERE owner_id = :ownerId ORDER BY id".formatted(COLUMNS))
                .param("ownerId", ownerId)
                .query(ROW_MAPPER)
                .list();
    }

    public Optional<Portfolio> update(Long id, long ownerId, String name, String baseCurrency) {
        return jdbcClient.sql("""
                UPDATE portfolio
                SET name = :name, base_currency = COALESCE(:baseCurrency, base_currency)
                WHERE id = :id AND owner_id = :ownerId
                RETURNING %s
                """.formatted(COLUMNS))
                .param("id", id)
                .param("ownerId", ownerId)
                .param("name", name)
                .param("baseCurrency", baseCurrency)
                .query(ROW_MAPPER)
                .optional();
    }

    public Optional<Portfolio> deleteByIdAndOwnerId(Long id, long ownerId) {
        return jdbcClient.sql("""
                DELETE FROM portfolio WHERE id = :id AND owner_id = :ownerId
                RETURNING %s
                """.formatted(COLUMNS))
                .param("id", id)
                .param("ownerId", ownerId)
                .query(ROW_MAPPER)
                .optional();
    }
}

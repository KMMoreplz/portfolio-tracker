package com.mikhail.portfolio;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Testcontainers
class PortfolioOwnershipMigrationTest {
    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");

    @BeforeAll
    static void migrate() {
        flyway("public", "latest").migrate();
    }

    @Test
    void addsMandatoryOwnerColumnAndIndexOnCleanDatabase() throws SQLException {
        assertThat(flyway("public", "latest").validateWithResult().validationSuccessful).isTrue();
        try (var db = connect("public"); var sql = db.createStatement()) {
            try (var columns = sql.executeQuery("""
                    SELECT is_nullable, data_type, column_default
                    FROM information_schema.columns
                    WHERE table_schema = 'public' AND table_name = 'portfolio' AND column_name = 'owner_id'
                    """)) {
                assertThat(columns.next()).as("Flyway adds portfolio.owner_id").isTrue();
                assertThat(columns.getString("is_nullable")).isEqualTo("NO");
                assertThat(columns.getString("data_type")).isEqualTo("bigint");
                assertThat(columns.getString("column_default")).isNull();
            }
            try (var indexes = sql.executeQuery("""
                    SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'portfolio'
                    """)) {
                var definitions = new java.util.ArrayList<String>();
                while (indexes.next()) {
                    definitions.add(indexes.getString(1));
                }
                assertThat(definitions).anyMatch(index -> index.contains("USING btree (owner_id")
                        && !index.startsWith("CREATE UNIQUE INDEX"));
            }
        }
    }

    @Test
    void rejectsInsertWithoutOwner() throws SQLException {
        try (var db = connect("public"); var sql = db.createStatement()) {
            SQLException rejected = assertThrows(SQLException.class, () ->
                    sql.executeUpdate("INSERT INTO portfolio (name, base_currency) VALUES ('unowned', 'RUB')"));
            assertThat(rejected.getSQLState()).isEqualTo("23502");
        }
    }

    @Test
    void rejectsUnknownOwnerAndAllowsTwoPortfoliosForOneUser() throws SQLException {
        try (var db = connect("public"); var sql = db.createStatement()) {
            SQLException rejected = assertThrows(SQLException.class, () -> sql.executeUpdate("""
                    INSERT INTO portfolio (name, base_currency, owner_id) VALUES ('unknown owner', 'RUB', -1)
                    """));
            assertThat(rejected.getSQLState()).isEqualTo("23503");
            sql.executeUpdate("INSERT INTO users (email, password_hash) VALUES ('owner@example.test', 'fixture')");
            assertThat(sql.executeUpdate("""
                    INSERT INTO portfolio (name, base_currency, owner_id)
                    SELECT p.name, 'RUB', users.id
                    FROM users CROSS JOIN (VALUES ('first'), ('second')) AS p(name)
                    WHERE users.email = 'owner@example.test'
                    """)).isEqualTo(2);
        }
    }

    @Test
    void rejectsNonemptyV3WithoutDeletingOrAssigningRows() throws SQLException {
        flyway("legacy_v3", "3").migrate();
        try (var db = connect("legacy_v3"); var sql = db.createStatement()) {
            sql.executeUpdate("INSERT INTO users (email, password_hash) VALUES ('legacy@example.test', 'fixture')");
            sql.executeUpdate("INSERT INTO portfolio (name, base_currency) VALUES ('legacy row', 'RUB')");
            FlywayException rejected = assertThrows(FlywayException.class, () -> flyway("legacy_v3", "latest").migrate());
            assertThat(rejected).hasRootCauseInstanceOf(SQLException.class);
            try (var rows = sql.executeQuery("SELECT name, base_currency FROM portfolio")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("name")).isEqualTo("legacy row");
                assertThat(rows.getString("base_currency")).isEqualTo("RUB");
                assertThat(rows.next()).isFalse();
            }
            try (var columns = sql.executeQuery("""
                    SELECT count(*) FROM information_schema.columns
                    WHERE table_schema = 'legacy_v3' AND table_name = 'portfolio' AND column_name = 'owner_id'
                    """)) {
                assertThat(columns.next()).isTrue();
                assertThat(columns.getInt(1)).isZero();
            }
        }
    }

    private static Flyway flyway(String schema, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .schemas(schema).target(target).load();
    }

    private static Connection connect(String schema) throws SQLException {
        Connection connection = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        connection.setSchema(schema);
        return connection;
    }
}

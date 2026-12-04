-- Testcontainers roles for the actual Flyway grant set; never applied outside this fixture.
CREATE ROLE portfolio_runtime NOLOGIN;
CREATE ROLE market_runtime NOLOGIN;
GRANT USAGE ON SCHEMA public TO portfolio_runtime, market_runtime;

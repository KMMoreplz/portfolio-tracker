import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

// Run on the isolated network using the same JDBC driver and credential roles as the applications.
class RoleProbe {
    private static final String PREFIX = "jdbc:postgresql://postgres:5432/";
    public static void main(String[] args) throws Exception {
        try (var p = connect("portfolio_runtime", "PORTFOLIO_RUNTIME_PASSWORD");
             var m = connect("market_runtime", "MARKET_RUNTIME_PASSWORD");
             var pm = connect("portfolio_migrator", "PORTFOLIO_MIGRATOR_PASSWORD");
             var mm = connect("market_migrator", "MARKET_MIGRATOR_PASSWORD")) {
            for (var c : new Connection[]{p, m, pm, mm}) {
                ok(c, "role-flags", "SELECT NOT (rolsuper OR rolinherit OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls) FROM pg_roles WHERE rolname = current_user");
                ok(c, "no-memberships", "SELECT NOT EXISTS (SELECT 1 FROM pg_auth_members a JOIN pg_roles r ON r.oid=a.member WHERE r.rolname=current_user)");
                ok(c, "public-db-acl", "SELECT NOT EXISTS (SELECT 1 FROM pg_database d, aclexplode(d.datacl) a WHERE d.datname IN (current_database(), 'postgres', 'template1') AND a.grantee=0)");
                ok(c, "public-schema-acl", "SELECT NOT EXISTS (SELECT 1 FROM pg_namespace n, aclexplode(n.nspacl) a WHERE n.nspname IN ('public','market_data') AND a.grantee=0)");
                ok(c, "public-relations-acl", "SELECT NOT EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace, aclexplode(c.relacl) a WHERE n.nspname IN ('public','market_data') AND a.grantee=0)");
                deny(c, "schema-create", "CREATE SCHEMA invalid_e14");
                deny(c, "temp-create", "CREATE TEMP TABLE invalid_e14 (i int)");
            }
            own(p, "public", "portfolio_migrator");
            own(m, "market_data", "market_migrator");
            ok(m, "ticker-catalog-visible", "SELECT to_regclass('public.position') IS NOT NULL AND EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema='public' AND table_name='position')");
            ok(m, "exact-ticker-grant", "SELECT has_column_privilege(current_user,'public.position','ticker','SELECT') AND NOT has_table_privilege(current_user,'public.position','SELECT') AND NOT has_column_privilege(current_user,'public.position','quantity','SELECT')");
            ok(m, "cross-distinct-ticker", "SELECT 'PORTTEST' IN (SELECT DISTINCT ticker FROM public.position)");
            for (String field : new String[]{"portfolio_id","quantity","average_price","instrument_name","currency","updated_at","id"}) {
                deny(m, "cross-column-" + field, "SELECT " + field + " FROM public.position");
            }
            deny(m, "cross-users", "SELECT * FROM public.users");
            deny(m, "cross-ledger", "SELECT * FROM public.transactions");
            deny(m, "cross-legacy-quotes", "SELECT * FROM public.price_quotes");
            deny(m, "cross-update", "UPDATE public.position SET ticker='INVALID'");
            deny(m, "cross-insert", "INSERT INTO public.position(ticker) VALUES ('INVALID')");
            deny(m, "cross-delete", "DELETE FROM public.position");
            deny(m, "cross-sequence", "SELECT nextval('public.users_id_seq')");
            deny(p, "cross-market-read", "SELECT * FROM market_data.tracked_tickers");
            deny(p, "cross-market-write", "INSERT INTO market_data.tracked_tickers(ticker) VALUES ('INVALID')");
            deny(p, "cross-market-sequence", "SELECT nextval('market_data.price_quotes_id_seq')");
            deny(p, "flyway-read", "SELECT * FROM flyway_schema_history");
            deny(m, "flyway-read", "SELECT * FROM flyway_schema_history");
            deny(p, "flyway-write", "DELETE FROM flyway_schema_history");
            deny(m, "flyway-write", "DELETE FROM flyway_schema_history");
            deny(p, "create-table", "CREATE TABLE public.invalid_e14 (i int)");
            deny(m, "create-table", "CREATE TABLE market_data.invalid_e14 (i int)");
            deny(p, "alter-table", "ALTER TABLE public.position ADD COLUMN invalid_e14 int");
            deny(m, "alter-table", "ALTER TABLE market_data.price_quotes ADD COLUMN invalid_e14 int");
            deny(pm, "migrator-cross-ddl", "CREATE TABLE market_data.invalid_e14 (i int)");
            deny(mm, "migrator-cross-ddl", "CREATE TABLE public.invalid_e14 (i int)");
            ok(pm, "portfolio-flyway-versions", "SELECT count(*)=69 AND bool_and(success) FROM public.flyway_schema_history");
            ok(mm, "market-flyway-versions", "SELECT count(*)=17 AND bool_and(success) FROM market_data.flyway_schema_history");
            ok(p, "portfolio-runtime-read", "SELECT EXISTS(SELECT 1 FROM position WHERE ticker='PORTTEST')");
            ok(m, "market-runtime-read", "SELECT EXISTS(SELECT 1 FROM price_quotes WHERE ticker='PORTTEST')");
            deny(p, "users-email-update", "UPDATE users SET email='invalid@fixture.invalid'");
            deny(p, "users-password-update", "UPDATE users SET password_hash='invalid'");
            p.setAutoCommit(false);
            ok(p, "telegram-user-lock", "SELECT id > 0 FROM users WHERE email='e14-owner@fixture.invalid' FOR UPDATE");
            m.setAutoCommit(false);
            ok(p, "portfolio-serial-insert", "INSERT INTO users(email,password_hash) VALUES ('jdbc@fixture.invalid','synthetic-not-a-password') RETURNING id > 0");
            ok(m, "market-identity-insert", "INSERT INTO price_quotes (ticker, price, currency, quoted_at, source) VALUES ('SQLTEST',10,'RUB',now(),'fixture') RETURNING id > 0");
            p.rollback();
            m.rollback();
        }
    }

    private static void own(Connection c, String schema, String owner) throws SQLException {
        ok(c,"search-path", "SELECT current_schemas(true)=ARRAY['pg_catalog','" + schema + "']::name[]");
        ok(c,"schema-owner", "SELECT pg_get_userbyid(nspowner)='" + owner + "' FROM pg_namespace WHERE nspname='" + schema + "'");
        ok(c,"table-sequence-owners", "SELECT count(*) > 0 AND bool_and(pg_get_userbyid(relowner)='" + owner + "') FROM pg_class JOIN pg_namespace n ON n.oid=relnamespace WHERE n.nspname='" + schema + "' AND relkind IN ('r','S')");
    }

    private static Connection connect(String user, String password) throws SQLException {
        return DriverManager.getConnection(PREFIX + "portfolio_prod", user, System.getenv(password));
    }

    private static void ok(Connection c, String label, String sql) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) {
            if (!r.next() || !r.getBoolean(1)) throw new AssertionError(label);
        }
        System.out.println(c.getMetaData().getUserName() + " " + label + " OK");
    }

    private static void deny(Connection c, String label, String sql) throws SQLException {
        try (var s = c.createStatement()) {
            s.execute(sql);
            throw new AssertionError(label + " unexpectedly allowed");
        } catch (SQLException e) {
            if (!"42501".equals(e.getSQLState())) throw e;
        }
        System.out.println(c.getMetaData().getUserName() + " " + label + " 42501");
    }
}

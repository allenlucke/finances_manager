package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V30 on a database that already has histories in it; see {@link BankKeyMigrationTest} for why. */
@DisplayName("V30 works out what earlier history files covered")
class HistoryCoverageMigrationTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate shared;
    @Value("${spring.datasource.url}") private String url;
    @Value("${spring.datasource.username}") private String username;
    @Value("${spring.datasource.password}") private String password;

    @Test
    void fromTheRowsEachFileAdded() {
        shared.execute("DROP DATABASE IF EXISTS before_v30");
        shared.execute("CREATE DATABASE before_v30");
        try {
            var source = new DriverManagerDataSource(
                url.replaceFirst("(//[^/]+/)[^?]+", "$1before_v30"), username, password);
            var flyway = Flyway.configure().dataSource(source).locations("classpath:db/migration")
                .repeatableSqlMigrationPrefix("no-views");
            flyway.target("29").load().migrate();
            var jdbc = new JdbcTemplate(source);

            long user = jdbc.queryForObject("INSERT INTO app_user (email, display_name, password_hash) "
                + "VALUES ('owner@finances.invalid', 'Owner', 'x') RETURNING id", Long.class);
            long books = jdbc.queryForObject("INSERT INTO ledger_entity (user_id, name, kind) "
                + "VALUES (?, 'Home', 'personal') RETURNING id", Long.class, user);
            long one = account(jdbc, user, books, "Example brokerage");
            long two = account(jdbc, user, books, "Second brokerage");
            long bank = account(jdbc, user, books, "Everyday checking");

            // One file, two accounts, and a row that moved nothing at its start.
            long history = batch(jdbc, user);
            transaction(jdbc, user, one, history, "2025-01-02");
            movement(jdbc, user, one, history, "2025-01-05");
            movement(jdbc, user, two, history, "2025-03-30");
            // A bank statement is not a history of holdings.
            transaction(jdbc, user, bank, batch(jdbc, user), "2025-02-01");

            flyway.target("30").load().migrate();

            assertThat(jdbc.queryForList("SELECT account_id || ' ' || first_day || ' ' || last_day || ' ' || stated "
                + "FROM history_coverage ORDER BY account_id", String.class))
                .containsExactly(one + " 2025-01-02 2025-03-30 false", two + " 2025-01-02 2025-03-30 false");
        } finally {
            shared.execute("DROP DATABASE IF EXISTS before_v30 WITH (FORCE)");
        }
    }

    private static long account(JdbcTemplate jdbc, long user, long books, String name) {
        return jdbc.queryForObject("INSERT INTO account (user_id, ledger_entity_id, name, account_type) "
            + "VALUES (?, ?, ?, 'brokerage') RETURNING id", Long.class, user, books, name);
    }

    private static long batch(JdbcTemplate jdbc, long user) {
        return jdbc.queryForObject("INSERT INTO import_batch (user_id, source_format, status) "
            + "VALUES (?, 'csv', 'applied') RETURNING id", Long.class, user);
    }

    private static void transaction(JdbcTemplate jdbc, long user, long account, long batch, String day) {
        jdbc.update("INSERT INTO transaction (user_id, account_id, import_batch_id, transaction_date, amount, "
            + "direction, description, dedupe_key, source) VALUES (?, ?, ?, ?::date, 5, 'credit', 'MADE UP', "
            + "gen_random_uuid()::text, 'file_import')", user, account, batch, day);
    }

    private static void movement(JdbcTemplate jdbc, long user, long account, long batch, String day) {
        jdbc.update("INSERT INTO security_movement (user_id, account_id, import_batch_id, trade_date, kind, cash, "
            + "description, dedupe_key) VALUES (?, ?, ?, ?::date, 'cash', 5, 'MADE UP', gen_random_uuid()::text)",
            user, account, batch, day);
    }
}

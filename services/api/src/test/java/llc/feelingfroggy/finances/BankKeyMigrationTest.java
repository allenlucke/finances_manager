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

/**
 * V24 on books that already have rows in them. Every other test migrates an empty database, where
 * the statement that carries earlier matches over does nothing.
 */
@DisplayName("V24 keeps the bank's key for rows an import may already have recognised")
class BankKeyMigrationTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate shared;
    @Value("${spring.datasource.url}") private String url;
    @Value("${spring.datasource.username}") private String username;
    @Value("${spring.datasource.password}") private String password;

    @Test
    void carriesEarlierMatchesOver() {
        shared.execute("DROP DATABASE IF EXISTS before_v24");
        shared.execute("CREATE DATABASE before_v24");
        try {
            var source = new DriverManagerDataSource(
                url.replaceFirst("(//[^/]+/)[^?]+", "$1before_v24"), username, password);
            // Tables only. The views file is always today's, and it reads tables from after V24.
            var flyway = Flyway.configure().dataSource(source).locations("classpath:db/migration")
                .repeatableSqlMigrationPrefix("no-views");
            flyway.target("23").load().migrate();
            var jdbc = new JdbcTemplate(source);
            assertThat(jdbc.queryForObject("SELECT to_regclass('transaction_bank_key') IS NULL", Boolean.class)).isTrue();

            long user = jdbc.queryForObject("INSERT INTO app_user (email, display_name, password_hash) "
                + "VALUES ('owner@finances.invalid', 'Owner', 'x') RETURNING id", Long.class);
            long books = jdbc.queryForObject("INSERT INTO ledger_entity (user_id, name, kind) "
                + "VALUES (?, 'Home', 'personal') RETURNING id", Long.class, user);
            long card = account(jdbc, user, books, "Card");
            long other = account(jdbc, user, books, "Other card");

            row(jdbc, user, card, "typed-before", "manual", "2 days");
            row(jdbc, user, card, "typed-after", "manual", "0 days");
            row(jdbc, user, card, "from-the-bank", "file_import", "2 days");
            row(jdbc, user, other, "never-matched", "manual", "2 days");
            batch(jdbc, user, card, 3);
            batch(jdbc, user, other, 0);

            flyway.target("24").load().migrate();

            assertThat(jdbc.queryForList("SELECT dedupe_key FROM transaction_bank_key", String.class))
                .containsExactly("typed-before");
        } finally {
            shared.execute("DROP DATABASE IF EXISTS before_v24 WITH (FORCE)");
        }
    }

    private static long account(JdbcTemplate jdbc, long user, long books, String name) {
        return jdbc.queryForObject("INSERT INTO account (user_id, ledger_entity_id, name, account_type) "
            + "VALUES (?, ?, ?, 'credit_card') RETURNING id", Long.class, user, books, name);
    }

    private static void row(JdbcTemplate jdbc, long user, long account, String key, String source, String age) {
        jdbc.update("INSERT INTO transaction (user_id, account_id, transaction_date, amount, direction, "
            + "description, dedupe_key, source, created_at) "
            + "VALUES (?, ?, '2026-08-14', 5.75, 'debit', 'COFFEE', ?, ?, now() - ?::interval)",
            user, account, key, source, age);
    }

    /** A file brought in yesterday. */
    private static void batch(JdbcTemplate jdbc, long user, long account, int duplicates) {
        jdbc.update("INSERT INTO import_batch (user_id, account_id, source_format, status, duplicate_count, "
            + "started_at) VALUES (?, ?, 'csv', 'applied', ?, now() - interval '1 day')", user, account, duplicates);
    }
}

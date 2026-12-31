package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V54 on a database that has months of briefs already; see {@link BankKeyMigrationTest} for why. */
@DisplayName("V54 starts nobody with months of unread briefs")
class BriefReadMigrationTest extends PostgresIntegrationTest {

    private static final String NO_CHANNEL = "No notification channel is configured (NTFY_URL is blank).";

    @Autowired private JdbcTemplate shared;
    @Value("${spring.datasource.url}") private String url;
    @Value("${spring.datasource.username}") private String username;
    @Value("${spring.datasource.password}") private String password;

    @Test
    @DisplayName("what is older than three days counts as read, the last three days do not, and no channel stops being an error")
    void theLastThreeDays() {
        shared.execute("DROP DATABASE IF EXISTS before_v54");
        shared.execute("CREATE DATABASE before_v54");
        try {
            var source = new DriverManagerDataSource(
                url.replaceFirst("(//[^/]+/)[^?]+", "$1before_v54"), username, password);
            var flyway = Flyway.configure().dataSource(source).locations("classpath:db/migration")
                .repeatableSqlMigrationPrefix("no-views");
            flyway.target("53").load().migrate();
            var jdbc = new JdbcTemplate(source);
            long user = jdbc.queryForObject("INSERT INTO app_user (email, display_name, password_hash) "
                + "VALUES ('owner@finances.invalid', 'Owner', 'x') RETURNING id", Long.class);
            long security = jdbc.queryForObject(
                "INSERT INTO security (user_id, symbol) VALUES (?, 'AAPL') RETURNING id", Long.class, user);
            long alert = jdbc.queryForObject("INSERT INTO price_alert (user_id, security_id, rule, threshold) "
                + "VALUES (?, ?, 'above', 100) RETURNING id", Long.class, user, security);
            for (String ago : List.of("73 hours", "71 hours")) {
                jdbc.update("INSERT INTO digest_run (user_id, for_date, ran_at, items, sent, delivery_error, body) "
                    + "VALUES (?, current_date, now() - ?::interval, 1, false, ?, 'x')", user, ago, NO_CHANNEL);
                jdbc.update("INSERT INTO alert_event (user_id, alert_id, fired_at, message, delivery_error) "
                    + "VALUES (?, ?, now() - ?::interval, 'x', ?)", user, alert, ago,
                    ago.startsWith("73") ? NO_CHANNEL : "ntfy answered 502");
                jdbc.update("INSERT INTO unusual_move_notice (user_id, security_id, for_date, message, sent_at) "
                    + "VALUES (?, ?, current_date - ?, 'x', now() - ?::interval)", user, security,
                    ago.startsWith("73") ? 3 : 2, ago);
            }

            flyway.target("54").load().migrate();

            for (String table : List.of("digest_run", "alert_event", "unusual_move_notice")) {
                assertThat(jdbc.queryForList("SELECT read_at IS NOT NULL FROM " + table + " ORDER BY id",
                    Boolean.class)).as(table).containsExactly(true, false);
            }
            assertThat(jdbc.queryForList("SELECT no_channel AND delivery_error IS NULL FROM digest_run ORDER BY id",
                Boolean.class)).containsExactly(true, true);
            // A channel that failed is still a failure, in its own words.
            assertThat(jdbc.queryForList("SELECT no_channel || ' ' || coalesce(delivery_error, 'none') "
                + "FROM alert_event ORDER BY id", String.class)).containsExactly("true none", "false ntfy answered 502");
        } finally {
            shared.execute("DROP DATABASE IF EXISTS before_v54 WITH (FORCE)");
        }
    }
}

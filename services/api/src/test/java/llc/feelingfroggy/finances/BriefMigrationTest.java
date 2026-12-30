package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalTime;
import java.util.function.Consumer;
import llc.feelingfroggy.finances.service.NoticePreferences;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V47 on a database where people have set a time already; see {@link BankKeyMigrationTest} for why. */
@DisplayName("V47 keeps the one time a person had as the first of three")
class BriefMigrationTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate shared;
    @Value("${spring.datasource.url}") private String url;
    @Value("${spring.datasource.username}") private String username;
    @Value("${spring.datasource.password}") private String password;

    @Test
    @DisplayName("a quarter past six stays, with noon and 4:30 after it, and the day already spoken for is the first's")
    void keepsTheirTime() {
        migrated("06:15", jdbc -> {
            var kept = new NoticePreferences(jdbc).of(user(jdbc));
            assertThat(kept.briefs()).containsExactly(
                new NoticePreferences.Slot(1, LocalTime.of(6, 15), true),
                new NoticePreferences.Slot(2, LocalTime.of(12, 0), true),
                new NoticePreferences.Slot(3, LocalTime.of(16, 30), true));
            assertThat(kept.alertCap()).isEqualTo(3);
            // A timed run and a test send on one day.
            assertThat(jdbc.queryForList("SELECT coalesce(slot::text, 'asked') FROM digest_run ORDER BY id",
                String.class)).containsExactly("1", "asked");
            // Somebody who never set one has the three defaults.
            jdbc.update("DELETE FROM notice_preference");
            assertThat(new NoticePreferences(jdbc).of(user(jdbc)).briefs()).extracting(NoticePreferences.Slot::at)
                .containsExactly(LocalTime.of(8, 30), LocalTime.of(12, 0), LocalTime.of(16, 30));
        });
    }

    @Test
    @DisplayName("somebody whose one time was noon is not sent two at noon")
    void neverTwoAtOnce() {
        migrated("12:00", jdbc -> assertThat(new NoticePreferences(jdbc).of(user(jdbc)).briefs())
            .extracting(NoticePreferences.Slot::on).containsExactly(true, false, true));
    }

    private void migrated(String time, Consumer<JdbcTemplate> check) {
        shared.execute("DROP DATABASE IF EXISTS before_v47");
        shared.execute("CREATE DATABASE before_v47");
        try {
            var source = new DriverManagerDataSource(
                url.replaceFirst("(//[^/]+/)[^?]+", "$1before_v47"), username, password);
            var flyway = Flyway.configure().dataSource(source).locations("classpath:db/migration")
                .repeatableSqlMigrationPrefix("no-views");
            flyway.target("46").load().migrate();
            var jdbc = new JdbcTemplate(source);
            jdbc.update("INSERT INTO app_user (email, display_name, password_hash) "
                + "VALUES ('owner@finances.invalid', 'Owner', 'x')");
            jdbc.update("INSERT INTO notice_preference (user_id, digest_time) VALUES (?, ?::time)", user(jdbc), time);
            jdbc.update("INSERT INTO digest_run (user_id, for_date, manual, items, sent, body) VALUES "
                + "(?, '2026-06-01', false, 1, true, 'x'), (?, '2026-06-01', true, 1, true, 'x')",
                user(jdbc), user(jdbc));

            flyway.target("47").load().migrate();

            check.accept(jdbc);
        } finally {
            shared.execute("DROP DATABASE IF EXISTS before_v47 WITH (FORCE)");
        }
    }

    private static long user(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT id FROM app_user", Long.class);
    }
}

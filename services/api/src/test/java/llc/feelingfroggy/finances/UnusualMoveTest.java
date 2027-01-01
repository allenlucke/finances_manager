package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.MathContext;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.service.BriefService;
import llc.feelingfroggy.finances.service.DigestService;
import llc.feelingfroggy.finances.service.EventStudyService;
import llc.feelingfroggy.finances.service.FilingService;
import llc.feelingfroggy.finances.service.Interruptions;
import llc.feelingfroggy.finances.service.JournalService;
import llc.feelingfroggy.finances.service.NoticePreferences;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.service.OptionWatchService;
import llc.feelingfroggy.finances.service.SymbolNames;
import llc.feelingfroggy.finances.service.SymbolProfileService;
import llc.feelingfroggy.finances.service.UnusualMoveNotices;
import llc.feelingfroggy.finances.service.UnusualMoveService;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.MovedClock;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * A move ranked against a share's own (M13c), over histories made so that the answer is known. Tuesday,
 * June 2, 2026.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("An unusual move for this share")
class UnusualMoveTest extends PostgresIntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 6, 2);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private JournalService journal;
    @Autowired private DigestService digest;
    @Autowired private NoticePreferences preferences;
    @Autowired private FilingService filings;
    @Autowired private SymbolProfileService profiles;
    @Autowired private OptionWatchService options;
    @Autowired private EventStudyService studies;
    @Autowired private PlatformTransactionManager transactions;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private final Notifier notifier = mock(Notifier.class);
    private final MovedClock clock = new MovedClock();
    private ApiClient api;
    private UnusualMoveService unusual;
    private UnusualMoveNotices notices;
    private BriefService briefs;
    private long user;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        when(notifier.configured()).thenReturn(true);
        unusual = new UnusualMoveService(jdbc, clock);
        notices = new UnusualMoveNotices(unusual, new Interruptions(preferences, jdbc, clock), notifier, jdbc, clock,
            new SymbolNames(jdbc));
        briefs = new BriefService(jdbc, digest, preferences, notifier, clock, transactions, unusual, filings, profiles,
            studies, options, journal, new SymbolNames(jdbc));
        clock.at(DAY, "11:00");
    }

    // ---------- made-up histories ----------

    private long watched(String symbol) {
        long id = jdbc.queryForObject("""
            INSERT INTO security (user_id, symbol) VALUES (?, ?)
            ON CONFLICT (user_id, symbol) DO UPDATE SET symbol = EXCLUDED.symbol RETURNING id
            """, Long.class, user, symbol);
        jdbc.update("INSERT INTO watchlist (user_id, security_id) VALUES (?, ?) ON CONFLICT DO NOTHING", user, id);
        return id;
    }

    /**
     * Closes on the weekdays up to the day before, each moving by the percent given: up and then down, so the
     * price stays where it is and only the size matters.
     */
    private void history(long security, List<String> percents) {
        var days = new ArrayList<LocalDate>();
        for (LocalDate d = DAY.minusDays(1); days.size() <= percents.size(); d = d.minusDays(1)) {
            if (d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY) {
                days.addFirst(d);
            }
        }
        var price = new BigDecimal("1000");
        var rows = new ArrayList<Object[]>();
        for (int i = 0; i < days.size(); i++) {
            if (i > 0) {
                BigDecimal move = new BigDecimal(percents.get(i - 1)).movePointLeft(2);
                price = price.multiply(BigDecimal.ONE.add(i % 2 == 0 ? move.negate() : move), MathContext.DECIMAL64);
            }
            rows.add(new Object[] {user, security, Date.valueOf(days.get(i)), price});
        }
        jdbc.batchUpdate("INSERT INTO daily_close (user_id, security_id, close_date, close, split_factor, source) "
            + "VALUES (?, ?, ?, ?, 1, 'alpaca')", rows);
    }

    /** {@code small} days of 1% and {@code large} of 8%. */
    private static List<String> days(int small, int large) {
        var all = new ArrayList<String>();
        for (int i = 0; i < small + large; i++) {
            all.add(i < large ? "8" : "1");
        }
        return all;
    }

    private void trade(long security, String price, String previous, String time) {
        jdbc.update("""
            INSERT INTO quote (user_id, security_id, as_of, price, previous_close, fetched_at, source)
            VALUES (?, ?, ?, ?::numeric, ?::numeric, ?, 'alpaca')
            """, user, security, Timestamp.from(MovedClock.moment(DAY, time)), price, previous,
            Timestamp.from(MovedClock.moment(DAY, time)));
    }

    private void actionsChecked(long security, String splits) {
        jdbc.update("""
            INSERT INTO symbol_profile (user_id, security_id, part, answer, answered_at, ask_again_at)
            VALUES (?, ?, 'actions', ('{"outcome":"found","source":"alpaca","dividends":[],"splits":' || ? || '}')::jsonb, ?, now())
            """, user, security, splits, Timestamp.from(MovedClock.moment(DAY, "08:00")));
    }

    // ---------- the rule ----------

    @Test
    @DisplayName("the sentence has the move, the sessions and how many moved more")
    void theSentence() {
        long nvda = watched("NVDA");
        // 493 days of 1% and 7 of 8%: 93.8 from 100 is a fall of 6.2%, larger than 98.6% of them.
        history(nvda, days(493, 7));
        trade(nvda, "93.80", "100", "10:55");
        var v = unusual.of(nvda);
        assertThat(v.outcome()).isEqualTo("unusual");
        assertThat(v.says()).isEqualTo("NVDA fell 6.2% today. In the 500 sessions kept, only 7 days moved more.");

        // The next day it is said of its own day.
        clock.at(DAY.plusDays(1), "08:00");
        assertThat(unusual.of(nvda).says()).startsWith("NVDA fell 6.2% on Jun 2, 2026.");
    }

    @Test
    @DisplayName("larger than exactly 97.5% of its days is unusual, and larger than one day fewer is not")
    void theBoundary() {
        long in = watched("AAPL");
        long out = watched("MSFT");
        // 200 sessions: 195 is 97.5% of them, and 194 is 97.0%.
        history(in, days(195, 5));
        history(out, days(194, 6));
        trade(in, "105", "100", "10:55");
        trade(out, "105", "100", "10:55");
        assertThat(unusual.of(in).says()).isEqualTo("AAPL rose 5.0% today. In the 200 sessions kept, only 5 days moved more.");
        assertThat(unusual.of(out).outcome()).isEqualTo("usual");
        assertThat(unusual.of(out).says()).isNull();
    }

    @Test
    @DisplayName("only the last 500 sessions count, and a day as large as this one did not move less")
    void theWindow() {
        long nvda = watched("NVDA");
        // The oldest 20 days are the large ones, and they are outside the last 500.
        history(nvda, days(500, 20));
        trade(nvda, "102", "100", "10:55");
        assertThat(unusual.of(nvda).says()).endsWith("In the 500 sessions kept, no day moved more.");
        // Its own close, once kept, is not one of the days it is ranked against.
        jdbc.update("INSERT INTO daily_close (user_id, security_id, close_date, close, split_factor, source) "
            + "VALUES (?, ?, ?, 5000, 1, 'alpaca')", user, nvda, DAY);
        assertThat(unusual.of(nvda).says()).endsWith("no day moved more.");

        long still = watched("BND");
        history(still, days(150, 0).stream().map(d -> "0").toList());
        trade(still, "100", "100", "10:55");
        assertThat(unusual.of(still).outcome()).isEqualTo("usual");
    }

    @Test
    @DisplayName("119 closes are not enough and 120 are, and only the symbol's page says so")
    void enoughHistory() {
        long few = watched("AAPL");
        long enough = watched("MSFT");
        history(few, days(118, 0));
        history(enough, days(119, 0));
        trade(few, "109", "100", "10:55");
        trade(enough, "109", "100", "10:55");
        assertThat(unusual.of(enough).says()).isEqualTo("MSFT rose 9.0% today. In the 119 sessions kept, no day moved more.");
        assertThat(unusual.of(few).outcome()).isEqualTo("not_enough_history");
        assertThat(unusual.of(few).says()).startsWith("119 closing prices are kept from before that day, and 120 are needed");

        clock.at(DAY, "12:00");
        var brief = briefs.send(user, null).body();
        assertThat(brief).endsWith("• AAPL +9.00% to $109.00 (Jun 2, 2026, 10:55 AM)")
            .contains("• MSFT +9.00% to $109.00 (Jun 2, 2026, 10:55 AM). In the 119 sessions kept, no day moved more.")
            .doesNotContain("closing prices are kept").doesNotContain("needed");

        var page = api.get("/api/v1/market/symbols/prices?symbol=AAPL").json().get("move");
        assertThat(page.get("outcome").asString()).isEqualTo("not_enough_history");
        assertThat(page.get("says").asString()).contains("120 are needed");
    }

    // ---------- splits ----------

    @Test
    @DisplayName("a split inside the days is taken out of its move, and one nobody spoke of leaves the share out")
    void splitInside() {
        long nvda = watched("NVDA");
        history(nvda, days(200, 0));
        // Ten for one half way: every price from then on is a tenth.
        LocalDate split = DAY.minusDays(100);
        while (split.getDayOfWeek().getValue() > 5) {
            split = split.plusDays(1);
        }
        jdbc.update("UPDATE daily_close SET close = close / 10 WHERE close_date >= ?", split);
        jdbc.update("UPDATE daily_close SET split_factor = 10 WHERE close_date = ?", split);
        trade(nvda, "102", "100", "10:55");
        // Read unadjusted that day would be a fall of 90%, and one day would have moved more.
        assertThat(unusual.of(nvda).says()).endsWith("In the 200 sessions kept, no day moved more.");

        jdbc.update("UPDATE daily_close SET split_factor = NULL WHERE close_date = ?", split);
        assertThat(unusual.of(nvda).outcome()).isEqualTo("split");
        assertThat(unusual.of(nvda).says()).contains("did not say whether it split");
        clock.at(DAY, "12:00");
        assertThat(briefs.send(user, null).body()).contains("NVDA +2.00%").doesNotContain("sessions")
            .doesNotContain("split");
    }

    @Test
    @DisplayName("a split today is not a fall, and a fall as large as one waits until somebody has said")
    void splitToday() {
        long nvda = watched("NVDA");
        history(nvda, days(200, 0));
        trade(nvda, "50", "100", "10:55");
        assertThat(unusual.of(nvda).says()).contains("nobody has said yet whether it split on Jun 2, 2026");

        actionsChecked(nvda, "[{\"exDate\":\"2026-06-02\",\"oldShares\":1,\"newShares\":2}]");
        assertThat(unusual.of(nvda).says()).startsWith("It split on Jun 2, 2026");

        jdbc.update("DELETE FROM symbol_profile");
        actionsChecked(nvda, "[]");
        assertThat(unusual.of(nvda).says()).startsWith("NVDA fell 50.0% today.");
    }

    @Test
    @DisplayName("a move over a day nobody has is not a day's move")
    void aMissingDay() {
        long nvda = watched("NVDA");
        history(nvda, days(121, 0));
        LocalDate gap = LocalDate.of(2026, 5, 20);
        jdbc.update("UPDATE daily_close SET close = close * 3 WHERE close_date > ?", gap);
        jdbc.update("DELETE FROM daily_close WHERE close_date = ?", gap);
        jdbc.update("""
            INSERT INTO close_backfill (user_id, security_id, outcome, covered_from, covered_to, missing, ask_again_at)
            VALUES (?, ?, 'found', '2025-01-01', '2026-06-01', '{2026-05-20}', now())
            """, user, nvda);
        trade(nvda, "102", "100", "10:55");
        // 122 closes less one are 120 moves, and the one over the gap is not counted: 119.
        assertThat(unusual.of(nvda).says()).endsWith("In the 119 sessions kept, no day moved more.");
    }

    @Test
    @DisplayName("a coin, a fund's one price a day and a share with no close before are not ranked")
    void notRanked() {
        for (String symbol : List.of("BTC/USD", "VTI", "AAPL")) {
            long id = watched(symbol);
            history(id, days(200, 0));
            trade(id, "110", "AAPL".equals(symbol) ? null : "100", "10:55");
        }
        jdbc.update("UPDATE quote SET close_date = ? WHERE security_id = ?", DAY, watched("VTI"));
        for (String symbol : List.of("BTC/USD", "VTI", "AAPL")) {
            assertThat(unusual.of(watched(symbol)).outcome()).as(symbol).isEqualTo("not_applicable");
        }
    }

    // ---------- said ----------

    @Test
    @DisplayName("a small move that is unusual for a quiet fund is named first, and the heading says why it is there")
    void smallAndUnusual() {
        long bnd = watched("BND");
        history(bnd, days(200, 0).stream().map(d -> "0.2").toList());
        trade(bnd, "101.2", "100", "10:55");
        long msft = watched("MSFT");
        trade(msft, "103", "100", "10:55");
        clock.at(DAY, "12:00");
        assertThat(briefs.send(user, null).body()).startsWith("""
            Moved 2.0% or more, or unusually for the share:
            • BND +1.20% to $101.20 (Jun 2, 2026, 10:55 AM). In the 200 sessions kept, no day moved more.
            • MSFT +3.00% to $103.00 (Jun 2, 2026, 10:55 AM)""");
    }

    @Test
    @DisplayName("one sent on its own has the share's name, and the symbol's own page does not repeat it")
    void named() {
        long nvda = watched("NVDA");
        jdbc.update("UPDATE security SET name = 'Example Chips, Inc. Common Stock' WHERE id = ?", nvda);
        history(nvda, days(200, 0));
        trade(nvda, "93.80", "100", "10:55");
        assertThat(notices.send(user)).isEqualTo(1);
        String said = "NVDA (Example Chips) fell 6.2% today. In the 200 sessions kept, no day moved more.";
        verify(notifier).send("Unusual move", said);
        assertThat(jdbc.queryForObject("SELECT message FROM unusual_move_notice", String.class)).isEqualTo(said);
        assertThat(unusual.of(nvda).says()).startsWith("NVDA fell 6.2% today.");
    }

    @Test
    @DisplayName("while the market is open one is sent on its own, once a share a day")
    void sentOnce() {
        long nvda = watched("NVDA");
        history(nvda, days(200, 0));
        trade(nvda, "93.80", "100", "10:55");
        assertThat(notices.send(user)).isEqualTo(1);
        verify(notifier).send("Unusual move", "NVDA fell 6.2% today. In the 200 sessions kept, no day moved more.");
        trade(nvda, "90", "100", "11:05");
        clock.at(DAY, "11:06");
        assertThat(notices.send(user)).isZero();
        verify(notifier, times(1)).send(eq("Unusual move"), anyString());
        verifyNoInteractions(marketData);
    }

    @Test
    @DisplayName("nothing is sent outside the session, of a price from before it, or of a fake one")
    void notSent() {
        long nvda = watched("NVDA");
        history(nvda, days(200, 0));
        trade(nvda, "93.80", "100", "08:00");
        // Half past eight here is the opening bell, and the trade is from before it.
        clock.at(DAY, "08:31");
        assertThat(notices.send(user)).isZero();
        trade(nvda, "93.80", "100", "14:59");
        clock.at(DAY, "15:00");
        assertThat(notices.send(user)).as("the closing bell").isZero();
        clock.at(DAY, "14:59");
        jdbc.update("UPDATE quote SET source = 'fake'");
        assertThat(notices.send(user)).isZero();
        // Nor is any of it kept, with no channel to send it to.
        when(notifier.configured()).thenReturn(false);
        assertThat(notices.send(user)).isZero();
        clock.at(DAY, "15:00");
        jdbc.update("UPDATE quote SET source = 'alpaca'");
        assertThat(notices.send(user)).isZero();
        verify(notifier, never()).send(anyString(), anyString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM unusual_move_notice", Integer.class)).isZero();
        when(notifier.configured()).thenReturn(true);
        clock.at(DAY, "14:59");
        assertThat(notices.send(user)).isEqualTo(1);
    }

    @Test
    @DisplayName("with no channel it is kept on the Briefs page, unread, once a share a day, and a channel set up later does not say it again")
    void keptHere() {
        long nvda = watched("NVDA");
        history(nvda, days(200, 0));
        trade(nvda, "93.80", "100", "10:55");
        when(notifier.configured()).thenReturn(false);

        assertThat(notices.send(user)).as("none was sent").isZero();

        var feed = api.get("/api/v1/briefs").json();
        assertThat(feed.get("total").asLong()).isEqualTo(1);
        assertThat(feed.get("unread").asLong()).isEqualTo(1);
        var entry = feed.get("entries").get(0);
        assertThat(entry.get("kind").asText()).isEqualTo("move");
        assertThat(entry.get("outcome").asText()).isEqualTo("kept_here");
        assertThat(entry.get("deliveryError").isNull()).isTrue();
        assertThat(entry.get("body").asText())
            .isEqualTo("NVDA fell 6.2% today. In the 200 sessions kept, no day moved more.");

        trade(nvda, "90", "100", "11:05");
        clock.at(DAY, "11:06");
        notices.send(user);
        when(notifier.configured()).thenReturn(true);
        assertThat(notices.send(user)).isZero();
        assertThat(api.get("/api/v1/briefs").json().get("total").asLong()).isEqualTo(1);
        verify(notifier, never()).send(anyString(), anyString());
    }

    @Test
    @DisplayName("one kept here is past no cap and uses none of it up")
    void keptHereIsNoInterruption() {
        for (String symbol : List.of("AAPL", "MSFT", "NVDA", "SPY", "VTI")) {
            long id = watched(symbol);
            history(id, days(200, 0));
            trade(id, "93.80", "100", "10:55");
        }
        when(notifier.configured()).thenReturn(false);
        notices.send(user);
        // Three a day may be sent, and all five are kept.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM unusual_move_notice WHERE no_channel", Integer.class))
            .isEqualTo(5);
        assertThat(new Interruptions(preferences, jdbc, clock).leftToday(user)).isEqualTo(3);
    }

    @Test
    @DisplayName("the next brief says what it would have said, whether or not the move was kept here first")
    void theBriefIsTheSame() {
        long nvda = watched("NVDA");
        history(nvda, days(200, 0));
        when(notifier.configured()).thenReturn(false);
        clock.at(DAY, "10:00");
        briefs.send(user, null);
        trade(nvda, "93.80", "100", "10:55");
        clock.at(DAY, "12:00");
        String without = briefs.send(user, null).body();
        jdbc.update("DELETE FROM digest_run WHERE id = (SELECT max(id) FROM digest_run)");

        clock.at(DAY, "11:00");
        notices.send(user);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM unusual_move_notice", Integer.class)).isEqualTo(1);
        clock.at(DAY, "12:00");
        String with = briefs.send(user, null).body();

        assertThat(with).isEqualTo(without).containsOnlyOnce("NVDA")
            .contains("• NVDA -6.20% to $93.80 (Jun 2, 2026, 10:55 AM). In the 200 sessions kept, no day moved more.");
        // And the one after it does not have it again.
        clock.at(DAY, "13:00");
        assertThat(briefs.send(user, null).body()).doesNotContain("NVDA");
    }

    @Test
    @DisplayName("it counts against the cap price alerts have, and one that failed is not tried every five minutes")
    void theCap() {
        for (String symbol : List.of("AAPL", "MSFT", "NVDA", "SPY", "VTI")) {
            long id = watched(symbol);
            history(id, days(200, 0));
            trade(id, "93.80", "100", "10:55");
        }
        long security = watched("AAPL");
        Long alert = jdbc.queryForObject("INSERT INTO price_alert (user_id, security_id, rule, threshold) "
            + "VALUES (?, ?, 'below', 95) RETURNING id", Long.class, user, security);
        jdbc.update("""
            INSERT INTO alert_event (user_id, alert_id, message, fired_at, delivered) VALUES (?, ?, 'made up', ?, true)
            """, user, alert, Timestamp.from(MovedClock.moment(DAY, "10:56")));
        // Three a day, and an alert was the first.
        assertThat(notices.send(user)).isEqualTo(2);
        assertThat(notices.send(user)).isZero();
        clearInvocations(notifier);

        jdbc.update("DELETE FROM unusual_move_notice");
        doThrow(new Notifier.NotificationFailed("ntfy answered 500")).when(notifier).send(anyString(), anyString());
        assertThat(notices.send(user)).isZero();
        verify(notifier, times(5)).send(anyString(), anyString());
        assertThat(jdbc.queryForList("SELECT DISTINCT delivery_error FROM unusual_move_notice", String.class))
            .containsExactly("ntfy answered 500");
        doNothing().when(notifier).send(anyString(), anyString());
        assertThat(notices.send(user)).isZero();
        verify(notifier, times(5)).send(anyString(), anyString());
    }
}

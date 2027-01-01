package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.repo.AlertEventRepository;
import llc.feelingfroggy.finances.repo.PriceAlertRepository;
import llc.feelingfroggy.finances.repo.QuoteRepository;
import llc.feelingfroggy.finances.repo.SecurityRepository;
import llc.feelingfroggy.finances.repo.WatchlistRepository;
import llc.feelingfroggy.finances.service.BriefService;
import llc.feelingfroggy.finances.service.DigestService;
import llc.feelingfroggy.finances.service.EventStudyService;
import llc.feelingfroggy.finances.service.FilingService;
import llc.feelingfroggy.finances.service.Interruptions;
import llc.feelingfroggy.finances.service.JournalService;
import llc.feelingfroggy.finances.service.MarketService;
import llc.feelingfroggy.finances.service.NoticePreferences;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.service.OfficialCloseService;
import llc.feelingfroggy.finances.service.OptionWatchService;
import llc.feelingfroggy.finances.service.PriceLookupService;
import llc.feelingfroggy.finances.service.SymbolNames;
import llc.feelingfroggy.finances.service.SymbolProfileService;
import llc.feelingfroggy.finances.service.UnusualMoveService;
import llc.feelingfroggy.finances.support.ApiClient;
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
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A day of briefs, worked by hand on a clock that is moved by hand (M13b).
 *
 * <p>The services under test are the real ones on that clock, built here so that no other context is
 * needed. Tuesday, June 2, 2026, in the app's zone: New York is an hour ahead.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Briefs, up to three a day")
class BriefTest extends PostgresIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("America/Chicago");
    private static final LocalDate DAY = LocalDate.of(2026, 6, 2);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private JournalService journal;
    @Autowired private DigestService digest;
    @Autowired private NoticePreferences preferences;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private MarketDataClient marketData;
    @Autowired private SecurityRepository securities;
    @Autowired private WatchlistRepository watchlist;
    @Autowired private QuoteRepository quotes;
    @Autowired private PriceAlertRepository alerts;
    @Autowired private AlertEventRepository events;
    @Autowired private PriceLookupService lookups;
    @Autowired private OfficialCloseService officialCloses;
    @Autowired private FilingService filings;
    @Autowired private SymbolProfileService profiles;
    @Autowired private OptionWatchService options;
    @Autowired private EventStudyService studies;
    @MockitoBean private Notifier notifier;
    @LocalServerPort private int port;

    private final MovedClock clock = new MovedClock();
    private ApiClient api;
    private BriefService briefs;
    private MarketService market;
    private long userId;
    private long entityId;

    /** What time it is, said by the test. */
    private static final class MovedClock extends Clock {
        private Instant now;

        @Override
        public ZoneId getZone() {
            return ZONE;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        userId = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        entityId = api.get("/api/v1/entities").json().get(0).get("id").asLong();
        when(notifier.configured()).thenReturn(true);
        briefs = new BriefService(jdbc, digest, preferences, notifier, clock, transactions,
            new UnusualMoveService(jdbc, clock), filings, profiles, studies, options, journal, new SymbolNames(jdbc));
        market = new MarketService(marketData, securities, watchlist, quotes, alerts, events, notifier, lookups,
            jdbc, clock, officialCloses, new Interruptions(preferences, jdbc, clock), new SymbolNames(jdbc));
        at(DAY, "06:00");
    }

    // ---------- the day, by hand ----------

    private static Instant moment(LocalDate day, String time) {
        return LocalDateTime.of(day, LocalTime.parse(time)).atZone(ZONE).toInstant();
    }

    private void at(LocalDate day, String time) {
        clock.now = moment(day, time);
    }

    /** What the timer does at this moment: the brief that is due, or null when none is. */
    private BriefService.Run tick() {
        return briefs.due(userId).map(slot -> briefs.send(userId, slot)).orElse(null);
    }

    private long security(String symbol) {
        return jdbc.queryForObject("""
            INSERT INTO security (user_id, symbol) VALUES (?, ?)
            ON CONFLICT (user_id, symbol) DO UPDATE SET symbol = EXCLUDED.symbol RETURNING id
            """, Long.class, userId, symbol);
    }

    private void watch(String... symbols) {
        for (String symbol : symbols) {
            jdbc.update("INSERT INTO watchlist (user_id, security_id) VALUES (?, ?)", userId, security(symbol));
        }
    }

    /** A trade at this time today, fetched as it was made. */
    private void trade(String symbol, String price, String previousClose, String time) {
        quote(symbol, price, previousClose, moment(DAY, time), moment(DAY, time), null, "alpaca");
    }

    private void quote(String symbol, String price, String previousClose, Instant asOf, Instant fetched,
                       LocalDate closeDate, String source) {
        jdbc.update("""
            INSERT INTO quote (user_id, security_id, as_of, price, previous_close, fetched_at, close_date, source)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """, userId, security(symbol), Timestamp.from(asOf), new BigDecimal(price),
            previousClose == null ? null : new BigDecimal(previousClose), Timestamp.from(fetched), closeDate, source);
    }

    private long account(long books, String name, String type) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", books, "name", name,
            "accountType", type)).json().get("id").asLong();
    }

    private void hold(long account, String symbol, String quantity, String value) {
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, market_value)
            VALUES (?, ?, ?, ?, ?, ?)
            """, userId, account, security(symbol), DAY.minusDays(1), new BigDecimal(quantity), new BigDecimal(value));
    }

    /** Something that needs a look, whatever the date is. */
    private void strategyInTrouble(String name) {
        jdbc.update("""
            INSERT INTO strategy (user_id, name, kind, security_id, timeframe, params, quantity, active, last_evaluation)
            VALUES (?, ?, 'sma_cross', ?, '1Day', '{}', 1, true, 'could not evaluate: no bars')
            """, userId, name, security("SPY"));
    }

    private static String trouble(String name) {
        return "Strategy \"" + name + "\" could not evaluate: no bars";
    }

    private void alertAbove(String symbol, String threshold) {
        jdbc.update("INSERT INTO price_alert (user_id, security_id, rule, threshold) VALUES (?, ?, 'above', ?)",
            userId, security(symbol), new BigDecimal(threshold));
    }

    private int evaluate() {
        return new TransactionTemplate(transactions).execute(s -> market.evaluateAlerts(userId));
    }

    private static List<String> lines(BriefService.Run run) {
        return run.body().lines().toList();
    }

    // ---------- when ----------

    @Test
    @DisplayName("three briefs go out, each once, at 8:30, noon and 4:30")
    void eachOnce() {
        strategyInTrouble("Cross");
        watch("NVDA");

        at(DAY, "08:29");
        assertThat(tick()).isNull();
        at(DAY, "08:31");
        var first = tick();
        assertThat(first.slot()).isEqualTo(1);
        assertThat(first.slotTime()).isEqualTo(LocalTime.of(8, 30));
        assertThat(first.sent()).isTrue();
        assertThat(tick()).isNull();
        at(DAY, "11:59");
        assertThat(tick()).isNull();

        trade("NVDA", "102.40", "100", "11:55");
        at(DAY, "12:00");
        assertThat(tick().slot()).isEqualTo(2);
        assertThat(tick()).isNull();

        trade("NVDA", "103.00", "100", "14:59");
        at(DAY, "16:40");
        assertThat(tick().slot()).isEqualTo(3);
        at(DAY, "23:59");
        assertThat(tick()).isNull();

        verify(notifier).send(eq("Finances, 8:30 AM brief"), anyString());
        verify(notifier).send(eq("Finances, 12:00 PM brief"), anyString());
        verify(notifier).send(eq("Finances, 4:30 PM brief"), anyString());
        assertThat(briefs.runs(userId, 10)).extracting(BriefService.Run::slot).containsExactly(3, 2, 1);

        at(DAY.plusDays(1), "08:30");
        assertThat(tick().slot()).isEqualTo(1);
    }

    @Test
    @DisplayName("a brief that is turned off does not go out, and an app that was off sends only the latest one due")
    void offAndMissed() {
        strategyInTrouble("Cross");
        var said = api.putJson("/api/v1/digest/settings", Map.of("briefs", List.of(Map.of("slot", 2, "on", false))));
        assertThat(said.json().get("briefs").get(1).get("on").asBoolean()).isFalse();
        // Its time is kept for when it is turned on again, and the others did not change.
        assertThat(said.json().get("briefs").get(1).get("at").asText()).isEqualTo("12:00:00");
        assertThat(said.json().get("briefs").get(0).get("on").asBoolean()).isTrue();

        at(DAY, "08:30");
        assertThat(tick().slot()).isEqualTo(1);
        at(DAY, "12:30");
        assertThat(tick()).isNull();
        at(DAY, "16:30");
        assertThat(tick().slot()).isEqualTo(3);

        // Started at five the next day: the last one, and not three at once.
        at(DAY.plusDays(1), "17:00");
        assertThat(tick().slot()).isEqualTo(3);
        assertThat(tick()).isNull();

        api.putJson("/api/v1/digest/settings", Map.of("digestEnabled", false));
        at(DAY.plusDays(2), "17:00");
        assertThat(tick()).isNull();
    }

    @Test
    @DisplayName("two briefs at one time are refused in words, and so is a cap that is not one")
    void refused() {
        var same = api.putJson("/api/v1/digest/settings", Map.of("briefs", List.of(Map.of("slot", 1, "at", "12:00"))));
        assertThat(same.status()).isEqualTo(422);
        assertThat(same.json().get("detail").asText()).contains("Two briefs are set for 12:00 PM");
        assertThat(api.putJson("/api/v1/digest/settings", Map.of("briefs", List.of(Map.of("slot", 4, "on", true))))
            .json().get("detail").asText()).contains("three briefs");
        assertThat(api.putJson("/api/v1/digest/settings", Map.of("alertCap", 51)).json().get("detail").asText())
            .contains("between 0 and 50");
        // Nothing was saved.
        assertThat(api.get("/api/v1/digest/settings").json().get("briefs").get(0).get("at").asText())
            .isEqualTo("08:30:00");
        assertThat(api.get("/api/v1/digest/settings").json().get("alertCap").asInt()).isEqualTo(3);
    }

    // ---------- the market ----------

    @Test
    @DisplayName("a share that moved 2.4% is named, one at 1.1% is counted, and no newer price is no market part")
    void moves() {
        watch("NVDA", "AAPL", "MSFT");
        long brokerage = account(entityId, "Example brokerage", "BROKERAGE");
        hold(brokerage, "NVDA", "100", "10000.00");
        hold(brokerage, "SPY", "10", "6000.00");
        trade("NVDA", "102.40", "100.00", "11:55");
        trade("AAPL", "1011.00", "1000.00", "11:56");
        trade("MSFT", "97.00", "100.00", "11:57");
        trade("SPY", "600.00", "600.00", "11:58");

        at(DAY, "12:00");
        var noon = tick();
        // By hand: 2.40 of 100 is 2.4%, 11 of 1,000 is 1.1%, 3 of 100 is 3%. NVDA is held and watched, once.
        assertThat(noon.body()).startsWith("""
            Moved 2.0% or more:
            • MSFT -3.00% to $97.00 (Jun 2, 2026, 11:57 AM)
            • NVDA +2.40% to $102.40 (Jun 2, 2026, 11:55 AM)
            2 others moved less than 2.0%.""");
        // Never what a holding is worth at a quote: 100 shares at 102.40.
        assertThat(noon.body()).doesNotContain("10,240").doesNotContain("10240");

        // Nothing was fetched since, so nothing is said of any of them.
        at(DAY, "16:30");
        assertThat(tick().body()).doesNotContain("moved").doesNotContain("Moved").doesNotContain("NVDA");
    }

    @Test
    @DisplayName("exactly 2.0% is named and a hair under is not, and a day of small moves is kept quiet")
    void smallMoves() {
        watch("AAPL", "NVDA");
        trade("AAPL", "101.99", "100.00", "11:55");
        at(DAY, "12:00");
        var quiet = tick();
        assertThat(quiet.body()).isEqualTo("Nothing new since the last brief.\n1 price moved less than 2.0%.");
        assertThat(quiet.sent()).isFalse();
        assertThat(quiet.deliveryError()).isNull();
        verify(notifier, never()).send(anyString(), anyString());

        trade("AAPL", "102.00", "100.00", "14:59");
        trade("NVDA", "50.00", null, "14:59");
        at(DAY, "16:30");
        assertThat(lines(tick())).containsExactly("Moved 2.0% or more:",
            "• AAPL +2.00% to $102.00 (Jun 2, 2026, 2:59 PM)", "1 has no earlier close to compare with.");
    }

    @Test
    @DisplayName("a close, a coin and a fake price each say what they are, and someone else's holding is not in it")
    void whatAPriceIs() {
        long theirs = api.postJson("/api/v1/entities", Map.of("name", "Held for a child", "kind", "held")).json()
            .get("id").asLong();
        hold(account(theirs, "Example custodial", "BROKERAGE"), "BND", "5", "350.00");
        trade("BND", "90.00", "70.00", "11:00");
        watch("VTI", "BTC/USD", "MSFT");
        at(DAY, "16:30");
        tick();

        // A fund's price for the day comes in the evening, dated to a bell that rang before the brief.
        quote("VTI", "306.00", "300.00", moment(DAY, "15:00"), moment(DAY, "19:00"), DAY, "tiingo");
        jdbc.update("""
            INSERT INTO quote (user_id, security_id, as_of, price, previous_close, previous_close_at, fetched_at, source)
            VALUES (?, ?, ?, 0.5123, 0.5, ?, ?, 'alpaca')
            """, userId, security("BTC/USD"), Timestamp.from(moment(DAY, "23:00")),
            Timestamp.from(moment(DAY, "19:00")), Timestamp.from(moment(DAY, "23:00")));
        quote("MSFT", "110.00", "100.00", moment(DAY, "17:00"), moment(DAY, "17:00"), null, "fake");

        at(DAY.plusDays(1), "08:30");
        var next = tick();
        assertThat(lines(next)).startsWith("Moved 2.0% or more:",
            "• MSFT +10.00% to $110.00 (Jun 2, 2026, 5:00 PM, a fake price)",
            "• BTC/USD +2.46% since Jun 2, 2026, 7:00 PM to $0.5123 (Jun 2, 2026, 11:00 PM)",
            "• VTI +2.00% that day to $306.00 (close of Jun 2, 2026)");
        assertThat(next.body()).doesNotContain("BND").doesNotContain("moved less");
    }

    @Test
    @DisplayName("the official close of a day the brief after the bell already told is not told again")
    void officialClose() {
        watch("NVDA");
        trade("NVDA", "102.40", "100.00", "14:59");
        at(DAY, "16:30");
        assertThat(tick().body()).contains("NVDA +2.40%");

        jdbc.update("""
            INSERT INTO official_close (user_id, security_id, close_date, as_of, price, previous_close, source)
            VALUES (?, ?, ?, ?, 102.45, 100, 'alpaca')
            """, userId, security("NVDA"), DAY, Timestamp.from(moment(DAY, "15:00")));
        at(DAY.plusDays(1), "08:30");
        assertThat(tick().body()).doesNotContain("NVDA");

        // With no brief since the bell, the close is news.
        jdbc.update("DELETE FROM digest_run");
        at(DAY.plusDays(1), "08:31");
        assertThat(tick().body()).contains("• NVDA +2.45% that day to $102.45 (close of Jun 2, 2026)");
    }

    // ---------- what needs a look ----------

    @Test
    @DisplayName("a new item is marked new in the next brief and counted in the one after, and then it is quiet")
    void newThenCounted() {
        strategyInTrouble("Cross");
        at(DAY, "08:30");
        // The first brief there is has nothing to compare with, so nothing in it is called new.
        assertThat(lines(tick())).containsExactly("Needs a look:", "• " + trouble("Cross"));

        strategyInTrouble("Breakout");
        at(DAY, "12:00");
        var noon = tick();
        assertThat(lines(noon)).containsExactly("Needs a look:", "• New: " + trouble("Breakout"),
            "1 other is still on the list.");
        assertThat(noon.items()).isEqualTo(2);

        at(DAY, "16:30");
        clearInvocations(notifier);
        var evening = tick();
        assertThat(lines(evening)).containsExactly("Nothing new since the last brief.",
            "2 things are still on the list of what needs a look.");
        assertThat(evening.sent()).isFalse();
        verify(notifier, never()).send(anyString(), anyString());

        // Asked for, it goes out all the same, and is none of the day's three.
        var asked = briefs.send(userId, null);
        assertThat(asked.sent()).isTrue();
        assertThat(asked.slot()).isNull();
        verify(notifier).send("Finances brief", evening.body());

        // And with "stay quiet" off, so does one with nothing new.
        api.putJson("/api/v1/digest/settings", Map.of("quietWhenEmpty", false));
        at(DAY.plusDays(1), "08:30");
        assertThat(tick().sent()).isTrue();
    }

    @Test
    @DisplayName("a long brief is cut at 12 lines with every part in it, and what is left out is counted")
    void twelveLines() {
        at(DAY, "08:30");
        briefs.send(userId, null);
        for (int i = 1; i <= 9; i++) {
            strategyInTrouble("Rule " + i);
            watch("AAA" + i);
            trade("AAA" + i, "110.00", "100.00", "11:0" + i);
        }
        alertAbove("AAA1", "105");
        at(DAY, "11:30");
        evaluate();
        at(DAY, "12:00");
        var lines = lines(tick());
        assertThat(lines).hasSize(12);
        // Headings 3, counts 2, one alert, so six lines to share: three each.
        assertThat(lines).contains("Moved 2.0% or more:", "6 more moved 2.0% or more.", "1 price alert fired:",
            "Needs a look:", "6 more are new.");
    }

    @Test
    @DisplayName("a brief no channel took is not the one the next is measured from")
    void notDelivered() {
        strategyInTrouble("Cross");
        watch("NVDA");
        at(DAY, "08:30");
        tick();
        strategyInTrouble("Breakout");
        trade("NVDA", "102.40", "100.00", "11:55");
        doThrow(new Notifier.NotificationFailed("Slack answered 500")).when(notifier).send(anyString(), anyString());
        at(DAY, "12:00");
        var failed = tick();
        assertThat(failed.sent()).isFalse();
        assertThat(failed.deliveryError()).isEqualTo("Slack answered 500");

        doNothing().when(notifier).send(anyString(), anyString());
        at(DAY, "16:30");
        assertThat(tick().body()).contains("• New: " + trouble("Breakout")).contains("NVDA +2.40%");

        // One channel took it and another did not: it was sent, and what failed is still said.
        strategyInTrouble("Reversion");
        doThrow(new Notifier.NotificationFailed("Slack answered 500; ntfy took it", true)).when(notifier)
            .send(anyString(), anyString());
        at(DAY.plusDays(1), "08:30");
        var partly = tick();
        assertThat(partly.sent()).isTrue();
        assertThat(partly.deliveryError()).contains("Slack answered 500");
    }

    @Test
    @DisplayName("with no channel set up a brief is kept here, which is no failure, and the next is measured from it")
    void keptHere() {
        when(notifier.configured()).thenReturn(false);
        strategyInTrouble("Cross");
        at(DAY, "08:30");
        var kept = tick();
        assertThat(kept.sent()).isFalse();
        assertThat(kept.noChannel()).isTrue();
        assertThat(kept.deliveryError()).isNull();
        assertThat(kept.unread()).isTrue();
        assertThat(jdbc.queryForObject("SELECT told FROM digest_run", Boolean.class)).isTrue();

        strategyInTrouble("Breakout");
        at(DAY, "12:00");
        assertThat(lines(tick())).containsExactly("Needs a look:", "• New: " + trouble("Breakout"),
            "1 other is still on the list.");

        // Nothing new is still something else than no channel, and is not waiting to be read.
        at(DAY, "16:30");
        var quiet = tick();
        assertThat(quiet.noChannel()).isFalse();
        assertThat(quiet.unread()).isFalse();
        assertThat(briefs.runs(userId, 10)).extracting(BriefService.Run::unread).containsExactly(false, true, true);
        verify(notifier, never()).send(anyString(), anyString());
    }

    // ---------- the cap ----------

    @Test
    @DisplayName("three alerts are sent on their own, the fourth is held, and the next brief names it")
    void theCap() {
        for (String symbol : List.of("AAPL", "MSFT", "NVDA", "SPY")) {
            alertAbove(symbol, "100");
        }
        at(DAY, "09:00");
        briefs.send(userId, null);
        clearInvocations(notifier);
        String[] times = {"10:01", "10:02", "10:03", "10:04"};
        String[] symbols = {"AAPL", "MSFT", "NVDA", "SPY"};
        for (int i = 0; i < 4; i++) {
            trade(symbols[i], "101.00", "100.50", times[i]);
            at(DAY, times[i]);
            assertThat(evaluate()).isEqualTo(1);
        }

        verify(notifier, times(3)).send(eq("Price alert"), anyString());
        verify(notifier, never()).send(any(), contains("SPY"));
        var held = api.get("/api/v1/market/alerts/events").json().get(0);
        assertThat(held.get("symbol").asText()).isEqualTo("SPY");
        assertThat(held.get("held").asBoolean()).isTrue();
        assertThat(held.get("delivered").asBoolean()).isFalse();
        assertThat(held.get("deliveryError").isNull()).isTrue();
        assertThat(held.get("briefedAt").isNull()).isTrue();

        at(DAY, "12:00");
        assertThat(lines(tick())).startsWith("4 price alerts fired, 1 of them held back until now:",
            "• SPY is above 100: 101 (Jun 2, 2026, 10:04 AM)", "• AAPL is above 100: 101 (Jun 2, 2026, 10:01 AM)");
        assertThat(api.get("/api/v1/market/alerts/events").json().get(0).get("briefedAt").isNull()).isFalse();
        // Said once.
        at(DAY, "16:30");
        assertThat(tick().body()).doesNotContain("alert");

        // Another day in the app's zone, another three.
        jdbc.update("UPDATE price_alert SET armed = true");
        clearInvocations(notifier);
        at(DAY.plusDays(1), "00:01");
        evaluate();
        verify(notifier, times(3)).send(eq("Price alert"), anyString());
    }

    @Test
    @DisplayName("a held alert is not counted as undelivered, and one that failed is")
    void heldIsNotAFailure() {
        api.putJson("/api/v1/digest/settings", Map.of("alertCap", 0));
        alertAbove("AAPL", "100");
        trade("AAPL", "101.00", "100.50", "10:00");
        // Today, because the list reads the app's own clock.
        clock.now = Instant.now();
        evaluate();
        verify(notifier, never()).send(anyString(), anyString());
        assertThat(api.get("/api/v1/digest/preview").json().toString()).doesNotContain("could not be delivered");

        api.putJson("/api/v1/digest/settings", Map.of("alertCap", 3));
        doThrow(new Notifier.NotificationFailed("ntfy answered 500")).when(notifier).send(anyString(), anyString());
        jdbc.update("UPDATE price_alert SET armed = true");
        evaluate();
        assertThat(api.get("/api/v1/digest/preview").json().toString())
            .contains("1 price alert fired in the last day but could not be delivered");
    }

    @Test
    @DisplayName("with every brief turned off there is nothing to hold an alert for, so it is sent")
    void nothingToHoldItFor() {
        api.putJson("/api/v1/digest/settings", Map.of("alertCap", 0, "briefs", List.of(Map.of("slot", 1, "on", false),
            Map.of("slot", 2, "on", false), Map.of("slot", 3, "on", false))));
        alertAbove("AAPL", "100");
        trade("AAPL", "101.00", "100.50", "10:00");
        at(DAY, "10:00");
        evaluate();
        verify(notifier).send(eq("Price alert"), contains("AAPL"));
    }

    // ---------- what a share is called ----------

    private void called(String symbol, String name) {
        jdbc.update("""
            INSERT INTO symbol_profile (user_id, security_id, part, answer, answered_at, ask_again_at)
            VALUES (?, ?, 'about', jsonb_build_object('outcome', 'found', 'source', 'alpaca', 'name', ?::text), now(), now())
            """, userId, security(symbol), name);
    }

    @Test
    @DisplayName("a share is named the first time a brief has it and is its ticker after that, and one with no name is its ticker")
    void namedOnce() {
        watch("AAPL", "NVDA", "BND");
        called("AAPL", "Apple Inc. Common Stock");
        called("BND", "Example Bond ETF");
        alertAbove("AAPL", "100");
        alertAbove("BND", "50");
        trade("AAPL", "105.00", "100.00", "11:55");
        trade("NVDA", "103.00", "100.00", "11:56");
        trade("BND", "50.50", "50.00", "11:57");
        at(DAY, "11:58");
        evaluate();
        verify(notifier).send("Price alert", "AAPL (Apple) is above 100: 105");
        verify(notifier).send("Price alert", "BND (Example Bond ETF) is above 50: 50.5");

        at(DAY, "12:00");
        var noon = tick();
        // BND moved 1% and is only counted there, so the alert is the first to have it.
        assertThat(lines(noon)).containsExactly("Moved 2.0% or more:",
            "• AAPL (Apple) +5.00% to $105.00 (Jun 2, 2026, 11:55 AM)",
            "• NVDA +3.00% to $103.00 (Jun 2, 2026, 11:56 AM)",
            "1 other moved less than 2.0%.",
            "2 price alerts fired:",
            "• AAPL is above 100: 105 (Jun 2, 2026, 11:58 AM)",
            "• BND (Example Bond ETF) is above 50: 50.5 (Jun 2, 2026, 11:58 AM)");
        assertThat(noon.names()).isEmpty();

        // Nothing is newer, so the names have made nothing new.
        at(DAY, "16:30");
        assertThat(tick().body()).isEqualTo("All quiet: nothing needs a look.");
    }

    @Test
    @DisplayName("a line that was cut does not use up the name, and the brief is still 12 lines")
    void namedAfterTheCut() {
        for (int i = 1; i <= 15; i++) {
            String symbol = "AAA" + (char) ('A' + i);
            watch(symbol);
            called(symbol, "Example " + i + " Corp. Common Stock");
            trade(symbol, i + 110 + ".00", "100.00", "11:00");
        }
        // The smallest move of them, which has no room among the moves.
        alertAbove("AAAB", "100");
        at(DAY, "11:30");
        evaluate();
        at(DAY, "12:00");
        var lines = lines(tick());
        assertThat(lines).hasSize(12).contains("• AAAB (Example 1) is above 100: 111 (Jun 2, 2026, 11:30 AM)");
        assertThat(lines).filteredOn(l -> l.contains("Example")).hasSize(9);
    }

    @Test
    @DisplayName("an item is the same item when its share gets a name: its key is not its words, and it is not new again")
    void sameItemWithAName() {
        hold(account(entityId, "Example brokerage", "BROKERAGE"), "AAPL", "10", "1000.00");
        jdbc.update("UPDATE security SET security_type = 'equity', type_said_by = 'person', type_said_at = now()");
        at(DAY, "08:30");
        assertThat(tick().body()).contains("• AAPL is 100.0% of the household's investments");
        called("AAPL", "Apple Inc. Common Stock");

        at(DAY, "12:00");
        assertThat(tick().body()).doesNotContain("New:").doesNotContain("AAPL").startsWith("Nothing new since the last brief.");
        assertThat(jdbc.queryForList("SELECT DISTINCT item_keys::text FROM digest_run", String.class)).singleElement()
            .asString().contains("concentration:" + security("AAPL")).doesNotContain("Apple");

        // With nothing to compare with it is said again, with its name.
        jdbc.update("DELETE FROM digest_run");
        at(DAY, "16:30");
        assertThat(tick().body()).contains("• AAPL (Apple) is 100.0% of the household's investments");
    }

    @Test
    @DisplayName("words a person typed that look like a ticker are left as they were typed")
    void typedWords() {
        watch("AAPL");
        called("AAPL", "Apple Inc. Common Stock");
        strategyInTrouble("AAPL cross");
        at(DAY, "08:30");
        assertThat(tick().body()).contains("• " + trouble("AAPL cross")).doesNotContain("Apple");
    }
}

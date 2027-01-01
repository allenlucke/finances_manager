package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.ResultsFilings;
import llc.feelingfroggy.finances.ai.MarketDataClient.WireFiling;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.service.BriefService;
import llc.feelingfroggy.finances.service.CloseHistoryService;
import llc.feelingfroggy.finances.service.DigestService;
import llc.feelingfroggy.finances.service.EventStudyService;
import llc.feelingfroggy.finances.service.EventStudyService.Horizon;
import llc.feelingfroggy.finances.service.EventStudyService.LeftOut;
import llc.feelingfroggy.finances.service.EventStudyService.Study;
import llc.feelingfroggy.finances.service.EventsRefused;
import llc.feelingfroggy.finances.service.EventsRefused.Refused;
import llc.feelingfroggy.finances.service.FilingService;
import llc.feelingfroggy.finances.service.JournalService;
import llc.feelingfroggy.finances.service.MarketEventService;
import llc.feelingfroggy.finances.service.MarketEventService.Row;
import llc.feelingfroggy.finances.service.MarketService;
import llc.feelingfroggy.finances.service.NoticePreferences;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.service.OptionWatchService;
import llc.feelingfroggy.finances.service.ResultsHistoryService;
import llc.feelingfroggy.finances.service.SymbolNames;
import llc.feelingfroggy.finances.service.SymbolProfileService;
import llc.feelingfroggy.finances.service.SymbolService;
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
 * What shares did after dated events (M13d), over closes made so that every answer is known. Every weekday
 * is a session here, and SPY is flat at 100 unless a test moves it. It is Friday, July 31, 2026.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Event studies")
class EventStudyTest extends PostgresIntegrationTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 7, 31);
    private static final LocalDate FIRST = LocalDate.of(2026, 1, 2);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private JournalService journal;
    @Autowired private MarketService market;
    @Autowired private SymbolService symbols;
    @Autowired private CloseHistoryService closeHistory;
    @Autowired private DigestService digest;
    @Autowired private NoticePreferences preferences;
    @Autowired private FilingService filings;
    @Autowired private SymbolProfileService profiles;
    @Autowired private OptionWatchService options;
    @Autowired private PlatformTransactionManager transactions;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private final Notifier notifier = mock(Notifier.class);
    private final MovedClock clock = new MovedClock();
    private ApiClient api;
    private MarketEventService events;
    private EventStudyService studies;
    private ResultsHistoryService older;
    private BriefService briefs;
    private long user;
    private int filed;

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
        events = new MarketEventService(jdbc, market, symbols, clock);
        older = new ResultsHistoryService(symbols, marketData, jdbc, clock, transactions);
        studies = new EventStudyService(jdbc, events, market, symbols, closeHistory, older, clock);
        briefs = new BriefService(jdbc, digest, preferences, notifier, clock, transactions,
            new UnusualMoveService(jdbc, clock), filings, profiles, studies, options, journal, new SymbolNames(jdbc));
        clock.at(TODAY, "12:00");
    }

    // ---------- made-up facts ----------

    private long security(String symbol) {
        return market.securityFor(user, symbol).getId();
    }

    private static List<LocalDate> weekdays(LocalDate from, LocalDate to) {
        return from.datesUntil(to.plusDays(1))
            .filter(d -> d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY).toList();
    }

    /** A close of 100 on every weekday up to yesterday. */
    private void flat(String... names) {
        flat(FIRST, TODAY.minusDays(1), names);
    }

    private void flat(LocalDate from, LocalDate to, String... names) {
        for (String symbol : names) {
            long id = security(symbol);
            jdbc.batchUpdate("INSERT INTO daily_close (user_id, security_id, close_date, close, split_factor, source) "
                + "VALUES (?, ?, ?, 100, 1, 'alpaca')", weekdays(from, to).stream()
                .map(d -> new Object[] {user, id, Date.valueOf(d)}).toList());
        }
    }

    private void close(String symbol, LocalDate day, String price) {
        assertThat(jdbc.update("UPDATE daily_close SET close = ? WHERE security_id = ? AND close_date = ?",
            new BigDecimal(price), security(symbol), Date.valueOf(day))).isOne();
    }

    private static LocalDate june(int day) {
        return LocalDate.of(2026, 6, day);
    }

    private static Row row(String symbol, LocalDate day, String timing, String direction) {
        return new Row(symbol, day.toString(), timing, "tv pick", "A. Host", direction, null, null);
    }

    private Study study(Row... rows) {
        long set = events.add(user, "Set " + jdbc.queryForObject("SELECT count(*) FROM event_set", Long.class),
            List.of(rows), "person").id();
        return studies.ofSet(user, set);
    }

    private static Horizon at(Study study, int sessions) {
        return study.horizons().stream().filter(h -> h.sessions() == sessions).findFirst().orElseThrow();
    }

    private static BigDecimal of(String figure) {
        return new BigDecimal(figure);
    }

    // ---------- day 0 ----------

    @Test
    @DisplayName("before and during the session are that day, after it and not known are the next, and a weekend is Monday")
    void dayZero() {
        flat("SPY", "AAPL");
        close("SPY", june(9), "110");
        close("AAPL", june(3), "110"); // Wednesday
        close("AAPL", june(4), "132");
        close("AAPL", june(5), "165");
        close("AAPL", june(8), "198"); // Monday
        close("AAPL", june(9), "297");

        for (String timing : List.of("before", "during")) {
            Horizon h = at(study(row("AAPL", june(3), timing, null)), 1);
            assertThat(h.fromDay0().excess().mean()).as("Wednesday's close to Thursday's").isEqualTo(of("20.00"));
            assertThat(h.fromBefore().excess().mean()).as("Tuesday's close to Thursday's").isEqualTo(of("32.00"));
        }
        for (String timing : new String[] {"after", null}) {
            Study s = study(row("AAPL", june(3), timing, null));
            assertThat(at(s, 1).fromDay0().excess().mean()).as("Thursday's to Friday's").isEqualTo(of("25.00"));
            assertThat(at(s, 1).fromBefore().excess().mean()).as("Wednesday's to Friday's").isEqualTo(of("50.00"));
            assertThat(s.cautions().stream().anyMatch(c -> c.equals("1 event has no time of day on record. It is taken "
                + "as after the close, so its day 0 is the next session."))).isEqualTo(timing == null);
        }
        for (Row monday : List.of(row("AAPL", june(6), "before", null), row("AAPL", june(7), null, null),
                row("AAPL", june(5), "after", null))) {
            Horizon h = at(study(monday), 1);
            // 50% and 80%, less the 10% SPY rose.
            assertThat(h.fromDay0().excess().mean()).isEqualTo(of("40.00"));
            assertThat(h.fromDay0().share().mean()).isEqualTo(of("50.00"));
            assertThat(h.fromDay0().market().mean()).isEqualTo(of("10.00"));
            assertThat(h.fromBefore().excess().mean()).isEqualTo(of("70.00"));
        }
    }

    // ---------- the figures ----------

    @Test
    @DisplayName("mean, median, counts, best, worst and t, worked by hand on four events")
    void byHand() {
        flat("SPY", "AAPL", "MSFT", "NVDA", "VTI");
        List<String> names = List.of("AAPL", "MSFT", "NVDA", "VTI");
        for (int i = 0; i < 4; i++) {
            close(names.get(i), june(4), List.of("101", "102", "103", "106").get(i));
            close(names.get(i), june(10), List.of("101", "102", "103", "98").get(i));
        }
        Study s = study(names.stream().map(n -> row(n, june(3), "before", null)).toArray(Row[]::new));

        // 1, 2, 3 and 6: mean 3, spread the root of 14/3, over the root of 4: t is 3 / 1.0801.
        var one = at(s, 1).fromDay0();
        assertThat(one.excess()).isEqualTo(new EventStudyService.Stats(of("3.00"), of("2.50"), 4, of("6.00"), of("1.00")));
        assertThat(one.t()).isEqualTo(of("2.78"));
        assertThat(one.chance()).isEqualTo("Over 4 events, this is unlikely to be chance alone.");
        // 1, 2, 3 and -2: mean 1, the same spread, t is 1 / 1.0801.
        var five = at(s, 5).fromDay0();
        assertThat(five.excess()).isEqualTo(new EventStudyService.Stats(of("1.00"), of("1.50"), 3, of("3.00"), of("-2.00")));
        assertThat(five.t()).isEqualTo(of("0.93"));
        assertThat(five.chance()).isEqualTo("Over 4 events, this could easily be chance.");
        assertThat(s.says()).isEqualTo("From the close of day 0, the 4 cases studied moved 1.00% more than the market "
            + "over the next 5 sessions on average, which could easily be chance.");
        // Nothing moved at 20, so there is no spread and no t.
        assertThat(at(s, 20).fromDay0().t()).isNull();
        assertThat(at(s, 20).fromDay0().chance()).isEqualTo("Over 4 events there is nothing to test it against.");
        assertThat(at(s, 1).earlier()).isNull();

        assertThat(s.cautions()).startsWith(
            "Too few to say: 4 events 1 session after, 4 events 5 sessions after, 4 events 20 sessions after. "
                + "Under 30 events, an average is mostly luck.",
            "The 4 events counted are on 4 symbols in 1 month. Events in the same weeks, or on the same few symbols, "
                + "share their luck, so they are worth fewer separate cases than that.",
            "A person chose these events. Which ones were left out matters as much as which are in.");
        assertThat(s.cautions()).contains("Costs are not counted. Dividends are not in the closing prices, for the "
            + "share or for SPY.", "A past pattern is not a promise.");
        assertThat(String.join(" ", s.cautions())).doesNotContain("significant").doesNotContain("fake")
            .doesNotContain("said down").doesNotContain("disagree");
        assertThat(studies.one(user, s.id())).as("kept as it was").contains(s);
    }

    @Test
    @DisplayName("an event that said down has its excess turned round, and the share's own return is as it was")
    void down() {
        flat("SPY", "AAPL");
        close("SPY", june(10), "102");
        close("AAPL", june(10), "97");
        Study s = study(row("AAPL", june(3), "before", "down"));

        var five = at(s, 5).fromDay0();
        assertThat(five.excess().mean()).isEqualTo(of("5.00"));
        assertThat(five.share().mean()).isEqualTo(of("-3.00"));
        assertThat(five.market().mean()).isEqualTo(of("2.00"));
        assertThat(five.t()).as("one event has no spread").isNull();
        assertThat(s.says()).isEqualTo("From the close of day 0, the 1 case studied moved 5.00% the way the event said, "
            + "measured against the market, over the next 5 sessions on average.");
        assertThat(s.cautions()).contains("1 event said down. For it the excess is turned round, so a plus means the "
            + "share did what the event said. The share's own return and SPY's are as they were.");
    }

    @Test
    @DisplayName("events close together on one symbol are said to share days, and those a month apart are not")
    void overlap() {
        flat("SPY", "AAPL", "MSFT");
        Study s = study(row("AAPL", june(1), "before", null), row("AAPL", june(8), "before", null),
            row("MSFT", june(1), "before", null));
        assertThat(s.cautions()).contains("2 events are within 20 sessions of another on the same symbol, so some of "
            + "the same days are counted more than once.");
        // Twenty sessions apart, the second begins where the first ends.
        assertThat(study(row("AAPL", june(1), "before", null), row("AAPL", june(29), "before", null)).cautions())
            .noneMatch(c -> c.contains("of another on the same symbol"));
    }

    // ---------- what is left out ----------

    @Test
    @DisplayName("too recent for 5 and 20 sessions is counted for 1, and one from today is in none")
    void tooRecent() {
        clock.at(june(10), "12:00");
        flat(FIRST, june(9), "SPY", "AAPL");
        Study s = study(row("AAPL", june(3), "before", null), row("AAPL", june(10), "during", null));
        assertThat(s.horizons()).extracting(Horizon::counted).containsExactly(1, 0, 0);
        assertThat(s.says()).isNull();
        assertThat(s.leftOut()).containsExactly(
            new LeftOut("AAPL", june(3), "tv pick", "A. Host", List.of(5), "too_recent", "The session 5 after it is not over yet."),
            new LeftOut("AAPL", june(3), "tv pick", "A. Host", List.of(20), "too_recent", "The session 20 after it is not over yet."),
            new LeftOut("AAPL", june(10), "tv pick", "A. Host", List.of(1), "too_recent", "The session after it is not over yet."),
            new LeftOut("AAPL", june(10), "tv pick", "A. Host", List.of(5), "too_recent", "The session 5 after it is not over yet."),
            new LeftOut("AAPL", june(10), "tv pick", "A. Host", List.of(20), "too_recent", "The session 20 after it is not over yet."));
        assertThat(s.waitingFor()).isEmpty();
    }

    @Test
    @DisplayName("a split inside the days measured leaves the event out of those horizons and is never a fall by half")
    void split() {
        flat("SPY", "AAPL");
        jdbc.update("UPDATE daily_close SET close = 50 WHERE security_id = ? AND close_date >= ?", security("AAPL"),
            Date.valueOf(june(10)));
        jdbc.update("UPDATE daily_close SET split_factor = 2 WHERE security_id = ? AND close_date = ?",
            security("AAPL"), Date.valueOf(june(10)));
        Study s = study(row("AAPL", june(3), "before", null));
        assertThat(s.horizons()).extracting(Horizon::counted).containsExactly(1, 0, 0);
        assertThat(at(s, 1).fromDay0().share().mean()).isEqualTo(of("0.00"));
        assertThat(s.leftOut()).containsExactly(new LeftOut("AAPL", june(3), "tv pick", "A. Host", List.of(5, 20), "split",
            "AAPL split on Jun 10, 2026, and prices on the two sides of a split are not compared."));

        // Measured from the split day on, both sides of every return are in the new shares.
        assertThat(study(row("AAPL", june(11), "before", null)).horizons()).extracting(Horizon::counted)
            .containsExactly(1, 1, 1);

        jdbc.update("UPDATE daily_close SET split_factor = NULL WHERE security_id = ?", security("AAPL"));
        assertThat(study(row("AAPL", june(11), "before", null)).leftOut()).extracting(LeftOut::says)
            .containsExactly("The source did not say whether AAPL split in those days.");
    }

    @Test
    @DisplayName("history that is not in is asked for and waited on, and a gap or a no is not")
    void missing() {
        flat("SPY", "AAPL", "NVDA");
        jdbc.update("DELETE FROM daily_close WHERE security_id = ? AND close_date = ?", security("NVDA"),
            Date.valueOf(june(3)));
        jdbc.update("INSERT INTO close_backfill (user_id, security_id, outcome, ask_again_at) VALUES (?, ?, 'none', now())",
            user, security("BND"));
        Study s = study(row("AAPL", june(3), "before", null), row("MSFT", june(3), "before", null),
            row("NVDA", june(3), "before", null), row("BND", june(3), "before", null));

        assertThat(s.horizons()).extracting(Horizon::counted).containsExactly(1, 1, 1);
        assertThat(s.waitingFor()).containsExactly("MSFT");
        assertThat(s.leftOut()).extracting(LeftOut::symbol, LeftOut::why, LeftOut::says).containsExactly(
            org.assertj.core.groups.Tuple.tuple("BND", "no_source", "No price source has past closing prices for BND."),
            org.assertj.core.groups.Tuple.tuple("MSFT", "waiting",
                "The closing prices of MSFT are not in yet. They have been asked for."),
            org.assertj.core.groups.Tuple.tuple("NVDA", "gap", "No closing price is kept for NVDA on Jun 3, 2026."));
        assertThat(jdbc.queryForList("""
            SELECT s.symbol || ' ' || r.wanted_from || ' ' || r.wanted_to FROM close_request r
            JOIN security s ON s.id = r.security_id ORDER BY 1
            """, String.class)).containsExactly("BND 2026-05-24 2026-07-18", "MSFT 2026-05-24 2026-07-18");
        verify(marketData, never()).closes(any(), any(), any(), anyBoolean());

        // Once it is in, the next run has it.
        flat("MSFT");
        assertThat(studies.ofSet(user, s.setId()).horizons()).extracting(Horizon::counted).containsExactly(2, 2, 2);
        assertThat(studies.all(user)).singleElement()
            .satisfies(k -> assertThat(k.runs()).isEqualTo(2)).satisfies(k -> assertThat(k.tooFew()).isTrue());
    }

    @Test
    @DisplayName("without the market's own prices nothing is counted, and it is SPY that is waited for")
    void noMarket() {
        flat("AAPL");
        Study s = study(row("AAPL", june(3), "before", null));
        assertThat(s.horizons()).extracting(Horizon::counted).containsExactly(0, 0, 0);
        assertThat(s.waitingFor()).containsExactly("SPY");
        assertThat(s.cautions()).startsWith("No event could be counted yet. What was left out says why.");
    }

    @Test
    @DisplayName("a session SPY has no price for is still a session when days are counted")
    void marketGap() {
        flat("SPY", "AAPL");
        close("AAPL", june(10), "104");
        jdbc.update("DELETE FROM daily_close WHERE security_id = ? AND close_date = ?", security("SPY"),
            Date.valueOf(june(5)));
        jdbc.update("""
            INSERT INTO close_backfill (user_id, security_id, outcome, covered_from, covered_to, missing, ask_again_at)
            VALUES (?, ?, 'found', '2026-01-02', '2026-07-30', '{2026-06-05}', now())
            """, user, security("SPY"));
        Study s = study(row("AAPL", june(3), "before", null));
        assertThat(at(s, 5).fromDay0().excess().mean()).as("June 10 and not June 11").isEqualTo(of("4.00"));
    }

    // ---------- the held-out part ----------

    /** One event a session on AAPL from Jan 5, before the open, and its price rising 1% a session then falling 1%. */
    private long upThenDown(int events, int up) {
        flat("SPY", "AAPL");
        List<LocalDate> days = weekdays(LocalDate.of(2026, 1, 5), TODAY.minusDays(1));
        var price = new BigDecimal("1000");
        var rows = new ArrayList<Row>();
        for (int i = 0; i < days.size(); i++) {
            close("AAPL", days.get(i), price.setScale(6, java.math.RoundingMode.HALF_UP).toPlainString());
            price = price.multiply(of(i < up ? "1.01" : "0.99"), MathContext.DECIMAL64);
            if (i < events) {
                rows.add(row("AAPL", days.get(i), "before", null));
            }
        }
        return this.events.add(user, "Picks", rows, "person").id();
    }

    @Test
    @DisplayName("at 60 events the earlier two thirds and the later third are apart, and a disagreement is said")
    void heldOut() {
        long set = upThenDown(60, 40);
        Study s = studies.ofSet(user, set);
        Horizon one = at(s, 1);
        assertThat(one.counted()).isEqualTo(60);
        // Forty of +1 and twenty of -1.
        assertThat(one.fromDay0().excess().mean()).isEqualTo(of("0.33"));
        assertThat(one.fromDay0().excess().positive()).isEqualTo(40);
        assertThat(one.earlier()).isEqualTo(new EventStudyService.Part(40, LocalDate.of(2026, 1, 5),
            LocalDate.of(2026, 2, 27), of("1.00"), of("1.00")));
        assertThat(one.later().counted()).isEqualTo(20);
        assertThat(one.later().meanExcess()).isEqualTo(of("-1.00"));
        assertThat(s.cautions()).noneMatch(c -> c.startsWith("Too few"));
        assertThat(s.cautions()).contains("The two parts disagree 1 session after: the earlier 40 events averaged +1.00% "
            + "against the market and the later 20 averaged -1.00%. A pattern that does not hold in the later part is "
            + "probably not one.");

        jdbc.update("DELETE FROM market_event WHERE id = (SELECT max(id) FROM market_event)");
        Study fewer = studies.ofSet(user, set);
        assertThat(at(fewer, 1).counted()).isEqualTo(59);
        assertThat(at(fewer, 1).earlier()).isNull();
        assertThat(fewer.cautions()).noneMatch(c -> c.contains("disagree"));
    }

    // ---------- the market itself ----------

    private static Row statement(LocalDate day, String timing) {
        return new Row("SPY", day.toString(), timing, "made-up statement", null, null, null, null);
    }

    @Test
    @DisplayName("events about the market are held against SPY's average over every stretch in the same dates, by hand")
    void marketItself() {
        flat("SPY");
        close("SPY", june(2), "106");
        close("SPY", june(9), "103");
        Study s = study(statement(june(1), "during"), statement(june(8), "during"));
        assertThat(s.aboutMarket()).isTrue();

        // From June 1, 2, 3, 4, 5 and 8 to the next close: 6, -5.660377, 0, 0, 0 and 3, so 0.556604 on average.
        // The two events are 6 and 3: 5.443396 and 2.443396 above it, and t is 3.943396 / 1.5.
        var one = at(s, 1).fromDay0();
        assertThat(one.stretches()).isEqualTo(6);
        assertThat(one.market()).isEqualTo(new EventStudyService.Stats(of("0.56"), of("0.00"), 2, of("6.00"), of("-5.66")));
        assertThat(one.share().mean()).isEqualTo(of("4.50"));
        assertThat(one.excess()).isEqualTo(new EventStudyService.Stats(of("3.94"), of("3.94"), 2, of("5.44"), of("2.44")));
        assertThat(one.t()).isEqualTo(of("2.63"));
        assertThat(one.chance()).isEqualTo("Over 2 events, this is unlikely to be chance alone.");
        // From the close before: stretches of two sessions, from May 29 to June 5. 6, 0, -5.660377, 0, 0 and 3.
        var before = at(s, 1).fromBefore();
        assertThat(before.stretches()).isEqualTo(6);
        assertThat(before.market().mean()).isEqualTo(of("0.56"));
        assertThat(before.excess().mean()).isEqualTo(of("3.94"));
        // Over 5 only June 2 to June 9 moved, by -2.830189: -0.471698 on average, and neither event moved.
        assertThat(at(s, 5).fromDay0().excess().mean()).isEqualTo(of("0.47"));
        assertThat(at(s, 5).fromDay0().t()).as("no spread").isNull();
        assertThat(s.says()).isEqualTo("From the close of day 0, the 2 cases studied moved 0.47% more over the next 5 "
            + "sessions than SPY did over an average 5 sessions in the same span of dates.");

        assertThat(s.cautions()).startsWith(
            "Too few to say: 2 events 1 session after, 2 events 5 sessions after, 2 events 20 sessions after. "
                + "Under 30 events, an average is mostly luck.",
            "These events are about the market itself, so there is no market beside it to compare with. SPY's return after "
                + "the events is compared with its average return over every stretch of the same length that began from "
                + "Jun 1, 2026 to Jun 8, 2026, the event days included. How many stretches there were: 6 of 1 session, "
                + "6 of 5 sessions and 6 of 20 sessions.",
            "For an event during the session, such as a statement at 2:00 pm, the close of day 0 is that same day's, after "
                + "it was known. The close before day 0 is the day before's, so what is measured from there has the whole "
                + "day of the event in it.",
            "Only closing prices are used. A move just before an announcement, which published research measured from "
                + "2:00 pm the day before to 2:00 pm, can only be approximated here.");
        assertThat(s.cautions()).contains("Costs are not counted. Dividends are not in the closing prices, after the events "
            + "or in the average.", "A past pattern is not a promise.");
        assertThat(String.join(" ", s.cautions())).doesNotContain("than the market").doesNotContain("significant")
            .doesNotContain("no closing price at one end");
        assertThat(studies.one(user, s.id())).as("kept as it was").contains(s);
    }

    @Test
    @DisplayName("a stretch with no close at one end is left out of the average and counted")
    void marketStretchMissing() {
        flat("SPY");
        close("SPY", june(2), "106");
        close("SPY", june(9), "103");
        jdbc.update("DELETE FROM daily_close WHERE close_date = ?", Date.valueOf(june(3)));
        jdbc.update("""
            INSERT INTO close_backfill (user_id, security_id, outcome, covered_from, covered_to, missing, ask_again_at)
            VALUES (?, ?, 'found', '2026-01-02', '2026-07-30', '{2026-06-03}', now())
            """, user, security("SPY"));
        Study s = study(statement(june(1), "before"), statement(june(8), "before"));
        // Without June 2 to 3 and June 3 to 4: 6, 0, 0 and 3.
        assertThat(at(s, 1).fromDay0().stretches()).isEqualTo(4);
        assertThat(at(s, 1).fromDay0().market().mean()).isEqualTo(of("2.25"));
        assertThat(s.cautions()).contains("Up to 2 stretches have no closing price at one end and are not in that average.");
        assertThat(s.cautions()).noneMatch(c -> c.startsWith("For an event during the session"));
    }

    @Test
    @DisplayName("a market event that said down is turned round, and a stretch not over yet is in no average")
    void marketDown() {
        clock.at(june(10), "12:00");
        flat(FIRST, june(9), "SPY");
        close("SPY", june(9), "97");
        Study s = study(statement(june(1), "during"),
            new Row("SPY", "2026-06-08", "during", "made-up statement", null, "down", null, null));
        // 0 five times and -3 once: -0.50 on average. The first is 0.50 above it, the second 2.50 the way it said.
        assertThat(at(s, 1).fromDay0().stretches()).isEqualTo(6);
        assertThat(at(s, 1).fromDay0().excess().mean()).isEqualTo(of("1.50"));
        // Over 5 only what began on June 1 and June 2 is over: 0 and -3.
        assertThat(at(s, 5).counted()).isEqualTo(1);
        assertThat(at(s, 5).fromDay0().stretches()).isEqualTo(2);
        assertThat(s.says()).isEqualTo("From the close of day 0, the 1 case studied moved 1.50% the way the event said over "
            + "the next 5 sessions, measured against what SPY did over an average 5 sessions in the same span of dates.");
        assertThat(s.cautions()).contains("1 event said down. For it the excess is turned round, so a plus means SPY did "
            + "what the event said. SPY's own return is as it was.");
    }

    @Test
    @DisplayName("a set is about shares or about the market, and one day of the market is nothing to compare")
    void marketApart() {
        long set = events.add(user, "Statements", List.of(statement(june(1), "during")), "person").id();
        assertThatThrownBy(() -> studies.ofSet(user, set)).isInstanceOf(DomainRuleViolation.class)
            .hasMessage("\"Statements\" is about the market itself, which is compared with all the days from its first "
                + "event to its last. Add at least one more day.");
        assertThat(catchThrowableOfType(EventsRefused.class, () -> events.add(user, "statements",
            List.of(statement(june(8), "during"), row("AAPL", june(8), null, null)), "person")).refused())
            .containsExactly(new Refused(2, "AAPL", "This set is about the market itself, SPY. Put events about a share in a "
                + "set of their own."));
        assertThatThrownBy(() -> studies.ofResults(user, List.of("SPY"))).isInstanceOf(DomainRuleViolation.class)
            .hasMessageStartingWith("SPY is the market here");
    }

    @Test
    @DisplayName("over HTTP: a list of market days with their timing is taken and studied")
    void marketOverHttp() {
        LocalDate day = LocalDate.now().minusDays(100);
        var saved = api.postJson("/api/v1/event-studies/events", Map.of("set", "Statements", "saidBy", "assistant", "events",
            List.of(Map.of("symbol", "SPY", "day", day.toString(), "timing", "during", "kind", "made-up statement"),
                Map.of("symbol", "SPY", "day", day.plusDays(7).toString(), "timing", "during", "kind", "made-up statement"))));
        assertThat(saved.status()).as(saved.body()).isEqualTo(201);
        assertThat(saved.json().get("events").asInt()).isEqualTo(2);
        var study = api.postJson("/api/v1/event-studies", Map.of("setId", saved.id()));
        assertThat(study.status()).isEqualTo(201);
        assertThat(study.json().get("aboutMarket").asBoolean()).isTrue();
        assertThat(study.json().get("waitingFor").toString()).isEqualTo("[\"SPY\"]");
    }

    @Test
    @DisplayName("a brief quotes a study of the market for a market event, and not for a share with the same kind")
    void marketInTheBrief() {
        flat("SPY", "AAPL");
        List<LocalDate> days = weekdays(LocalDate.of(2026, 1, 5), june(1)).subList(0, 30);
        long set = events.add(user, "Statements", days.stream().map(d -> statement(d, "during")).toList(), "person").id();
        assertThat(at(studies.ofSet(user, set), 5).counted()).isEqualTo(30);
        watch("SPY");
        watch("AAPL");
        LocalDate yesterday = TODAY.minusDays(1);
        events.add(user, "Shares", List.of(new Row("AAPL", yesterday.toString(), null, "made-up statement", null, null, null,
            null)), "person");
        assertThat(brief()).doesNotContain("cases studied");
        events.add(user, "Statements", List.of(statement(yesterday, "during")), "person");
        assertThat(brief()).contains("• SPY: After \"made-up statement\", the 30 cases studied moved the same over the next "
            + "5 sessions as SPY did over an average 5 sessions in the same span of dates.");
    }

    // ---------- results days ----------

    private void filing(String symbol, String form, String items, LocalDate filedOn, String acceptedInNewYork, boolean news) {
        jdbc.update("""
            INSERT INTO company_filing (user_id, security_id, accession_number, cik, form, filed_on, accepted_at, items,
                                        kind, first_seen_at, is_news)
            VALUES (?, ?, ?, 320193, ?, ?, ?::timestamp AT TIME ZONE 'America/New_York', ?::text[], 'results', now(), ?)
            """, user, security(symbol), "0000320193-26-%06d".formatted(++filed), form, Date.valueOf(filedOn),
            acceptedInNewYork, items, news);
    }

    @Test
    @DisplayName("results days come from the 8-Ks kept, by the time each was accepted in New York")
    void results() {
        flat(LocalDate.of(2025, 11, 3), TODAY.minusDays(1), "SPY", "AAPL");
        close("AAPL", june(4), "110");
        close("AAPL", june(5), "132");
        // After the close on the 3rd and filed on the 4th, so day 0 is the 4th: 110 to 132.
        filing("AAPL", "8-K", "{2.02,9.01}", june(4), "2026-06-03 18:05", false);
        filing("AAPL", "8-K", "{2.02}", june(4), "2026-06-04 08:00", false);
        filing("AAPL", "8-K/A", "{2.02}", june(9), "2026-06-09 08:00", false);
        Study s = studies.ofResults(user, List.of("aapl", " MSFT", "AAPL"));
        assertThat(s.events()).isEqualTo(2);
        assertThat(s.kind()).isEqualTo("results");
        assertThat(s.symbols()).containsExactly("AAPL", "MSFT");
        assertThat(at(s, 1).counted()).isEqualTo(1);
        assertThat(at(s, 1).fromDay0().excess().mean()).isEqualTo(of("20.00"));
        assertThat(s.leftOut()).singleElement().satisfies(l -> assertThat(l.says())
            .isEqualTo("Another filing is about the same results day, and a day is counted once."));
        assertThat(s.cautions()).contains("No results day is kept for MSFT, so it is not in this. Filings are looked up "
            + "for what is held or watched.");

        // The day after Thanksgiving the bell is at 1 pm, so 1:30 is after it.
        jdbc.update("DELETE FROM company_filing");
        close("AAPL", LocalDate.of(2025, 11, 28), "50");
        filing("AAPL", "8-K", "{2.02}", LocalDate.of(2025, 11, 28), "2025-11-28 13:30", false);
        assertThat(at(studies.ofResults(user, List.of("AAPL")), 1).fromDay0().excess().mean()).isEqualTo(of("0.00"));

        assertThatThrownBy(() -> studies.ofResults(user, List.of("MSFT"))).isInstanceOf(DomainRuleViolation.class)
            .hasMessageStartingWith("No results day is kept for MSFT.");
    }

    // ---------- results days, years back ----------

    private static WireFiling reported(LocalDate on, int number) {
        return new WireFiling("0000320193-%02d-%06d".formatted(on.getYear() % 100, number), "8-K", on,
            MovedClock.moment(on, "07:00"), List.of("2.02"), "results", List.of("results"), "r.htm");
    }

    private void sec(String symbol, String outcome, LocalDate reached, WireFiling... has) {
        when(marketData.resultsFilings(eq(symbol), any(), any())).thenReturn(new ResultsFilings(outcome,
            "could_not_ask".equals(outcome) ? "The SEC answered 500" : null, reached, List.of(has)));
    }

    private static final LocalDate BACK = LocalDate.of(2016, 1, 1);

    @Test
    @DisplayName("a study asks for the years before and says so, a run brings them in, and none of it is news")
    void yearsBack() {
        flat("SPY", "AAPL");
        watch("AAPL");
        filing("AAPL", "8-K", "{2.02}", june(3), "2026-06-03 08:00", false);

        Study first = studies.ofResults(user, List.of("AAPL"));
        verify(marketData, never()).resultsFilings(any(), any(), any());
        assertThat(first.events()).as("it runs on what is there").isEqualTo(1);
        assertThat(first.waitingForResults()).containsExactly("AAPL");
        assertThat(first.cautions()).contains("Older results days are not all in for AAPL. They have been asked for, back "
            + "to Jan 1, 2016, and come in a few companies at a time. Run the study again once they are in.");

        // A long list comes in two runs, and the second goes on from the day the first reached.
        LocalDate old = LocalDate.of(2016, 2, 3);
        var kept = reported(june(3), 1);
        jdbc.update("UPDATE company_filing SET accession_number = ?", kept.accessionNumber());
        sec("AAPL", "found", LocalDate.of(2020, 1, 1), kept, reported(LocalDate.of(2020, 2, 5), 2));
        assertThat(older.fill(user)).isEqualTo(1);
        verify(marketData).resultsFilings("AAPL", BACK, TODAY);
        assertThat(studies.ofResults(user, List.of("AAPL")).waitingForResults()).containsExactly("AAPL");
        sec("AAPL", "found", BACK, reported(old, 3));
        assertThat(older.fill(user)).isEqualTo(1);
        verify(marketData).resultsFilings("AAPL", BACK, LocalDate.of(2019, 12, 31));
        assertThat(older.fill(user)).as("settled").isZero();

        Study whole = studies.ofResults(user, List.of("AAPL"));
        assertThat(whole.events()).as("the one in both places is one").isEqualTo(3);
        assertThat(whole.waitingForResults()).isEmpty();
        assertThat(whole.cautions()).noneMatch(c -> c.contains("lder results days")).noneMatch(c -> c.contains("first results"));
        // The closes they need are asked for from before the first of them, for the share and for SPY.
        assertThat(whole.waitingFor()).as("the market is looked at first").containsExactly("SPY");
        assertThat(jdbc.queryForList("""
            SELECT s.symbol || ' ' || r.wanted_from FROM close_request r JOIN security s ON s.id = r.security_id ORDER BY 1
            """, String.class)).containsExactly("AAPL 2016-01-24", "SPY 2016-01-24");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM company_filing", Integer.class)).isEqualTo(1);
        assertThat(filings.of(user, "AAPL").reports().count()).as("the page").isZero();
        assertThat(filings.unbriefed(user, java.util.Set.of()).ids()).isEmpty();
        assertThat(brief()).doesNotContain("AAPL filed");

        jdbc.update("DELETE FROM watchlist");
        assertThat(studies.ofResults(user, List.of("AAPL")).cautions()).as("no longer watched, and all here")
            .noneMatch(c -> c.contains("held or watched"));
    }

    @Test
    @DisplayName("not listed, none in those years, could not ask and not followed are four sentences, and two are settled")
    void olderAnswers() {
        flat("SPY", "AAPL", "MSFT", "NVDA", "ZZA", "VTI");
        watch("AAPL");
        watch("MSFT");
        watch("ZZA");
        watch("VTI");
        jdbc.update("UPDATE security SET security_type = 'etf', type_said_by = 'person', type_said_at = now() "
            + "WHERE symbol = 'VTI'");
        for (String symbol : List.of("AAPL", "MSFT", "NVDA", "ZZA")) {
            filing(symbol, "8-K", "{2.02}", june(3), "2026-06-03 08:00", false);
        }
        var all = List.of("AAPL", "MSFT", "NVDA", "VTI", "ZZA");
        assertThat(studies.ofResults(user, all).cautions()).contains(
            "Older results days are not all in for 3 of the 5 companies: AAPL, MSFT and ZZA. They have been asked for, back "
                + "to Jan 1, 2016, and come in a few companies at a time. Run the study again once they are in.",
            "NVDA is not held or watched, so older results days are not asked for. Watch it first.",
            "VTI is not a single company, and only companies report results.");
        sec("AAPL", "nothing_in_range", BACK);
        sec("MSFT", "not_carried", BACK);
        sec("ZZA", "could_not_ask", BACK);
        assertThat(older.fill(user)).as("two a run").isEqualTo(2);
        assertThat(older.fill(user)).isEqualTo(1);
        assertThat(older.fill(user)).isZero();
        for (String never : List.of("NVDA", "VTI")) {
            verify(marketData, never()).resultsFilings(eq(never), any(), any());
        }
        Study s = studies.ofResults(user, all);
        assertThat(s.waitingForResults()).containsExactly("ZZA");
        assertThat(s.cautions()).contains(
            "The SEC could not be asked for the older ones of ZZA. The SEC answered 500. It is tried again after "
                + "Jul 31, 2026, 1:00 PM.",
            "The SEC's list of companies does not have MSFT, as is usual for a fund or a foreign listing.",
            "The SEC has no 8-K with results from AAPL since Jan 1, 2016.");

        // An hour on, only the one that was no answer is asked again. This time it began in 2019.
        clock.at(TODAY, "13:00");
        sec("ZZA", "found", BACK, reported(LocalDate.of(2019, 5, 8), 9));
        assertThat(older.fill(user)).isEqualTo(1);
        assertThat(studies.ofResults(user, all).cautions())
            .contains("The first results the SEC's list has for ZZA are from May 8, 2019.")
            .noneMatch(c -> c.contains("not all in"));
        clock.at(TODAY.plusDays(30), "12:00");
        assertThat(older.fill(user)).as("a ticker the SEC did not list is looked up again in a month").isEqualTo(1);
    }

    @Test
    @DisplayName("one that cannot be asked about does not hold up the others, and with no contact set nothing is remembered")
    void olderTrouble() {
        watch("AAPL");
        watch("MSFT");
        filing("AAPL", "8-K", "{2.02}", june(3), "2026-06-03 08:00", false);
        when(marketData.status()).thenReturn(new MarketDataClient.MarketStatus("alpaca", true, null, null, null,
            "Company filings are off."));
        when(marketData.resultsFilings(any(), any(), any())).thenThrow(new MarketDataClient.MarketDataOff("off"));
        Study off = studies.ofResults(user, List.of("AAPL", "MSFT"));
        assertThat(off.waitingForResults()).as("nothing is on its way").isEmpty();
        assertThat(off.cautions()).contains(
            "Older results days are not all in for 2 of the 2 companies: AAPL and MSFT. Company filings are off.");
        assertThat(older.fill(user)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM results_history WHERE last_asked_at IS NULL", Integer.class))
            .isEqualTo(2);

        org.mockito.Mockito.doThrow(new AiServiceClient.AiServiceException("too long")).when(marketData)
            .resultsFilings(eq("AAPL"), any(), any());
        org.mockito.Mockito.doReturn(new ResultsFilings("nothing_in_range", null, BACK, List.of())).when(marketData)
            .resultsFilings(eq("MSFT"), any(), any());
        assertThat(older.fill(user)).isZero();
        assertThat(older.fill(user)).as("the other one").isEqualTo(1);
    }

    @Test
    @DisplayName("over HTTP: with nothing kept yet the study is refused in words, and the request stands")
    void refusedButAsked() {
        api.postJson("/api/v1/market/watchlist", Map.of("symbol", "AAPL"));
        var refused = api.postJson("/api/v1/event-studies", Map.of("resultsOf", List.of("AAPL")));
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.json().get("detail").asString()).isEqualTo("No results day is kept for AAPL. Filings are looked "
            + "up for what is held or watched. Older results days are not all in for AAPL. They have been asked for, back "
            + "to Jan 1, 2016, and come in a few companies at a time. Run the study again once they are in.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM results_history", Integer.class)).isEqualTo(1);
    }

    // ---------- results days in two ----------

    @Test
    @DisplayName("results days are split by the share's move against SPY on the news, worked by hand")
    void splitByReaction() {
        flat("SPY", "AAPL", "MSFT", "NVDA", "VTI", "ZZA", "ZZB");
        // Every one is out before the open on Wednesday the 3rd, when SPY falls from 100 to 98 and stays.
        jdbc.update("UPDATE daily_close SET close = 98 WHERE security_id = ? AND close_date >= ?", security("SPY"),
            Date.valueOf(june(3)));
        // AAPL rises 10. MSFT falls 1, which is still 1 better than SPY.
        close("AAPL", june(3), "110");
        close("AAPL", june(4), "112.2"); // 2% on
        close("AAPL", june(10), "115.5"); // 5% on
        close("MSFT", june(3), "99");
        close("MSFT", june(4), "102.96"); // 4% on
        close("MSFT", june(10), "98.01"); // 1% back
        // NVDA falls 20. VTI falls 2, as SPY did.
        close("NVDA", june(3), "80");
        close("NVDA", june(4), "76"); // 5% back
        close("NVDA", june(10), "84"); // 5% on
        jdbc.update("UPDATE daily_close SET close = 98 WHERE security_id = ? AND close_date >= ?", security("VTI"),
            Date.valueOf(june(3)));
        // No close from before the news, so ZZA's move on it is not known.
        jdbc.update("DELETE FROM daily_close WHERE security_id = ? AND close_date = ?", security("ZZA"), Date.valueOf(june(2)));
        for (String symbol : List.of("AAPL", "MSFT", "NVDA", "VTI", "ZZA")) {
            filing(symbol, "8-K", "{2.02}", june(3), "2026-06-03 08:00", false);
        }
        // Yesterday's: ZZB rose on the news, and no session after it is over.
        close("ZZB", TODAY.minusDays(1), "105");
        filing("ZZB", "8-K", "{2.02}", TODAY.minusDays(1), "2026-07-30 08:00", false);

        Study s = studies.ofResults(user, List.of("AAPL", "MSFT", "NVDA", "VTI", "ZZA", "ZZB"));

        var ahead = s.split().groups().getFirst();
        assertThat(List.of(ahead.key(), ahead.name(), ahead.events()))
            .containsExactly("ahead", "Rose more than the market on the news", 3);
        assertThat(ahead.after()).extracting(EventStudyService.After::sessions, EventStudyService.After::counted)
            .containsExactly(org.assertj.core.groups.Tuple.tuple(1, 2), org.assertj.core.groups.Tuple.tuple(5, 2),
                org.assertj.core.groups.Tuple.tuple(20, 2));
        // SPY did nothing after day 0. (2 + 4) / 2, and (5 - 1) / 2.
        assertThat(ahead.after().get(0).fromDay0().excess().mean()).isEqualTo(of("3.00"));
        assertThat(ahead.after().get(1).fromDay0().excess().mean()).isEqualTo(of("2.00"));
        assertThat(ahead.after().get(1).fromDay0().market().mean()).isEqualTo(of("0.00"));
        // 5 and -1: the spread is the root of 18, over the root of 2 is 3, and 2 / 3 is 0.67.
        assertThat(ahead.after().get(1).fromDay0().t()).isEqualTo(of("0.67"));
        assertThat(ahead.after().get(1).fromDay0().chance()).isEqualTo("Over 2 events, this could easily be chance.");
        assertThat(ahead.says()).isEqualTo("From the close of day 0, the 2 cases studied moved 2.00% more than the market "
            + "over the next 5 sessions on average, which could easily be chance.");
        assertThat(ahead.tooFew()).isEqualTo("Too few to say: 2 events 1 session after, 2 events 5 sessions after, 2 events "
            + "20 sessions after. Under 30 events, an average is mostly luck.");

        var behind = s.split().groups().getLast();
        assertThat(List.of(behind.key(), behind.name(), behind.events()))
            .containsExactly("behind", "Fell behind the market on the news", 1);
        assertThat(behind.after().get(0).fromDay0().excess().mean()).isEqualTo(of("-5.00"));
        assertThat(behind.after().get(1).fromDay0().excess().mean()).isEqualTo(of("5.00"));

        assertThat(s.split().inNeither()).as("VTI did as SPY did, and ZZA's is not known").isEqualTo(2);
        assertThat(s.split().says()).endsWith("2 results days are in neither group: the share moved the same as SPY, or a "
            + "closing price to tell by is not here.");
        assertThat(at(s, 5).counted()).as("all of them together are as before").isEqualTo(4);
        assertThat(s.cautions()).contains("Twelve averages are shown, twice as many as without the split in two. Look at "
            + "enough of them and one will look like something by chance.");
        assertThat(s.toString().toLowerCase()).doesNotContain("good news").doesNotContain("bad news")
            .doesNotContain("expectations");
        assertThat(studies.one(user, s.id())).as("kept as it was").contains(s);

        // Only a study of results days is split.
        Study set = study(row("AAPL", june(3), "before", null));
        assertThat(set.split()).isNull();
        assertThat(set.cautions()).contains("Six averages are shown. Look at enough of them and one will look like "
            + "something by chance.");
    }

    @Test
    @DisplayName("a group with nobody in it adds no average, and a study kept from before the split still opens")
    void oneSided() {
        flat("SPY", "AAPL");
        close("AAPL", june(3), "90");
        filing("AAPL", "8-K", "{2.02}", june(3), "2026-06-03 08:00", false);
        Study s = studies.ofResults(user, List.of("AAPL"));
        var ahead = s.split().groups().getFirst();
        assertThat(ahead.events()).isZero();
        assertThat(ahead.says()).isNull();
        assertThat(ahead.after()).allSatisfy(a -> assertThat(a.fromDay0()).isNull());
        assertThat(s.split().says()).doesNotContain("neither");
        assertThat(s.cautions()).contains("Nine averages are shown, three of them from the split in two. Look at enough of "
            + "them and one will look like something by chance.");

        jdbc.update("UPDATE event_study SET result = result - 'split' - 'waitingForResults' - 'aboutMarket'");
        Study kept = studies.one(user, s.id()).orElseThrow();
        assertThat(kept.split()).isNull();
        assertThat(kept.aboutMarket()).isFalse();
        assertThat(kept.waitingForResults()).isEmpty();
        assertThat(kept.cautions()).isEqualTo(s.cautions());
    }

    // ---------- entering and removing ----------

    @Test
    @DisplayName("one bad row saves nothing, and every bad row is named with its reason")
    void allOrNone() {
        var refused = catchThrowableOfType(EventsRefused.class, () -> events.add(user, "TV picks", List.of(
            row("MSFT", june(3), null, null),
            new Row("NVDA", "6/3/26", null, "tv pick", null, null, null, null),
            new Row("BTC/USD", "2026-06-03", null, "tv pick", null, null, null, null),
            new Row("AAPL", "2026-06-03", "noon", "tv pick", null, null, null, null),
            new Row("AAPL", "2026-06-03", null, "tv pick", null, "sideways", null, null),
            new Row("AAPL", "2026-06-03", null, "tv pick", null, null, "javascript:alert(1)", null),
            new Row("AAPL", "2026-08-03", null, "tv pick", null, null, null, null),
            new Row("AAPL", "0206-06-03", null, "tv pick", null, null, null, null),
            new Row("SPY", "2026-06-03", null, "tv pick", null, null, null, null),
            new Row(null, "2026-06-03", null, "tv pick", null, null, null, null),
            new Row("AAPL", "2026-06-03", null, " ", null, null, null, null),
            row("msft", june(3), "after", null)), "person"));

        assertThat(refused.refused()).containsExactly(
            new Refused(2, "NVDA", "'6/3/26' is not a day written as 2026-06-02."),
            new Refused(3, "BTC/USD", "A coin has no sessions to count. Only shares and funds can be studied."),
            new Refused(4, "AAPL", "'noon' is not a time of day. Write before, during or after, or leave it out."),
            new Refused(5, "AAPL", "'sideways' is not a direction. Write up or down, or leave it out."),
            new Refused(6, "AAPL", "The link has to be a web address that begins with https:// or http://."),
            new Refused(7, "AAPL", "Aug 3, 2026 has not come yet."),
            new Refused(8, "AAPL", "Closing prices are asked for back to Jan 1, 2016, and Jun 3, 0206 is before that."),
            new Refused(9, "SPY", "SPY is the market here. Put events about the market itself in a set of their own, "
                + "with only SPY in it."),
            new Refused(10, null, "Give a symbol, such as MSFT."),
            new Refused(11, "AAPL", "Say what kind of event it is, such as \"tv pick\"."),
            new Refused(12, "msft", "This is the same as row 1: the same symbol, day, kind and who."));
        assertThat(refused.getMessage()).startsWith("Nothing was saved. Row 2 (NVDA): '6/3/26' is not");
        for (String table : List.of("event_set", "market_event", "security")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class)).as(table).isZero();
        }
    }

    @Test
    @DisplayName("over HTTP: a duplicate is refused in words, a set goes with its events, and its study stays")
    void overHttp() {
        String day = LocalDate.now().minusDays(100).toString();
        var event = Map.of("symbol", "MSFT", "day", day, "kind", "tv pick", "who", "A. Host",
            "link", "https://news.invalid/a,b");
        var first = api.postJson("/api/v1/event-studies/events", Map.of("set", "TV picks", "events", List.of(event)));
        assertThat(first.status()).isEqualTo(201);
        assertThat(first.json().get("events").asInt()).isEqualTo(1);

        var again = api.postJson("/api/v1/event-studies/events", Map.of("set", "tv PICKS", "saidBy", "assistant",
            "events", List.of(Map.of("symbol", "aapl", "day", day, "kind", "tv pick"),
                Map.of("symbol", "msft", "day", day, "kind", "TV pick", "who", "a. host"))));
        assertThat(again.status()).isEqualTo(422);
        assertThat(again.json().get("refused").get(0).get("row").asInt()).isEqualTo(2);
        assertThat(again.json().get("detail").asString()).isEqualTo("Nothing was saved. Row 2 (msft): This is in the "
            + "set already: the same symbol, day, kind and who.");
        // Somebody else saying it the same day is another event.
        assertThat(api.postJson("/api/v1/event-studies/events", Map.of("set", "tv picks", "events",
            List.of(Map.of("symbol", "MSFT", "day", day, "kind", "tv pick", "who", "Example Fund")))).status()).isEqualTo(201);

        long set = first.id();
        var study = api.postJson("/api/v1/event-studies", Map.of("setId", set));
        assertThat(study.status()).isEqualTo(201);
        assertThat(study.json().get("waitingFor").toString()).isEqualTo("[\"SPY\"]");
        assertThat(api.postJson("/api/v1/event-studies", Map.of()).status()).isEqualTo(422);

        long one = api.get("/api/v1/event-studies/sets/" + set).json().get("events").get(0).get("id").asLong();
        assertThat(api.delete("/api/v1/event-studies/events/" + one).status()).isEqualTo(204);
        assertThat(api.delete("/api/v1/event-studies/events/" + one).status()).isEqualTo(404);
        assertThat(api.delete("/api/v1/event-studies/sets/" + set).status()).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM market_event", Long.class)).isZero();
        assertThat(api.get("/api/v1/event-studies/sets").json().size()).isZero();

        var kept = api.get("/api/v1/event-studies").json();
        assertThat(kept.size()).isEqualTo(1);
        assertThat(kept.get(0).get("name").asString()).isEqualTo("TV picks");
        assertThat(kept.get(0).get("setId").isNull()).isTrue();
        assertThat(api.get("/api/v1/event-studies/" + study.id()).json().get("events").asInt()).isEqualTo(2);
        assertThat(api.delete("/api/v1/event-studies/" + study.id()).status()).isEqualTo(204);
        assertThat(api.get("/api/v1/event-studies/" + study.id()).status()).isEqualTo(404);
    }

    // ---------- the brief ----------

    private void watch(String symbol) {
        jdbc.update("INSERT INTO watchlist (user_id, security_id) VALUES (?, ?)", user, security(symbol));
    }

    private String brief() {
        return briefs.send(user, null).body();
    }

    @Test
    @DisplayName("a brief quotes a study of 30 when the same kind of event happens to a followed share, once, and not one of 29")
    void inTheBrief() {
        long set = upThenDown(30, 200);
        Study s = studies.ofSet(user, set);
        assertThat(at(s, 5).counted()).isEqualTo(30);
        watch("MSFT");
        LocalDate yesterday = TODAY.minusDays(1);
        // Not followed, long past, and of another kind: nothing is said of any of them.
        events.add(user, "New", List.of(row("NVDA", yesterday, null, null), row("MSFT", june(3), null, null),
            new Row("MSFT", yesterday.toString(), null, "fund bought", "Example Fund", null, null, null)), "person");
        assertThat(brief()).doesNotContain("cases studied");

        events.add(user, "New", List.of(row("MSFT", yesterday, null, null)), "person");
        // 1.01 to the fifth is 5.10%, every time.
        assertThat(brief()).contains("Studied before, about the past and not a forecast:\n• MSFT: After \"tv pick\", the 30 cases "
            + "studied moved 5.10% more than the market over the next 5 sessions on average");
        assertThat(brief()).as("said once").doesNotContain("cases studied");

        jdbc.update("DELETE FROM market_event WHERE id = (SELECT max(id) FROM market_event WHERE event_set_id = ?)", set);
        assertThat(at(studies.ofSet(user, set), 5).counted()).isEqualTo(29);
        events.add(user, "New", List.of(new Row("MSFT", yesterday.toString(), null, "tv pick", "B. Host", null, null, null)),
            "person");
        assertThat(brief()).doesNotContain("cases studied");
    }

    @Test
    @DisplayName("a results filing first seen brings the study of results days into the next brief")
    void resultsInTheBrief() {
        flat("SPY", "AAPL");
        List<LocalDate> days = weekdays(LocalDate.of(2026, 1, 5), june(1)).subList(0, 30);
        for (LocalDate day : days) {
            filing("AAPL", "8-K", "{2.02}", day, day + " 08:00", false);
        }
        // One event ends at 103 and gains 3.00. The one that starts there loses 2.91: 0.09 over 30 is 0.00.
        close("AAPL", days.get(20), "103");
        studies.ofResults(user, List.of("AAPL"));
        watch("AAPL");
        assertThat(brief()).doesNotContain("cases studied");
        filing("AAPL", "8-K", "{2.02}", TODAY, TODAY + " 08:00", true);
        assertThat(brief()).contains("• AAPL filed its results (8-K) on Jul 31, 2026.")
            .contains("• AAPL: After results, the 30 cases studied moved the same as the market over the next 5 sessions "
                + "on average, which could easily be chance.");
    }

    @Test
    @DisplayName("a brief no channel took leaves the event for the next one")
    void notTaken() {
        long set = upThenDown(30, 200);
        studies.ofSet(user, set);
        watch("MSFT");
        events.add(user, "New", List.of(row("MSFT", TODAY.minusDays(1), null, null)), "person");
        org.mockito.Mockito.doThrow(new Notifier.NotificationFailed("ntfy answered 500")).when(notifier)
            .send(anyString(), anyString());
        assertThat(brief()).contains("cases studied");
        org.mockito.Mockito.doNothing().when(notifier).send(anyString(), anyString());
        assertThat(brief()).contains("cases studied");
        assertThat(brief()).doesNotContain("cases studied");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM market_event WHERE briefed_at = ?", Long.class,
            Timestamp.from(clock.instant()))).isEqualTo(1);
    }
}

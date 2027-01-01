package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.LargeContract;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketDataOff;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketStatus;
import llc.feelingfroggy.finances.ai.MarketDataClient.OptionExpiration;
import llc.feelingfroggy.finances.ai.MarketDataClient.SkippedExpiration;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolOptions;
import llc.feelingfroggy.finances.service.BriefService;
import llc.feelingfroggy.finances.service.DigestService;
import llc.feelingfroggy.finances.service.EventStudyService;
import llc.feelingfroggy.finances.service.FilingService;
import llc.feelingfroggy.finances.service.JournalService;
import llc.feelingfroggy.finances.service.NoticePreferences;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.service.OptionWatchService;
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
 * What shares' options did, from the reading after a session to the brief that says it (M13e), worked by
 * hand on a clock moved by hand. The reader is stubbed at the client. Tuesday, June 2, 2026.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("The options watch")
class OptionWatchTest extends PostgresIntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 6, 2);
    /** 8:20 pm in New York, when the official closes are out. */
    private static final String EVENING = "19:20";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private JournalService journal;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private DigestService digest;
    @Autowired private NoticePreferences preferences;
    @Autowired private FilingService filings;
    @Autowired private SymbolProfileService profiles;
    @Autowired private EventStudyService studies;
    @Autowired private SymbolService symbols;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private final Notifier notifier = mock(Notifier.class);
    private final MovedClock clock = new MovedClock();
    private ApiClient api;
    private OptionWatchService options;
    private BriefService briefs;
    private long user;
    private long books;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        books = jdbc.queryForObject("SELECT id FROM ledger_entity WHERE kind = 'personal'", Long.class);
        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null));
        when(notifier.configured()).thenReturn(true);
        options = new OptionWatchService(symbols, marketData, jdbc, clock, transactions);
        briefs = new BriefService(jdbc, digest, preferences, notifier, clock, transactions,
            new UnusualMoveService(jdbc, clock), filings, profiles, studies, options, journal, new SymbolNames(jdbc));
        clock.at(DAY, EVENING);
    }

    // ---------- made-up facts ----------

    private long security(String symbol) {
        return jdbc.queryForObject("""
            INSERT INTO security (user_id, symbol) VALUES (?, ?)
            ON CONFLICT (user_id, symbol) DO UPDATE SET symbol = EXCLUDED.symbol RETURNING id
            """, Long.class, user, symbol);
    }

    private void watch(String... watched) {
        for (String symbol : watched) {
            jdbc.update("INSERT INTO watchlist (user_id, security_id) VALUES (?, ?)", user, security(symbol));
        }
    }

    private void hold(String symbol) {
        long account = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", books, "name", "Holds " + symbol,
            "accountType", "brokerage")).id();
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, market_value)
            VALUES (?, ?, ?, ?, 300, 1000)
            """, user, account, security(symbol), DAY.minusDays(1));
    }

    private void said(String symbol, String kind) {
        jdbc.update("UPDATE security SET security_type = ?, type_said_by = 'person', type_said_at = now() "
            + "WHERE symbol = ?", kind, symbol);
    }

    /** What OfficialCloseService leaves once a session is over. */
    private void closed(LocalDate day, String... which) {
        for (String symbol : which) {
            jdbc.update("""
                INSERT INTO official_close (user_id, security_id, close_date, as_of, price, source)
                VALUES (?, ?, ?, ?, 271, 'alpaca')
                """, user, security(symbol), Date.valueOf(day), MovedClock.moment(day, "15:00").atOffset(ZoneOffset.UTC));
        }
    }

    private static BigDecimal ratio(long calls, long puts) {
        return calls == 0 ? null : BigDecimal.valueOf(puts).divide(BigDecimal.valueOf(calls), 4, RoundingMode.HALF_UP);
    }

    private static OptionExpiration expires(LocalDate on, String pct) {
        return new OptionExpiration(on, new BigDecimal("270"), new BigDecimal("5"), new BigDecimal(pct));
    }

    private static SymbolOptions session(LocalDate day, long calls, long puts, boolean whole, LargeContract... large) {
        return new SymbolOptions("found", "alpaca", null, day, day.plusDays(45), new BigDecimal("271"), whole,
            List.of(expires(day.plusDays(3), "1.88")), List.of(), calls, puts, ratio(calls, puts), 400L, 4010L,
            day.minusDays(1), List.of(large), null, null, List.of());
    }

    private static LargeContract large(String kind, String strike, long volume, long open) {
        return new LargeContract(kind, new BigDecimal(strike), LocalDate.of(2026, 6, 19), volume, open);
    }

    private static SymbolOptions failed(String why) {
        return new SymbolOptions("could_not_ask", "alpaca", why, null, null, null, true, null, null, 0, 0, null, null,
            null, null, null, null, null, null);
    }

    private static SymbolOptions nothingListed() {
        return new SymbolOptions("nothing_listed", "alpaca", null, null, null, null, true, null, null, 0, 0, null,
            null, null, null, null, null, null, null);
    }

    private void answers(String symbol, SymbolOptions answer) {
        doReturn(answer).when(marketData).options(eq(symbol), any(), any());
    }

    /** Earlier sessions, the newest the weekday before the day: each has 10 more calls than the last, half as many puts. */
    private void history(String symbol, int sessions) {
        long id = security(symbol);
        LocalDate day = DAY;
        for (int i = sessions; i > 0; i--) {
            do {
                day = day.minusDays(1);
            } while (day.getDayOfWeek() == DayOfWeek.SATURDAY || day.getDayOfWeek() == DayOfWeek.SUNDAY);
            long calls = 1000 + 10L * i;
            jdbc.update("""
                INSERT INTO option_reading (user_id, security_id, day, read_at, source, price, call_volume, put_volume,
                                            put_call_ratio, whole, summary, briefed_at)
                VALUES (?, ?, ?, now(), 'alpaca', 271, ?, ?, ?, true, '{}', now())
                """, user, id, Date.valueOf(day), calls, 500 + i, ratio(calls, 500 + i));
        }
    }

    /** The day's own reading of a share with so many earlier sessions, and what is said of it. */
    private OptionWatchService.Watch after(int sessions, long calls, long puts) {
        watch("AAPL");
        history("AAPL", sessions);
        closed(DAY, "AAPL");
        answers("AAPL", session(DAY, calls, puts, true));
        assertThat(options.fill(user)).isEqualTo(1);
        return options.of(user, "AAPL");
    }

    private List<String> lines() {
        return briefs.send(user, null).body().lines().toList();
    }

    // ---------- when, and who ----------

    @Test
    @DisplayName("a session is read once it is over, once, at the share's own close, and never while the next one runs")
    void oncePerSession() {
        watch("AAPL");
        answers("AAPL", session(DAY, 5000, 1000, true));
        assertThat(options.fill(user)).as("no close of any session").isZero();

        closed(DAY, "AAPL");
        assertThat(options.fill(user)).isEqualTo(1);
        verify(marketData).options("AAPL", DAY, new BigDecimal("271.000000"));
        assertThat(options.fill(user)).isZero();
        clock.at(DAY.plusDays(1), "08:00");
        assertThat(options.fill(user)).as("the same session, the next morning").isZero();

        // Wednesday's close came in, and the app was off until Thursday: 8:29 is before the bell, 8:30 is not.
        closed(DAY.plusDays(1), "AAPL");
        answers("AAPL", session(DAY.plusDays(1), 5000, 1000, true));
        clock.at(DAY.plusDays(2), "08:30");
        assertThat(options.fill(user)).isZero();
        clock.at(DAY.plusDays(2), "08:29");
        assertThat(options.fill(user)).isEqualTo(1);
        assertThat(options.of(user, "AAPL").sessions()).extracting(OptionWatchService.Session::day)
            .containsExactly(DAY, DAY.plusDays(1));
    }

    @Test
    @DisplayName("nothing is asked at a weekend, and Friday's session can still be read before Monday's bell")
    void weekend() {
        LocalDate friday = DAY.plusDays(3);
        watch("AAPL");
        closed(friday, "AAPL");
        answers("AAPL", session(friday, 5000, 1000, true));
        for (int day : List.of(4, 5)) {
            for (String time : List.of("05:00", "12:00", "20:00")) {
                clock.at(DAY.plusDays(day), time);
                assertThat(options.fill(user)).isZero();
            }
        }
        verify(marketData, never()).options(any(), any(), any());
        clock.at(DAY.plusDays(6), "07:00");
        assertThat(options.fill(user)).isEqualTo(1);
    }

    @Test
    @DisplayName("a fund, a coin and what is held and not known to be a company are never asked about; a watched ETF is")
    void whoIsAsked() {
        watch("AAPL", "SPY", "BTC/USD", "VFINX", "BND");
        hold("MSFT");
        hold("NVDA");
        said("SPY", "etf");
        said("BND", "mutual_fund");
        said("MSFT", "equity");
        // Priced by the second source, whatever a close of it might say.
        jdbc.update("INSERT INTO price_lookup (user_id, security_id, outcome, ask_again_at) "
            + "VALUES (?, ?, 'close', now())", user, security("VFINX"));
        closed(DAY, "AAPL", "SPY", "BTC/USD", "VFINX", "BND", "MSFT", "NVDA");
        doReturn(session(DAY, 1, 1, true)).when(marketData).options(any(), any(), any());

        assertThat(options.fill(user)).isEqualTo(3);
        assertThat(options.fill(user)).isZero();

        for (String asked : List.of("AAPL", "SPY", "MSFT")) {
            verify(marketData).options(eq(asked), any(), any());
        }
        for (String never : List.of("BTC/USD", "VFINX", "BND", "NVDA")) {
            verify(marketData, never()).options(eq(never), any(), any());
        }
        assertThat(options.of(user, "BTC/USD").says()).startsWith("This is a coin.");
        assertThat(options.of(user, "VFINX").says()).isEqualTo("This is a mutual fund. It has no options.");
        assertThat(options.of(user, "BND").outcome()).isEqualTo("not_applicable");
        assertThat(options.of(user, "NVDA").outcome()).isEqualTo("not_asked");
        assertThat(options.of(user, "NVDA").says()).contains("not known to be a company. Watch it");
    }

    @Test
    @DisplayName("three at a time, the one never asked about first")
    void aFewAtATime() {
        watch("ZZA", "ZZB", "ZZC", "ZZD");
        closed(DAY, "ZZA", "ZZB", "ZZC", "ZZD");
        doReturn(session(DAY, 1, 1, true)).when(marketData).options(any(), any(), any());
        assertThat(options.fill(user)).isEqualTo(3);
        verify(marketData, never()).options(eq("ZZD"), any(), any());
        assertThat(options.fill(user)).isEqualTo(1);
        verify(marketData).options(eq("ZZD"), any(), any());
    }

    // ---------- answers that are not figures ----------

    @Test
    @DisplayName("each kind of nothing has its own sentence, and could not ask waits an hour")
    void eachKindOfNothing() {
        assertThat(options.of(user, "NEWONE").says()).isEqualTo("Nothing here has this symbol yet. Watch it first.");
        security("MSFT");
        assertThat(options.of(user, "MSFT").says()).endsWith("for what you watch. Watch it first.");
        watch("AAPL");
        closed(DAY, "AAPL");
        assertThat(options.of(user, "AAPL").says()).startsWith("Its options have not been looked at yet.");

        doThrow(new MarketDataOff("Off.")).when(marketData).options(any(), any(), any());
        assertThat(options.fill(user)).isZero();
        doThrow(new AiServiceException("down")).when(marketData).options(any(), any(), any());
        assertThat(options.fill(user)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM option_lookup", Integer.class)).isZero();
        when(marketData.status()).thenReturn(new MarketStatus("none", false, null, null, null, null, "The options watch is off."));
        assertThat(options.of(user, "AAPL").outcome()).isEqualTo("off");
        assertThat(options.of(user, "AAPL").says()).isEqualTo("The options watch is off.");
        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null));

        answers("AAPL", failed("Alpaca answered 403: OPRA agreement is not signed"));
        assertThat(options.fill(user)).isEqualTo(1);
        var refused = options.of(user, "AAPL");
        assertThat(refused.outcome()).isEqualTo("could_not_ask");
        assertThat(refused.says()).isEqualTo("Alpaca answered 403: OPRA agreement is not signed. "
            + "It is tried again after Jun 2, 2026, 8:20 PM.");
        assertThat(refused.caution()).isNull();
        clock.at(DAY, "20:19");
        assertThat(options.fill(user)).as("not for an hour").isZero();

        clock.at(DAY, "20:20");
        answers("AAPL", nothingListed());
        assertThat(options.fill(user)).isEqualTo(1);
        var none = options.of(user, "AAPL");
        assertThat(none.outcome()).isEqualTo("nothing_listed");
        assertThat(none.says()).startsWith("It has no options listed.").contains("Jul 2, 2026");
        closed(DAY.plusDays(1), "AAPL");
        clock.at(DAY.plusDays(1), EVENING);
        assertThat(options.fill(user)).isZero();
    }

    @Test
    @DisplayName("a session that could not be read leaves the one before on the page, with its day and why")
    void anEarlierSessionStands() {
        after(0, 5000, 1000);
        closed(DAY.plusDays(1), "AAPL");
        clock.at(DAY.plusDays(1), EVENING);
        answers("AAPL", failed("Alpaca answered 500"));
        options.fill(user);
        var page = options.of(user, "AAPL");
        assertThat(page.outcome()).isEqualTo("found");
        assertThat(page.says()).isEqualTo("This is from the session of Jun 2, 2026. Alpaca answered 500. "
            + "It is tried again after Jun 3, 2026, 8:20 PM.");
        assertThat(page.pricedIn()).hasSize(1);
    }

    // ---------- the sentences ----------

    @Test
    @DisplayName("what is priced in is a fact about the options, for the nearest three, and what was skipped is said")
    void pricedIn() {
        watch("AAPL");
        closed(DAY, "AAPL");
        answers("AAPL", new SymbolOptions("found", "alpaca", null, DAY, DAY.plusDays(45), new BigDecimal("271"), true,
            List.of(expires(DAY.plusDays(3), "1.84"), expires(DAY.plusDays(17), "4.75"), expires(DAY.plusDays(24), "6"),
                expires(DAY.plusDays(31), "7")),
            List.of(new SkippedExpiration(DAY.plusDays(10), "the 270 put is not listed"),
                new SkippedExpiration(DAY.plusDays(38), "the 270 call is not listed")),
            5700, 1000, new BigDecimal("0.1754"), 400L, 4010L, DAY.minusDays(1), List.of(large("call", "272.500", 5200, 310)),
            new BigDecimal("0.314"), DAY.plusDays(3), List.of("A note.")));
        options.fill(user);

        clearInvocations(marketData);
        var page = api.get("/api/v1/market/symbols/options?symbol=aapl");
        assertThat(page.status()).as(page.body()).isEqualTo(200);
        assertThat(page.json().get("outcome").asString()).isEqualTo("found");
        verify(marketData, never()).options(any(), any(), any());

        var said = options.of(user, "AAPL");
        assertThat(said.pricedIn()).containsExactly(
            "Options that expire on Jun 5, 2026 price in a move of about 1.8% either way by then (estimated).",
            "Options that expire on Jun 19, 2026 price in a move of about 4.8% either way by then (estimated).",
            "Options that expire on Jun 26, 2026 price in a move of about 6.0% either way by then (estimated).");
        assertThat(said.notes()).containsExactly("Jun 12, 2026 is left out: the 270 put is not listed.", "A note.",
            "Options that expire after Jun 2, 2026 and by Jul 17, 2026 are counted.");
        assertThat(said.figures()).containsExactly(
            "6,700 contracts traded on Jun 2, 2026: 5,700 calls and 1,000 puts, or 0.18 puts for each call.",
            "4,410 contracts were open as of Jun 1, 2026: 400 calls and 4,010 puts. What traded comes to 152% of that.",
            "The source puts implied volatility at 31.4% a year for options at the money that expire on Jun 5, 2026.");
        assertThat(said.large()).containsExactly(
            "5,200 of the AAPL 272.5 calls expiring Jun 19, 2026 traded today against 310 open.");
        assertThat(said.caution()).contains("estimated").contains("a hedge as easily as a bet");
        assertThat(said.sessions()).singleElement().satisfies(s -> {
            assertThat(s.movePct()).isEqualByComparingTo("1.84");
            assertThat(s.moveExpiresOn()).isEqualTo(DAY.plusDays(3));
            assertThat(s.volume()).isEqualTo(6700);
        });
        assertThat(said.toString().toLowerCase()).doesNotContain("bullish").doesNotContain("bearish")
            .doesNotContain("someone").doesNotContain("earnings");

        clock.at(DAY.plusDays(1), "09:00");
        assertThat(options.of(user, "AAPL").large().getFirst()).contains("traded on Jun 2, 2026 against");
    }

    @Test
    @DisplayName("nineteen earlier sessions are not enough and it says how many there are")
    void nineteen() {
        var said = after(19, 900_000, 900_000);
        assertThat(said.unusual()).isEmpty();
        assertThat(said.history()).isEqualTo("There is not enough history yet to say what is unusual for it: "
            + "20 earlier sessions are needed, and 19 are kept.");
    }

    @Test
    @DisplayName("twenty rank it, and both the volume and the puts to calls are named with the count")
    void twenty() {
        var said = after(20, 200_000, 212_000);
        assertThat(said.history()).isNull();
        assertThat(said.unusual()).containsExactly(
            "AAPL options traded 412,000 contracts today, more than on 20 of the 20 earlier sessions kept.",
            "AAPL options traded 1.06 puts for each call today, more than on 20 of the 20 earlier sessions kept.");
    }

    @Test
    @DisplayName("volume above 19 of 20 is unusual and above 18 is not")
    void volumeBoundary() {
        // The earlier sessions had 1500 + 11 for each: the 20th had 1720, the 19th 1709 and the 18th 1698.
        assertThat(after(20, 1600, 110).unusual()).containsExactly(
            "AAPL options traded 1,710 contracts today, more than on 19 of the 20 earlier sessions kept.");
        jdbc.update("DELETE FROM option_reading WHERE day = ?", Date.valueOf(DAY));
        answers("AAPL", session(DAY, 1600, 109, true));
        options.fill(user);
        assertThat(options.of(user, "AAPL").unusual()).as("equal to the 19th").isEmpty();
    }

    @Test
    @DisplayName("puts to calls above 19 of 20 is unusual and above 18 is not")
    void ratioBoundary() {
        // Fewer calls make it higher: the oldest had 501 for 1010, 0.4960, and the one after 502 for 1020, 0.4922.
        assertThat(after(20, 1000, 493).unusual()).containsExactly(
            "AAPL options traded 0.49 puts for each call today, more than on 19 of the 20 earlier sessions kept.");
        jdbc.update("DELETE FROM option_reading WHERE day = ?", Date.valueOf(DAY));
        answers("AAPL", session(DAY, 1000, 492, true));
        options.fill(user);
        assertThat(options.of(user, "AAPL").unusual()).isEmpty();
    }

    @Test
    @DisplayName("a session of which only a part was read is never ranked, and none is held against it")
    void aPart() {
        watch("AAPL");
        history("AAPL", 20);
        closed(DAY, "AAPL");
        answers("AAPL", session(DAY, 900_000, 900_000, false));
        options.fill(user);
        assertThat(options.of(user, "AAPL").unusual()).isEmpty();
        assertThat(options.of(user, "AAPL").history()).startsWith("Not all of its contracts were read");

        jdbc.update("UPDATE option_reading SET whole = (day = ?), summary = jsonb_set(summary, '{whole}', 'true')",
            Date.valueOf(DAY));
        assertThat(options.of(user, "AAPL").history()).contains("and 0 are kept");
    }

    // ---------- the brief ----------

    @Test
    @DisplayName("what is unusual is in the next brief once, with two large contracts in all, and not the next day")
    void briefedOnce() {
        watch("MSFT");
        closed(DAY, "MSFT");
        answers("MSFT", session(DAY, 10, 10, true, large("put", "400", 7000, 0), large("put", "390", 600, 1)));
        watch("AAPL");
        history("AAPL", 20);
        closed(DAY, "AAPL");
        answers("AAPL", session(DAY, 400_000, 12_000, true, large("call", "270", 5200, 310)));
        assertThat(options.fill(user)).isEqualTo(2);

        assertThat(lines()).startsWith("Options, estimated from a delayed feed:",
            "• AAPL options traded 412,000 contracts today, more than on 20 of the 20 earlier sessions kept.",
            "• 7,000 of the MSFT 400 puts expiring Jun 19, 2026 traded today against 0 open.",
            "• 5,200 of the AAPL 270 calls expiring Jun 19, 2026 traded today against 310 open.");
        assertThat(lines().toString()).doesNotContain("ptions").doesNotContain("390");
        clock.at(DAY.plusDays(1), "08:30");
        assertThat(lines().toString()).doesNotContain("ptions").doesNotContain("AAPL");
    }

    @Test
    @DisplayName("the morning after, the session is named by its date")
    void theMorningAfter() {
        after(20, 400_000, 12_000);
        clock.at(DAY.plusDays(1), "08:30");
        assertThat(lines()).contains("• AAPL options traded 412,000 contracts on Jun 2, 2026, more than on 20 of the "
            + "20 earlier sessions kept.");
    }

    @Test
    @DisplayName("nothing unusual says nothing, and a large contract alone sends no brief and is no news")
    void quiet() {
        watch("AAPL");
        closed(DAY, "AAPL");
        answers("AAPL", session(DAY, 5000, 1000, true, large("call", "270", 5200, 310)));
        options.fill(user);
        var run = briefs.send(user, 3);
        assertThat(run.sent()).isFalse();
        assertThat(run.body()).doesNotContain("ptions").doesNotContain("270");

        // With something else to say, it is in it.
        watch("MSFT");
        history("MSFT", 20);
        closed(DAY, "MSFT");
        answers("MSFT", session(DAY, 400_000, 12_000, true));
        options.fill(user);
        assertThat(briefs.send(user, null).body()).contains("MSFT options traded").contains("5,200 of the AAPL 270 calls");
    }

    @Test
    @DisplayName("a session from last week is history and is in no brief")
    void old() {
        after(20, 400_000, 12_000);
        clock.at(DAY.plusDays(5), "08:30");
        assertThat(lines().toString()).doesNotContain("ptions");
    }
}

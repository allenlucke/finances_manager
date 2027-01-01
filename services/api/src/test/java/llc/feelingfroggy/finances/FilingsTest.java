package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.Dividend;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketDataOff;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketStatus;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolActions;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolFilings;
import llc.feelingfroggy.finances.ai.MarketDataClient.WireFiling;
import llc.feelingfroggy.finances.repo.ReminderRepository;
import llc.feelingfroggy.finances.service.BriefService;
import llc.feelingfroggy.finances.service.DigestService;
import llc.feelingfroggy.finances.service.EventStudyService;
import llc.feelingfroggy.finances.service.FilingService;
import llc.feelingfroggy.finances.service.GivingService;
import llc.feelingfroggy.finances.service.HiddenFindings;
import llc.feelingfroggy.finances.service.JournalService;
import llc.feelingfroggy.finances.service.NoticePreferences;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.service.OptionWatchService;
import llc.feelingfroggy.finances.service.PortfolioService;
import llc.feelingfroggy.finances.service.PriceLookupService;
import llc.feelingfroggy.finances.service.RecurringService;
import llc.feelingfroggy.finances.service.RefreshService;
import llc.feelingfroggy.finances.service.StatementMatchService;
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
 * What companies filed, from the first time a share is asked about to the brief that says it (M13c), worked
 * by hand on a clock moved by hand. The reader is stubbed at the client. Tuesday, June 2, 2026.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Company filings and coming dividends")
class FilingsTest extends PostgresIntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 6, 2);
    private static final String OFF = "Company filings are off. Set SEC_CONTACT_EMAIL.";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private JournalService journal;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private ReminderRepository reminders;
    @Autowired private RecurringService recurring;
    @Autowired private NoticePreferences preferences;
    @Autowired private GivingService giving;
    @Autowired private RefreshService refresh;
    @Autowired private HiddenFindings hidden;
    @Autowired private StatementMatchService statements;
    @Autowired private PortfolioService portfolio;
    @Autowired private SymbolService symbols;
    @Autowired private PriceLookupService lookups;
    @Autowired private EventStudyService studies;
    @Autowired private OptionWatchService options;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private final Notifier notifier = mock(Notifier.class);
    private final MovedClock clock = new MovedClock();
    private ApiClient api;
    private FilingService filings;
    private SymbolProfileService profiles;
    private DigestService digest;
    private BriefService briefs;
    private long user;
    private long books;
    private int number;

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
        filings = new FilingService(symbols, marketData, jdbc, clock, transactions);
        profiles = new SymbolProfileService(symbols, lookups, marketData, jdbc, clock);
        digest = new DigestService(jdbc, reminders, recurring, preferences, clock, giving, refresh, hidden, statements,
            portfolio, filings);
        briefs = new BriefService(jdbc, digest, preferences, notifier, clock, transactions,
            new UnusualMoveService(jdbc, clock), filings, profiles, studies, options, journal, new SymbolNames(jdbc));
        clock.at(DAY, "09:00");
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

    private void hold(String symbol, long in) {
        long account = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", in, "name", "Holds " + symbol,
            "accountType", "brokerage")).id();
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, market_value)
            VALUES (?, ?, ?, ?, 300, 1000)
            """, user, account, security(symbol), DAY.minusDays(1));
    }

    private void said(String symbol, String kind) {
        security(symbol);
        jdbc.update("UPDATE security SET security_type = ?, type_said_by = 'person', type_said_at = now() "
            + "WHERE symbol = ?", kind, symbol);
    }

    private WireFiling filing(String form, String kind, LocalDate on, String time, List<String> items,
                              String... words) {
        return new WireFiling("0000320193-26-%06d".formatted(++number), form, on,
            time == null ? null : MovedClock.moment(on, time), items, kind, List.of(words), "doc" + number + ".htm");
    }

    private void sec(String symbol, List<WireFiling> has) {
        when(marketData.filings(eq(symbol), any())).thenReturn(
            new SymbolFilings(has.isEmpty() ? "nothing_in_range" : "found", null, 320193L, has));
    }

    private List<String> lines() {
        return briefs.send(user, null).body().lines().toList();
    }

    private static List<String> texts(List<DigestService.Item> items) {
        return items.stream().filter(i -> "filing".equals(i.kind())).map(DigestService.Item::text).toList();
    }

    // ---------- from the first answer to the brief ----------

    @Test
    @DisplayName("the first answer is history, a new filing is in the next brief once, and not in the one after")
    void newOnce() {
        watch("AAPL");
        var old = new ArrayList<>(List.of(
            filing("10-Q", "quarterly_report", DAY.minusDays(30), "15:00", List.of(), "quarterly report"),
            // The same day, an hour before the share was first asked about.
            filing("8-K", "results", DAY, "08:00", List.of("2.02"), "results")));
        sec("AAPL", old);
        assertThat(filings.fill(user)).isEqualTo(1);
        verify(marketData).filings("AAPL", DAY.minusYears(1));
        assertThat(lines().toString()).doesNotContain("AAPL").doesNotContain("Filed");
        assertThat(filings.of(user, "AAPL").reports().count()).isEqualTo(2);

        // Within the hour nobody is asked.
        clock.at(DAY, "09:59");
        assertThat(filings.fill(user)).isZero();

        old.add(filing("8-K", "results", DAY, "15:30", List.of("2.02", "9.01"), "results"));
        old.add(filing("8-K/A", "event", DAY, "15:31", List.of("5.02", "7.01"), "departure", "Regulation FD disclosure"));
        old.add(filing("10-K", "annual_report", DAY.plusDays(1), "19:00", List.of(), "annual report"));
        old.add(filing("SC 13G", "large_holder", DAY.plusDays(1), null, List.of(), "large holder"));
        sec("AAPL", old);
        clock.at(DAY.plusDays(1), "19:30");
        assertThat(filings.fill(user)).isEqualTo(1);
        verify(marketData).filings("AAPL", DAY.minusDays(7));

        assertThat(lines()).startsWith("Filed with the SEC:",
            "• AAPL filed its annual report (10-K) on Jun 3, 2026.",
            "• AAPL: a large holder filing (SC 13G) on Jun 3, 2026.",
            "• AAPL filed an 8-K/A on Jun 2, 2026: departure; Regulation FD disclosure.",
            "• AAPL filed its results (8-K) on Jun 2, 2026.");
        clock.at(DAY.plusDays(2), "08:30");
        filings.fill(user);
        assertThat(lines().toString()).doesNotContain("AAPL").doesNotContain("Filed");
    }

    @Test
    @DisplayName("insiders' filings and forms with no plain name are counted, and the second alone sends no brief")
    void counted() {
        watch("AAPL", "MSFT");
        sec("AAPL", List.of());
        sec("MSFT", List.of());
        filings.fill(user);
        briefs.send(user, null);

        clock.at(DAY, "11:55");
        sec("MSFT", List.of(filing("424B2", "other", DAY, "11:00", List.of()),
            filing("DEF 14A", "other", DAY, "11:01", List.of())));
        filings.fill(user);
        clock.at(DAY, "12:00");
        clearInvocations(notifier);
        assertThat(briefs.send(user, 2).sent()).isFalse();
        verify(notifier, never()).send(anyString(), anyString());

        clock.at(DAY, "16:00");
        sec("AAPL", List.of(filing("4", "insider", DAY, "13:00", List.of(), "insider filing"),
            filing("4", "insider", DAY, "13:01", List.of(), "insider filing"),
            filing("4/A", "insider", DAY, "13:02", List.of(), "insider filing")));
        filings.fill(user);
        clock.at(DAY, "16:30");
        var evening = briefs.send(user, 3);
        assertThat(evening.sent()).isTrue();
        // What the quiet brief did not send is in this one.
        assertThat(evening.body()).startsWith("Filed with the SEC:\n• AAPL: 3 insider filings.\n• MSFT: 2 other filings.");
        assertThat(evening.body()).doesNotContain("bought").doesNotContain("sold");
    }

    @Test
    @DisplayName("a brief no channel took has not said it")
    void notTaken() {
        watch("AAPL");
        sec("AAPL", List.of());
        filings.fill(user);
        briefs.send(user, null);
        clock.at(DAY, "12:00");
        sec("AAPL", List.of(filing("8-K", "results", DAY, "11:00", List.of("2.02"), "results")));
        filings.fill(user);
        doThrow(new Notifier.NotificationFailed("ntfy answered 500")).when(notifier).send(anyString(), anyString());
        assertThat(lines().toString()).contains("AAPL filed its results");
        org.mockito.Mockito.doNothing().when(notifier).send(anyString(), anyString());
        assertThat(lines().toString()).contains("AAPL filed its results");
        assertThat(lines().toString()).doesNotContain("AAPL filed");
    }

    @Test
    @DisplayName("earlier statements that cannot be relied on need a look, once in a brief, and hidden stay hidden")
    void serious() {
        watch("AAPL");
        sec("AAPL", List.of(filing("8-K", "event", DAY.minusDays(3), "09:00", List.of("4.02"), "old")));
        filings.fill(user);
        assertThat(texts(digest.compose(user))).as("history").isEmpty();
        briefs.send(user, null);

        clock.at(DAY, "12:00");
        var bad = filing("8-K", "event", DAY, "11:00", List.of("4.02", "9.01"), "non-reliance");
        var fine = filing("8-K", "event", DAY, "11:01", List.of("8.01"), "other events");
        sec("AAPL", List.of(bad, fine));
        filings.fill(user);

        var item = digest.compose(user).stream().filter(i -> "filing".equals(i.kind())).toList();
        assertThat(item).containsExactly(new DigestService.Item("filing", "medium",
            "AAPL reported that earlier financial statements cannot be relied on (item 4.02) in the 8-K filed Jun 2, 2026.",
            "/markets/AAPL", "filing:" + bad.accessionNumber()));
        var said = lines();
        assertThat(said).contains("• AAPL filed an 8-K on Jun 2, 2026: other events.", "• New: " + item.getFirst().text());
        assertThat(said.toString()).as("said in one place").doesNotContain("non-reliance");

        digest.hide(user, item.getFirst().key(), null, "person");
        assertThat(texts(digest.compose(user))).isEmpty();
        for (int days : List.of(1, 20)) {
            clock.at(DAY.plusDays(days), "12:00");
            filings.fill(user);
            assertThat(texts(digest.compose(user))).isEmpty();
        }
        assertThat(digest.hidden(user)).extracting(DigestService.HiddenItem::key).contains(item.getFirst().key());

        // A second one is another matter, and after 30 days neither is on the list.
        clock.at(DAY.plusDays(20), "14:00");
        sec("AAPL", List.of(filing("8-K", "results", DAY.plusDays(20), "13:30", List.of("1.03", "2.06"), "x")));
        filings.fill(user);
        assertThat(texts(digest.compose(user))).containsExactly("AAPL reported a bankruptcy or receivership (item 1.03), "
            + "and a material impairment (item 2.06) in the 8-K filed Jun 22, 2026.");
        clock.at(DAY.plusDays(51), "14:00");
        assertThat(texts(digest.compose(user))).isEmpty();
    }

    // ---------- who is asked about ----------

    @Test
    @DisplayName("a fund, a coin, cash and someone else's shares are never asked about, and a few are at a time")
    void whoIsAsked() {
        long theirs = api.postJson("/api/v1/entities", Map.of("name", "Kept for another", "kind", "held")).id();
        hold("MSFT", theirs);
        hold("NVDA", books);
        watch("VTI", "BND", "BTC/USD", "AAPL");
        said("VTI", "etf");
        said("BND", "mutual_fund");
        said("NVDA", "equity");
        when(marketData.filings(any(), any())).thenReturn(new SymbolFilings("nothing_in_range", null, 1L, List.of()));

        assertThat(filings.fill(user)).isEqualTo(2);

        verify(marketData).filings(eq("AAPL"), any());
        verify(marketData).filings(eq("NVDA"), any());
        for (String never : List.of("VTI", "BND", "BTC/USD", "MSFT")) {
            verify(marketData, never()).filings(eq(never), any());
        }
        assertThat(filings.of(user, "VTI").outcome()).isEqualTo("not_applicable");
        assertThat(filings.of(user, "VTI").says()).contains("only companies are looked up");
        assertThat(filings.of(user, "BTC/USD").says()).isEqualTo("A coin files nothing with the SEC.");

        // Three more are three, and the oldest answer waits for the next refresh.
        watch("ZZA", "ZZB", "ZZC");
        clock.at(DAY, "10:30");
        clearInvocations(marketData);
        assertThat(filings.fill(user)).isEqualTo(3);
        verify(marketData, never()).filings(eq("AAPL"), any());
        assertThat(filings.fill(user)).isEqualTo(2);
        verify(marketData).filings(eq("AAPL"), any());
    }

    @Test
    @DisplayName("overnight and at a weekend only a share never answered about is asked for")
    void closedHours() {
        watch("AAPL");
        sec("AAPL", List.of());
        clock.at(DAY, "23:00");
        assertThat(filings.fill(user)).isEqualTo(1);
        clock.at(DAY.plusDays(1), "04:59");
        assertThat(filings.fill(user)).isZero();
        clock.at(DAY.plusDays(4), "12:00");
        assertThat(filings.fill(user)).as("a Saturday").isZero();
        clock.at(DAY.plusDays(6), "05:00");
        assertThat(filings.fill(user)).as("six on Monday, in New York").isEqualTo(1);
    }

    // ---------- answers that are not filings ----------

    @Test
    @DisplayName("each kind of nothing has its own sentence, and could not ask never replaces an answer")
    void eachKindOfNothing() {
        assertThat(filings.of(user, "NEWONE").outcome()).isEqualTo("not_asked");
        security("MSFT");
        assertThat(filings.of(user, "MSFT").says()).isEqualTo("Filings are looked up for what you hold or watch. Watch it first.");
        watch("AAPL");
        assertThat(filings.of(user, "AAPL").says()).startsWith("Its filings have not been looked up yet.");

        when(marketData.filings(any(), any())).thenThrow(new MarketDataOff(OFF));
        assertThat(filings.fill(user)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM filing_lookup", Integer.class)).isZero();
        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null, null, null, OFF));
        var off = filings.of(user, "AAPL");
        assertThat(List.of(off.outcome(), off.says())).containsExactly("off", OFF);
        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null));

        org.mockito.Mockito.doReturn(new SymbolFilings("could_not_ask", "The SEC refused the request (429)", null, null))
            .when(marketData).filings(any(), any());
        filings.fill(user);
        var failed = filings.of(user, "AAPL");
        assertThat(failed.outcome()).isEqualTo("could_not_ask");
        assertThat(failed.says()).isEqualTo(
            "The SEC refused the request (429). It is tried again after Jun 2, 2026, 10:00 AM.");
        assertThat(filings.fill(user)).as("not for an hour").isZero();

        clock.at(DAY, "10:00");
        org.mockito.Mockito.doReturn(new SymbolFilings("nothing_in_range", null, 320193L, List.of()))
            .when(marketData).filings(any(), any());
        filings.fill(user);
        var none = filings.of(user, "AAPL");
        assertThat(none.outcome()).isEqualTo("nothing_in_range");
        assertThat(none.says()).isEqualTo("The SEC has no filings from it since Jun 2, 2025.");

        clock.at(DAY, "11:00");
        org.mockito.Mockito.doReturn(new SymbolFilings("could_not_ask", "The SEC answered 500", null, null))
            .when(marketData).filings(any(), any());
        filings.fill(user);
        assertThat(filings.of(user, "AAPL").says()).isEqualTo("The SEC has no filings from it since Jun 2, 2025. "
            + "This is from Jun 2, 2026, 10:00 AM. The SEC answered 500.");

        clock.at(DAY, "12:00");
        org.mockito.Mockito.doReturn(new SymbolFilings("not_carried", null, null, List.of()))
            .when(marketData).filings(any(), any());
        filings.fill(user);
        var no = filings.of(user, "AAPL");
        assertThat(no.outcome()).isEqualTo("not_carried");
        assertThat(no.says()).contains("does not have this ticker").contains("after Jul 2, 2026");
        clock.at(DAY.plusDays(29), "12:00");
        assertThat(filings.fill(user)).isZero();
        clock.at(DAY.plusDays(30), "12:00");
        assertThat(filings.fill(user)).isEqualTo(1);
    }

    @Test
    @DisplayName("the page reads what is kept, asks nobody, and its links are made of the parts")
    void thePage() {
        watch("AAPL");
        var odd = new WireFiling("0000320193-26-000900", "8-K", DAY, null, List.of(), "event", List.of(), "../evil.htm");
        sec("AAPL", List.of(odd, filing("4", "insider", DAY, null, List.of(), "insider filing"),
            filing("40-F", "other", DAY, null, List.of())));
        filings.fill(user);
        clearInvocations(marketData);

        var page = api.get("/api/v1/market/symbols/filings?symbol=aapl");

        assertThat(page.status()).as(page.body()).isEqualTo(200);
        verify(marketData, never()).filings(any(), any());
        assertThat(page.json().get("outcome").asString()).isEqualTo("found");
        assertThat(page.json().get("says").isNull()).isTrue();
        assertThat(page.json().get("reports").get("newest").get(0).get("url").isNull()).isTrue();
        assertThat(page.json().get("insider").get("newest").get(0).get("url").asString())
            .isEqualTo("https://www.sec.gov/Archives/edgar/data/320193/000032019326000001/doc1.htm");
        assertThat(page.json().get("other").get("count").asInt()).isEqualTo(1);
    }

    // ---------- dividends coming ----------

    private void pays(String symbol, Dividend... dividends) {
        when(marketData.actions(eq(symbol), anyBoolean())).thenReturn(new SymbolActions("found", "alpaca", false, null,
            DAY.minusYears(5), List.of(dividends), List.of()));
    }

    private static Dividend dividend(LocalDate on, String amount) {
        return new Dividend(on, new BigDecimal(amount), on.plusDays(20), false);
    }

    @Test
    @DisplayName("an ex-dividend date in the next 3 days is said once, for what is held, with no total")
    void exDividend() {
        hold("AAPL", books);
        hold("MSFT", books);
        watch("NVDA");
        pays("AAPL", dividend(DAY.plusDays(3), "0.2700"), dividend(DAY.minusDays(90), "0.26"));
        pays("MSFT", dividend(DAY.plusDays(4), "0.125"));

        assertThat(profiles.fillActions(user)).isEqualTo(2);
        verify(marketData, never()).actions(eq("NVDA"), anyBoolean());
        assertThat(profiles.fillActions(user)).as("once a day").isZero();

        var first = briefs.send(user, null);
        assertThat(first.body()).startsWith("""
            Dividends coming:
            • AAPL goes ex-dividend on Jun 5, 2026: $0.27 a share.""");
        // 300 shares are held, and nobody is told what that comes to.
        assertThat(first.body()).doesNotContain("81").doesNotContain("MSFT goes");
        assertThat(lines().toString()).doesNotContain("ex-dividend");

        clock.at(DAY.plusDays(1), "09:00");
        assertThat(lines()).contains("• MSFT goes ex-dividend on Jun 6, 2026: $0.125 a share.");
        assertThat(lines().toString()).doesNotContain("ex-dividend");
    }

    @Test
    @DisplayName("every time is a moment and not a day, so what is asked first is asked on New York's day")
    void newYorksDay() {
        watch("AAPL");
        sec("AAPL", List.of());
        // 11:30 at night here is past midnight there.
        clock.at(DAY, "23:30");
        filings.fill(user);
        verify(marketData).filings("AAPL", DAY.plusDays(1).minusYears(1));
        assertThat(jdbc.queryForObject("SELECT first_asked_at FROM filing_lookup", java.time.OffsetDateTime.class)
            .toInstant()).isEqualTo(Instant.parse("2026-06-03T04:30:00Z"));
    }
}

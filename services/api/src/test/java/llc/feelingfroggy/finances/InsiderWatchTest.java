package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.ai.MarketDataClient.ClosesResponse;
import llc.feelingfroggy.finances.ai.MarketDataClient.InsiderFiling;
import llc.feelingfroggy.finances.ai.MarketDataClient.InsiderOwner;
import llc.feelingfroggy.finances.ai.MarketDataClient.InsiderTrade;
import llc.feelingfroggy.finances.ai.MarketDataClient.ListedFiling;
import llc.feelingfroggy.finances.ai.MarketDataClient.ListedFilings;
import llc.feelingfroggy.finances.ai.MarketDataClient.LiveQuote;
import llc.feelingfroggy.finances.ai.MarketDataClient.LiveQuotes;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketDataOff;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketSession;
import llc.feelingfroggy.finances.ai.MarketDataClient.MarketStatus;
import llc.feelingfroggy.finances.ai.MarketDataClient.OfficialClose;
import llc.feelingfroggy.finances.ai.MarketDataClient.OfficialCloses;
import llc.feelingfroggy.finances.ai.MarketDataClient.WireClose;
import llc.feelingfroggy.finances.config.InsiderWatchProperties;
import llc.feelingfroggy.finances.service.InsiderWatchReport;
import llc.feelingfroggy.finances.service.InsiderWatchScheduler;
import llc.feelingfroggy.finances.service.InsiderWatchService;
import llc.feelingfroggy.finances.service.SymbolNames;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.MovedClock;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Insider filings from the SEC's list to the close of the day (M13l), worked by hand on a clock moved by hand.
 * The SEC and the price source are stubbed at the client. Tuesday, June 2, 2026; the clock is Chicago's, so
 * the market opens at 8:30 and closes at 15:00.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Insider filings as they were seen")
class InsiderWatchTest extends PostgresIntegrationTest {

    private static final LocalDate DAY = LocalDate.of(2026, 6, 2);
    private static final String OFF = "Company filings are off. Set SEC_CONTACT_EMAIL.";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private ApplicationContext context;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private final MovedClock clock = new MovedClock();
    private ApiClient api;
    private InsiderWatchService watch;
    private InsiderWatchReport report;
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
        clock.at(DAY, "09:00:00");
        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null));
        open(DAY);
        list();
        quotes(quote("ZZEX", "30.90", "31.00"), quote("SPY", "599.90", "600.00"));
        started();
    }

    /** As after a restart: nothing is remembered but what the database has. */
    private void started() {
        var on = new InsiderWatchProperties(true);
        watch = new InsiderWatchService(marketData, jdbc, clock, on, transactions);
        report = new InsiderWatchReport(jdbc, marketData, new SymbolNames(jdbc), on, clock);
    }

    // ---------- made-up facts ----------

    private void open(LocalDate day) {
        when(marketData.session(day)).thenReturn(new MarketSession(day, MovedClock.moment(day, "08:30"),
            MovedClock.moment(day, "15:00")));
    }

    private static String number(int n) {
        return "0009900001-26-%06d".formatted(n);
    }

    private ListedFiling listed(int n, String form, String accepted) {
        return new ListedFiling(number(n), form, 9900077L, 9900001L, MovedClock.moment(DAY, accepted));
    }

    private void list(ListedFiling... filings) {
        list(false, null, filings);
    }

    private void list(boolean full, Instant secClock, ListedFiling... filings) {
        when(marketData.insiderNewest()).thenReturn(new ListedFilings("found", null, null, List.of(filings), full, 0,
            secClock));
    }

    private InsiderFiling bought(int n, long company, String symbol, String accepted) {
        return new InsiderFiling(number(n), "found", null, null, "4", MovedClock.moment(DAY, accepted), company,
            "EXAMPLE WIDGETS INC", symbol, List.of(new InsiderOwner(false, true, false)),
            List.of(new InsiderTrade("P", true, new BigDecimal("10000"), new BigDecimal("30.50"))));
    }

    private void says(int n, InsiderFiling filing) {
        when(marketData.insiderFiling(anyLong(), eq(number(n)))).thenReturn(filing);
    }

    private static LiveQuote quote(String symbol, String bid, String ask) {
        Instant at = MovedClock.moment(DAY, "09:59:59");
        return new LiveQuote(symbol, bid == null ? null : new BigDecimal(bid), ask == null ? null : new BigDecimal(ask),
            at, null, null, "alpaca", "iex");
    }

    private void quotes(LiveQuote... quotes) {
        when(marketData.liveQuotes(any())).thenReturn(new LiveQuotes(Arrays.asList(quotes)));
    }

    private void lookAt(String time) {
        clock.at(DAY, time);
        watch.look(user);
    }

    private String verdict(int n) {
        return jdbc.queryForObject("SELECT verdict FROM insider_filing_seen WHERE accession_number = ?", String.class,
            number(n));
    }

    private InsiderWatchReport.Report kept() {
        return report.of(user);
    }

    private static List<String> outcomes(InsiderWatchReport.Purchase p) {
        return p.quotes().stream().map(InsiderWatchReport.Quoted::outcome).toList();
    }

    // ---------- from the list to the close ----------

    @Test
    @DisplayName("a purchase is timed, priced at sight, at 1 and at 5 minutes, and at the close, beside SPY")
    void theWholeWay() {
        lookAt("10:00:45");
        list(listed(1, "4", "10:00:20"));
        says(1, bought(1, 9900001L, "ZZEX", "10:00:21"));
        lookAt("10:00:50");
        watch.work(user);

        verify(marketData).liveQuotes(List.of("ZZEX", "SPY"));
        quotes(quote("ZZEX", "31.10", "31.20"), quote("SPY", "600.90", "601.00"));
        clock.at(DAY, "10:01:49");
        watch.work(user);
        verify(marketData, times(1)).liveQuotes(any());
        clock.at(DAY, "10:01:50");
        watch.work(user);
        // The source has SPY and nothing for the share.
        quotes(quote("SPY", "601.90", "602.00"));
        clock.at(DAY, "10:05:51");
        watch.work(user);

        var p = kept().purchases().getFirst();
        assertThat(p.seconds()).as("by the filing's own header").isEqualByComparingTo("29.0");
        assertThat(p.timed()).isTrue();
        assertThat(p.dollars()).isEqualByComparingTo("305000");
        assertThat(p.lowestPrice()).isEqualByComparingTo("30.50");
        assertThat(p.relationship()).isEqualTo("director");
        assertThat(p.name()).isEqualTo("EXAMPLE WIDGETS");
        assertThat(outcomes(p)).containsExactly("had", "had", "no_quote");
        assertThat(p.quotes().getFirst().ask()).isEqualByComparingTo("31.00");
        assertThat(p.quotes().getFirst().note()).isEqualTo("one exchange (IEX)");
        assertThat(p.quotes().get(1).ask()).isEqualByComparingTo("31.20");
        assertThat(p.quotes().getLast().ask()).as("not had is not zero").isNull();
        assertThat(p.quotes().getLast().note()).isEqualTo("The price source has no quote for it.");
        assertThat(p.movePct()).isNull();
        assertThat(p.closeNote()).isEqualTo("The close is not in yet.");

        // Before 8:16 PM in New York nobody is asked, and after it once an hour until it comes.
        clock.at(DAY, "19:15:00");
        watch.fillCloses(user);
        verify(marketData, never()).officialCloses(any());
        when(marketData.officialCloses(List.of("ZZEX", "SPY"))).thenReturn(new OfficialCloses(DAY, null,
            List.of(new OfficialClose("SPY", new BigDecimal("606"), null, "alpaca")), List.of()));
        clock.at(DAY, "19:16:00");
        watch.fillCloses(user);
        watch.fillCloses(user);
        verify(marketData, times(1)).officialCloses(any());
        assertThat(kept().purchases().getFirst().close()).isNull();
        when(marketData.officialCloses(List.of("ZZEX", "SPY"))).thenReturn(new OfficialCloses(DAY, null,
            List.of(new OfficialClose("SPY", new BigDecimal("606"), null, "alpaca"),
                new OfficialClose("ZZEX", new BigDecimal("31.62"), null, "alpaca")), List.of()));
        clock.at(DAY, "20:16:00");
        watch.fillCloses(user);

        var done = kept();
        p = done.purchases().getFirst();
        assertThat(p.movePct()).isEqualByComparingTo("2.00");
        assertThat(p.spyMovePct()).isEqualByComparingTo("1.00");
        assertThat(p.closeFrom()).isEqualTo("official");
        assertThat(done.moves().counted()).isEqualTo(1);
        assertThat(done.moves().average()).as("one case gets no average").isNull();
        assertThat(done.moves().says()).isEqualTo(
            "Too few to say: 1 purchase so far with an ask when it was seen and a close.");
        assertThat(done.cautions().getFirst()).startsWith("This is a record of what was seen. Nothing was bought");
        assertThat(done.cautions().toString()).contains("one exchange (IEX)", "too few to say");
        assertThat(done.seen().says()).startsWith("Too few to say much. Of 1 filing timed, half were seen within 29.0");

        for (String table : List.of("trade_order", "price_alert", "alert_event", "digest_run", "watchlist", "security")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class)).as(table).isZero();
        }
    }

    @Test
    @DisplayName("a close nobody had while its day was the newest comes from the daily closes")
    void anOlderClose() {
        purchase(1, 9900001L, "ZZEX");
        LocalDate next = DAY.plusDays(1);
        when(marketData.officialCloses(any())).thenReturn(new OfficialCloses(next, null,
            List.of(new OfficialClose("SPY", new BigDecimal("900"), null, "alpaca"),
                new OfficialClose("ZZEX", new BigDecimal("900"), null, "alpaca")), List.of()));
        for (String s : List.of("ZZEX", "SPY")) {
            when(marketData.closes(s, DAY, DAY, false)).thenReturn(new ClosesResponse(s,
                List.of(new WireClose(DAY, new BigDecimal("ZZEX".equals(s) ? "30.38" : "594"), BigDecimal.ONE, "alpaca")),
                "found", List.of(), false, null));
        }
        clock.at(next, "20:00:00");
        watch.fillCloses(user);
        var p = kept().purchases().getFirst();
        assertThat(p.closeFrom()).isEqualTo("daily");
        assertThat(p.movePct()).isEqualByComparingTo("-2.00");
        assertThat(p.spyMovePct()).isEqualByComparingTo("-1.00");
        verify(marketData, never()).closes(anyString(), any(), any(), eq(true));
    }

    private void purchase(int n, long company, String symbol) {
        lookAt("10:00:00");
        list(listed(n, "4", "10:00:01"));
        says(n, bought(n, company, symbol, "10:00:01"));
        lookAt("10:00:03");
        watch.work(user);
    }

    // ---------- once, and only what should be read ----------

    @Test
    @DisplayName("a filing is kept once and read once, however often it is on the list, and after a restart too")
    void once() {
        purchase(1, 9900001L, "ZZEX");
        lookAt("10:00:05");
        watch.work(user);
        started();
        lookAt("10:00:08");
        watch.work(user);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM insider_filing_seen", Integer.class)).isEqualTo(1);
        assertThat(kept().recorded()).isEqualTo(1);
        verify(marketData, times(1)).insiderFiling(anyLong(), anyString());
        assertThat(jdbc.queryForObject("SELECT looks FROM insider_watch_day", Integer.class)).isEqualTo(4);
    }

    @Test
    @DisplayName("the same company again inside 30 days is not recorded, another company is, and so is it after 30")
    void thirtyDays() {
        purchase(1, 9900001L, "ZZEX");
        says(2, bought(2, 9900001L, "ZZEX", "10:00:04"));
        says(3, bought(3, 9900002L, "ZZTW", "10:00:04"));
        list(listed(2, "4", "10:00:04"), listed(3, "4", "10:00:04"));
        lookAt("10:00:06");
        watch.work(user);
        assertThat(List.of(verdict(1), verdict(2), verdict(3)))
            .containsExactly("recorded", "company_repeated", "recorded");

        jdbc.update("UPDATE insider_filing_seen SET first_seen_at = first_seen_at - interval '30 days'");
        says(4, bought(4, 9900001L, "ZZEX", "10:00:07"));
        list(listed(4, "4", "10:00:07"));
        lookAt("10:00:09");
        watch.work(user);
        assertThat(verdict(4)).isEqualTo("recorded");
    }

    @Test
    @DisplayName("an amendment, one from before the open and one found long after a gap are kept and not read")
    void notRead() {
        list(listed(1, "4/A", "09:59:58"), listed(2, "4", "08:29:59"), listed(3, "4", "09:49:59"),
            listed(4, "4", "09:50:00"));
        lookAt("10:00:00");
        watch.work(user);
        assertThat(verdict(1)).isEqualTo("amendment");
        assertThat(verdict(2)).isEqualTo("before_open");
        assertThat(verdict(3)).isEqualTo("seen_too_late");
        verify(marketData, times(1)).insiderFiling(anyLong(), anyString());
        verify(marketData).insiderFiling(9900077L, number(4));

        var seen = kept().seen();
        assertThat(seen.filings()).isEqualTo(4);
        assertThat(seen.timed()).as("it was the first look of the day").isZero();
        assertThat(seen.median()).isNull();
        assertThat(seen.says()).contains("nothing is known yet");
    }

    @Test
    @DisplayName("the median and the spread are of the filings seen while it was being looked at steadily")
    void spread() {
        list(listed(90, "4", "09:59:00"));
        lookAt("10:00:00");
        list(listed(1, "4/A", "09:59:55"), listed(2, "4/A", "09:59:45"), listed(3, "4/A", "09:59:35"),
            listed(4, "4/A", "09:59:25"), listed(5, "4/A", "09:59:05"));
        lookAt("10:00:05");
        // After a gap of 11 seconds.
        list(listed(6, "4/A", "10:00:15"));
        lookAt("10:00:16");

        var seen = kept().seen();
        assertThat(seen.filings()).isEqualTo(7);
        assertThat(seen.timed()).isEqualTo(5);
        assertThat(seen.median()).isEqualByComparingTo("30");
        assertThat(seen.quarter()).isEqualByComparingTo("20");
        assertThat(seen.threeQuarters()).isEqualByComparingTo("40");
        assertThat(seen.fastest()).isEqualByComparingTo("10");
        assertThat(seen.slowest()).isEqualByComparingTo("60");
        assertThat(seen.says()).contains("half were seen within 30.0 seconds", "20.0 to 40.0 seconds", "2 more are not timed");
    }

    // ---------- when nothing is asked ----------

    @Test
    @DisplayName("outside market hours, on a weekend and on a holiday the SEC is not asked")
    void shut() {
        for (String time : List.of("08:29:59", "15:00:00", "23:00:00")) {
            lookAt(time);
        }
        clock.at(DAY.plusDays(4), "10:00:00");
        watch.look(user);
        verify(marketData, never()).session(any());

        LocalDate holiday = LocalDate.of(2026, 6, 19);
        when(marketData.session(holiday)).thenReturn(new MarketSession(holiday, null, null));
        clock.at(holiday, "10:00:00");
        watch.look(user);
        watch.look(user);
        watch.work(user);
        verify(marketData, times(1)).session(holiday);

        LocalDate half = LocalDate.of(2026, 11, 27);
        when(marketData.session(half)).thenReturn(new MarketSession(half, MovedClock.moment(half, "08:30"),
            MovedClock.moment(half, "12:00")));
        clock.at(half, "12:00:00");
        watch.look(user);
        verify(marketData, never()).insiderNewest();
        assertThat(kept().standing()).contains("from 9:30 AM to 4:00 PM in New York");
    }

    @Test
    @DisplayName("turned off it asks nobody, and no timer exists here to run it")
    void turnedOff() {
        assertThat(context.getBeanNamesForType(InsiderWatchScheduler.class)).isEmpty();
        var off = new InsiderWatchProperties(false);
        clearInvocations(marketData);
        clock.at(DAY, "10:00:00");
        var stopped = new InsiderWatchService(marketData, jdbc, clock, off, transactions);
        stopped.look(user);
        stopped.work(user);
        verifyNoInteractions(marketData);

        var screen = api.get("/api/v1/insider-watch").body();
        assertThat(screen).contains("\"on\":false", "INSIDER_WATCH_ENABLED", "No filings have been seen yet.");
    }

    @Test
    @DisplayName("with no contact set nothing is kept, it is not a failure, and the setting is named")
    void noContact() {
        when(marketData.insiderNewest()).thenThrow(new MarketDataOff(OFF));
        when(marketData.status()).thenReturn(new MarketStatus("alpaca", true, null, null, null, OFF));
        lookAt("10:00:00");
        lookAt("10:00:03");
        verify(marketData, times(1)).insiderNewest();
        assertThat(kept().on()).isFalse();
        assertThat(kept().standing()).isEqualTo(OFF);
        assertThat(kept().troubles()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM insider_watch_day", Integer.class)).isZero();
    }

    // ---------- backing off ----------

    @Test
    @DisplayName("refused, the SEC is left alone for the time it was given, after a restart too, and the record says so")
    void refused() {
        lookAt("10:00:00");
        when(marketData.insiderNewest()).thenReturn(new ListedFilings("could_not_ask",
            "The SEC refused the request (429)", 3600, null, false, 0, null));
        lookAt("10:00:03");
        clearInvocations(marketData);
        lookAt("10:30:00");
        started();
        lookAt("10:30:03");
        verify(marketData, never()).insiderNewest();
        assertThat(kept().troubles()).containsExactly("Jun 2, 2026, 10:00 AM: The SEC refused the request (429). "
            + "It looks again after Jun 2, 2026, 11:00 AM, while the market is open.");

        list(listed(1, "4", "10:59:00"));
        lookAt("11:00:03");
        assertThat(kept().troubles().getFirst()).endsWith("It was answered again Jun 2, 2026, 11:00 AM.");
        assertThat(jdbc.queryForObject("SELECT since_last_look FROM insider_filing_seen", BigDecimal.class))
            .as("so it is not timed").isEqualByComparingTo("3603");
    }

    @Test
    @DisplayName("a refusal while reading a filing stops the looking as well, and the filing waits")
    void refusedOnAFiling() {
        lookAt("10:00:00");
        list(listed(1, "4", "10:00:01"), listed(2, "4", "10:00:01"));
        says(1, new InsiderFiling(number(1), "could_not_ask", "The SEC refused the request (403)", 3600, null, null,
            null, null, null, null, null));
        lookAt("10:00:03");
        watch.work(user);
        verify(marketData, times(1)).insiderFiling(anyLong(), anyString());
        clearInvocations(marketData);
        lookAt("10:00:06");
        watch.work(user);
        verify(marketData, never()).insiderNewest();
        verify(marketData, never()).insiderFiling(anyLong(), anyString());
        assertThat(verdict(1)).isNull();
        assertThat(kept().troubles().getFirst()).contains("(403)");
    }

    @Test
    @DisplayName("other trouble waits longer each time, up to a minute, and is one line with its count")
    void trouble() {
        when(marketData.insiderNewest()).thenThrow(new AiServiceException("The market-data service could not be reached."));
        for (int second = 0; second < 200; second++) {
            clock.at(DAY, "10:%02d:%02d".formatted(second / 60, second % 60));
            watch.look(user);
        }
        // At 0, 5, 15, 35, 75, 135 and 195 seconds.
        verify(marketData, times(7)).insiderNewest();
        assertThat(kept().troubles()).hasSize(1);
        assertThat(kept().troubles().getFirst()).contains("That happened 7 times.");
    }

    @Test
    @DisplayName("a full list with nothing on it seen before says some may have been missed")
    void overran() {
        list(true, null, listed(1, "4/A", "09:59:00"));
        lookAt("10:00:00");
        assertThat(kept().troubles()).as("the first look of a day has nothing before it").isEmpty();
        list(true, null, listed(1, "4/A", "09:59:00"), listed(2, "4/A", "09:59:01"));
        lookAt("10:00:03");
        assertThat(kept().troubles()).isEmpty();
        list(true, null, listed(3, "4/A", "09:59:02"));
        lookAt("10:00:06");
        assertThat(kept().troubles()).hasSize(1);
        assertThat(kept().troubles().getFirst()).endsWith("some before them may have been missed.");
    }

    @Test
    @DisplayName("a clock far from the SEC's is a caution with the seconds")
    void clocks() {
        list(false, MovedClock.moment(DAY, "09:59:59"), listed(1, "4/A", "09:59:00"));
        lookAt("10:00:00");
        assertThat(kept().cautions().toString()).doesNotContain("clock");
        jdbc.update("UPDATE insider_filing_seen SET sec_clock_at = first_seen_at + interval '42 seconds'");
        assertThat(kept().cautions().toString()).contains("clock is about 42.0 seconds behind the SEC's");
    }

    // ---------- what could not be had ----------

    @Test
    @DisplayName("a quote that could not be asked for, one due after the close and one nobody was running for each say so")
    void notHad() {
        when(marketData.liveQuotes(any())).thenThrow(new AiServiceException("Alpaca rate limit reached"));
        lookAt("14:58:00");
        list(listed(1, "4", "14:58:01"));
        says(1, bought(1, 9900001L, "ZZEX", "14:58:01"));
        lookAt("14:58:03");
        watch.work(user);
        clock.at(DAY, "14:59:34");
        watch.work(user);

        var p = kept().purchases().getFirst();
        assertThat(outcomes(p)).containsExactly("could_not_ask", "missed", "closed");
        assertThat(p.quotes()).allSatisfy(q -> assertThat(q.ask()).isNull());
        assertThat(p.quotes().getFirst().note()).isEqualTo("It could not be asked. Alpaca rate limit reached.");
        assertThat(p.quotes().getLast().note()).isEqualTo("The market had closed by then.");
        assertThat(p.movePct()).isNull();
    }

    @Test
    @DisplayName("a filing with no ticker is recorded, and no price is asked for it")
    void noTicker() {
        purchase(1, 9900001L, "NONE");
        clock.at(DAY.plusDays(1), "20:00:00");
        watch.fillCloses(user);
        var p = kept().purchases().getFirst();
        assertThat(p.symbol()).isNull();
        assertThat(outcomes(p)).containsOnly("no_ticker");
        assertThat(p.closeNote()).isEqualTo("The filing names no ticker.");
        verify(marketData, never()).liveQuotes(any());
        verify(marketData, never()).officialCloses(any());
        verify(marketData, never()).closes(anyString(), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("a filing that cannot be had yet is tried again a few times, and then said not to have been read")
    void triedAgain() {
        lookAt("10:00:00");
        list(listed(1, "4", "10:00:01"));
        says(1, new InsiderFiling(number(1), "could_not_ask", "The SEC answered 404", null, null, null, null, null,
            null, null, null));
        lookAt("10:00:03");
        for (String time : List.of("10:00:03", "10:00:04", "10:00:05", "10:00:13", "10:00:45", "10:03:00")) {
            clock.at(DAY, time);
            watch.work(user);
        }
        verify(marketData, times(4)).insiderFiling(anyLong(), anyString());
        assertThat(verdict(1)).isEqualTo("not_read");
        assertThat(kept().troubles()).as("the list was still answered").isEmpty();
    }

    @Test
    @DisplayName("with 30 purchases there is an average, beside SPY's")
    void enough() {
        purchase(1, 9900001L, "ZZEX");
        jdbc.update("""
            UPDATE insider_purchase SET close = 31.62, spy_close = 606, close_from = 'official'
            """);
        for (int n = 2; n <= 30; n++) {
            jdbc.update("""
                INSERT INTO insider_filing_seen (user_id, accession_number, form, session_day, kept_under_cik, symbol,
                                                 listed_accepted_at, accepted_at, first_seen_at, since_last_look, verdict)
                SELECT user_id, ?, form, session_day, kept_under_cik, symbol, listed_accepted_at, accepted_at,
                       first_seen_at, since_last_look, verdict FROM insider_filing_seen WHERE accession_number = ?
                """, number(n), number(1));
            jdbc.update("""
                INSERT INTO insider_purchase (user_id, filing_id, session_day, issuer_cik, relationship, dollars,
                                              lowest_price, close, spy_close, close_from)
                SELECT p.user_id, f.id, p.session_day, p.issuer_cik, p.relationship, p.dollars, p.lowest_price, p.close,
                       p.spy_close, p.close_from
                FROM insider_purchase p, insider_filing_seen f WHERE f.accession_number = ? ORDER BY p.id LIMIT 1
                """, number(n));
            jdbc.update("""
                INSERT INTO insider_purchase_quote (user_id, purchase_id, moment, due_at, outcome, ask, spy_ask, source, feed)
                SELECT user_id, (SELECT max(id) FROM insider_purchase), moment, due_at, outcome, ask, spy_ask, source, feed
                FROM insider_purchase_quote WHERE moment = 'sight' ORDER BY id LIMIT 1
                """);
        }
        var all = kept();
        assertThat(all.moves().counted()).isEqualTo(30);
        assertThat(all.moves().says()).isEqualTo("Over 30 purchases, from the ask when each was seen to that day's close, "
            + "the average move was +2.00%, and SPY's over the same hours was +1.00%.");
        assertThat(all.cautions().toString()).doesNotContain("too few");
    }
}

package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.domain.TradeOrder;
import llc.feelingfroggy.finances.repo.TradeOrderRepository;
import llc.feelingfroggy.finances.service.BriefService;
import llc.feelingfroggy.finances.service.CloseHistoryService;
import llc.feelingfroggy.finances.service.DigestService;
import llc.feelingfroggy.finances.service.EventStudyService;
import llc.feelingfroggy.finances.service.FilingService;
import llc.feelingfroggy.finances.service.JournalService;
import llc.feelingfroggy.finances.service.JournalService.Purchase;
import llc.feelingfroggy.finances.service.MarketEventService;
import llc.feelingfroggy.finances.service.MarketService;
import llc.feelingfroggy.finances.service.NotebookService;
import llc.feelingfroggy.finances.service.NotebookService.Idea;
import llc.feelingfroggy.finances.service.NoticePreferences;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.service.OptionWatchService;
import llc.feelingfroggy.finances.service.SymbolNames;
import llc.feelingfroggy.finances.service.SymbolProfileService;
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

/** One sentence of why at each purchase (M13g). It is Friday, July 31, 2026, so 90 days ago is May 2. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("The journal of purchases")
class JournalTest extends PostgresIntegrationTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 7, 31);
    private static final LocalDate JUNE = LocalDate.of(2026, 6, 3);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private MarketService market;
    @Autowired private MarketEventService symbols;
    @Autowired private TradeOrderRepository orders;
    @Autowired private CloseHistoryService closeHistory;
    @Autowired private DigestService digest;
    @Autowired private NoticePreferences preferences;
    @Autowired private FilingService filings;
    @Autowired private SymbolProfileService profiles;
    @Autowired private EventStudyService studies;
    @Autowired private OptionWatchService options;
    @Autowired private PlatformTransactionManager transactions;
    @MockitoBean private MarketDataClient marketData;
    @LocalServerPort private int port;

    private final Notifier notifier = mock(Notifier.class);
    private final MovedClock clock = new MovedClock();
    private ApiClient api;
    private NotebookService notebook;
    private JournalService journal;
    private BriefService briefs;
    private long user;
    private long account;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        account = account(api.get("/api/v1/entities").json().get(0).get("id").asLong(), "Brokerage");
        when(notifier.configured()).thenReturn(true);
        notebook = new NotebookService(jdbc, market, symbols, orders, closeHistory, clock);
        journal = new JournalService(jdbc, notebook, clock);
        briefs = new BriefService(jdbc, digest, preferences, notifier, clock, transactions,
            new UnusualMoveService(jdbc, clock), filings, profiles, studies, options, journal, new SymbolNames(jdbc));
        clock.at(TODAY, "08:31");
    }

    private long account(long books, String name) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", books, "name", name,
            "accountType", "brokerage")).json().get("id").asLong();
    }

    private void moved(long in, String symbol, LocalDate day, String kind, String quantity, String cash, String price,
                       String description) {
        jdbc.update("""
            INSERT INTO security_movement (user_id, account_id, security_id, trade_date, kind, quantity, cash, price,
                                           description, dedupe_key)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """, user, in, market.securityFor(user, symbol).getId(), Date.valueOf(day), kind, new BigDecimal(quantity),
            new BigDecimal(cash), price == null ? null : new BigDecimal(price), description, UUID.randomUUID().toString());
    }

    private void bought(String symbol, LocalDate day) {
        moved(account, symbol, day, "trade", "10", "-1250", null, "YOU BOUGHT MADE UP CORP (" + symbol + ") (Cash)");
    }

    private Purchase only() {
        assertThat(journal.waiting(user).purchases()).hasSize(1);
        return journal.waiting(user).purchases().getFirst();
    }

    // ---------- what a purchase is ----------

    @Test
    @DisplayName("a purchase is listed; a reinvested dividend, a split, shares that moved in, a sale and an exchange are not")
    void realPurchases() {
        bought("MSFT", JUNE);
        moved(account, "AAPL", JUNE, "trade", "0.4", "-5", null, "REINVESTMENT MADE UP CORP (AAPL) (Cash)");
        moved(account, "VTI", JUNE, "trade", "0.02", "-4", "200", "Dividend Reinvestment VTI");
        moved(account, "NVDA", JUNE, "split", "90", "0", null, "STOCK SPLIT MADE UP CORP (NVDA)");
        moved(account, "KO", JUNE, "in_kind", "50", "0", null, "TRANSFER OF ASSETS MADE UP CORP (KO)");
        moved(account, "VXUS", JUNE, "in_kind", "2", "0", "60", "Contribution (Match) VXUS");
        moved(account, "BND", JUNE, "trade", "3", "-210", "70", "Exchange BND");
        moved(account, "T", JUNE, "trade", "-10", "200", null, "YOU SOLD MADE UP CORP (T) (Cash)");

        Purchase p = only();
        assertThat(p.symbol()).isEqualTo("MSFT");
        assertThat(p.boughtOn()).isEqualTo(JUNE);
        assertThat(p.price()).as("$1,250 for 10").isEqualByComparingTo("125");
        assertThat(p.account()).isEqualTo("Brokerage");
        assertThat(p.paper()).isFalse();
        assertThat(journal.waiting(user).older()).isNull();
    }

    @Test
    @DisplayName("several lots of one share on one day in one account are one purchase, at what they cost on average")
    void lots() {
        moved(account, "MSFT", JUNE, "trade", "10", "-1000", null, "YOU BOUGHT MADE UP CORP (MSFT) (Cash)");
        moved(account, "MSFT", JUNE, "trade", "30", "-3300", null, "YOU BOUGHT MADE UP CORP (MSFT) (Cash)");
        assertThat(only().quantity()).isEqualByComparingTo("40");
        assertThat(only().price()).isEqualByComparingTo("107.5");
    }

    @Test
    @DisplayName("a purchase in books held for someone else is not asked about")
    void heldBooks() {
        long held = api.postJson("/api/v1/entities", Map.of("name", "Kept for a child", "kind", "held")).id();
        moved(account(held, "Custodial"), "MSFT", JUNE, "trade", "1", "-100", null, "YOU BOUGHT MADE UP CORP (MSFT) (Cash)");
        assertThat(journal.waiting(user).purchases()).isEmpty();
        assertThat(briefs.send(user, null).body()).isEqualTo("All quiet: nothing needs a look.");
    }

    @Test
    @DisplayName("older than 90 days is counted in one sentence and not listed")
    void older() {
        bought("MSFT", LocalDate.of(2026, 5, 2));
        bought("AAPL", LocalDate.of(2026, 5, 1));
        assertThat(only().symbol()).isEqualTo("MSFT");
        assertThat(journal.waiting(user).older())
            .isEqualTo("1 purchase from before May 2, 2026 has no reason written and is not listed.");
        bought("KO", LocalDate.of(2025, 1, 6));
        assertThat(journal.waiting(user).older())
            .isEqualTo("2 purchases from before May 2, 2026 have no reason written and are not listed.");
    }

    @Test
    @DisplayName("an order of the app's that filled is asked about; a sale, a draft and an option are not")
    void appOrders() {
        fill(order("paper", "buy", "MSFT"), "101.25");
        fill(order("paper", "sell", "AAPL"), "50");
        order("paper", "buy", "KO");
        Purchase p = only();
        assertThat(p.symbol()).isEqualTo("MSFT");
        assertThat(p.price()).isEqualByComparingTo("101.25");
        assertThat(p.paper()).isTrue();

        Idea idea = journal.reason(user, p.key(), "It looked cheap.", null, "hunch");
        assertThat(idea.startPrice()).isEqualByComparingTo("101.25");
        assertThat(idea.acted().what()).isEqualTo("order");
        assertThat(idea.bought()).isEqualTo("Written for the purchase of Jun 3, 2026, which was on paper.");
        assertThat(journal.waiting(user).purchases()).isEmpty();
    }

    @Test
    @DisplayName("an order placed by hand and the same purchase in the broker's history are one, answered once")
    void placedByHand() {
        TradeOrder ticket = order("manual", "buy", "MSFT");
        ticket.placedManually(new BigDecimal("125"), MovedClock.moment(JUNE, "10:00"));
        orders.save(ticket);
        assertThat(only().key()).isEqualTo("o-" + ticket.getId());
        bought("MSFT", JUNE);
        assertThat(only().key()).startsWith("h-");
        jdbc.update("DELETE FROM security_movement");
        journal.reason(user, only().key(), "It looked cheap.", null, "hunch");
        bought("MSFT", JUNE);
        assertThat(journal.waiting(user).purchases()).isEmpty();
    }

    private TradeOrder order(String venue, String side, String symbol) {
        var order = new TradeOrder(user, market.securityFor(user, symbol), venue, side, BigDecimal.ONE, "limit",
            BigDecimal.valueOf(100), "day", "person", null, (BigDecimal) null);
        if ("manual".equals(venue)) {
            order.confirm(symbol, side, BigDecimal.ONE, BigDecimal.valueOf(100), MovedClock.moment(JUNE, "09:00"));
        }
        return orders.save(order);
    }

    private void fill(TradeOrder order, String price) {
        var at = MovedClock.moment(JUNE, "10:00");
        order.applyBrokerUpdate("filled", "filled", BigDecimal.ONE, new BigDecimal(price), at, at);
        orders.save(order);
    }

    // ---------- answering ----------

    @Test
    @DisplayName("the sentence becomes an idea of the person's: up, one year, from what was paid, and it is not asked again")
    void aReason() {
        bought("MSFT", JUNE);
        String key = only().key();
        Idea idea = journal.reason(user, key, "Sales are growing and it is cheap.", null, "fairly");
        assertThat(idea.author()).isEqualTo("person");
        assertThat(idea.claim()).isEqualTo("Sales are growing and it is cheap.");
        assertThat(idea.symbol()).isEqualTo("MSFT");
        assertThat(idea.direction()).isEqualTo("up");
        assertThat(idea.horizon()).isEqualTo(LocalDate.of(2027, 6, 3));
        assertThat(idea.sureness()).isEqualTo("fairly");
        assertThat(idea.start()).isEqualTo("$125.00, what was paid on Jun 3, 2026");
        assertThat(idea.startOn()).isEqualTo(JUNE);
        assertThat(idea.bought()).isEqualTo("Written for the purchase of Jun 3, 2026 in Brokerage.");
        assertThat(journal.waiting(user).purchases()).isEmpty();
        assertThatThrownBy(() -> journal.reason(user, key, "Again.", null, "fairly"))
            .hasMessage("That purchase has an answer already.");

        // The file is read again and its rows are replaced. The purchase is the same purchase.
        jdbc.update("DELETE FROM security_movement");
        bought("MSFT", JUNE);
        assertThat(journal.waiting(user).purchases()).isEmpty();

        bought("AAPL", JUNE);
        assertThat(journal.reason(user, only().key(), "For the dividend.", "2026-12-31", "hunch").horizon())
            .isEqualTo(LocalDate.of(2026, 12, 31));
    }

    @Test
    @DisplayName("no particular reason stops the asking, is counted in the record, and can be taken back")
    void noReason() {
        bought("MSFT", JUNE);
        String key = only().key();
        journal.noReason(user, key);
        assertThat(journal.waiting(user).purchases()).isEmpty();
        assertThat(notebook.record(user).getFirst().noReason()).isOne();
        assertThat(notebook.all(user, null)).isEmpty();
        journal.askAgain(user, key);
        assertThat(only().key()).isEqualTo(key);
        assertThat(notebook.record(user).getFirst().noReason()).isZero();
    }

    @Test
    @DisplayName("over HTTP: the list, a reason that is refused in words, and one that is kept")
    void overHttp() {
        bought("MSFT", LocalDate.now().minusDays(3));
        var listed = api.get("/api/v1/notebook/purchases").json().get("purchases");
        assertThat(listed).hasSize(1);
        String at = "/api/v1/notebook/purchases/" + listed.get(0).get("key").asText();
        var no = api.postJson(at + "/reason", Map.of("why", " ", "sureness", "hunch"));
        assertThat(no.status()).isEqualTo(422);
        assertThat(no.json().get("detail").asText()).isEqualTo("Write the idea in a sentence or more.");
        assertThat(api.postJson(at + "/no-reason", Map.of()).status()).isEqualTo(204);
        assertThat(api.delete(at + "/no-reason").status()).isEqualTo(204);
        assertThat(api.postJson(at + "/reason", Map.of("why", "It looked cheap.", "sureness", "hunch")).status()).isEqualTo(201);
        assertThat(api.get("/api/v1/notebook/purchases").json().get("purchases")).isEmpty();
    }

    // ---------- the brief ----------

    @Test
    @DisplayName("a brief says how many wait, once a day, and is not sent for that alone")
    void inABrief() {
        bought("MSFT", JUNE);
        bought("AAPL", JUNE);
        bought("KO", JUNE);
        String line = "3 purchases from the last 90 days have no reason written.";

        var quiet = briefs.send(user, 1);
        assertThat(quiet.sent()).as("nothing else is new").isFalse();
        verify(notifier, never()).send(any(), anyString());

        var asked = briefs.send(user, null);
        assertThat(asked.sent()).isTrue();
        assertThat(asked.body()).isEqualTo("All quiet: nothing needs a look.\n" + line);
        clock.at(TODAY, "16:30");
        assertThat(briefs.send(user, null).body()).as("once a day").isEqualTo("All quiet: nothing needs a look.");
        clock.at(TODAY.plusDays(1), "08:31");
        assertThat(briefs.send(user, null).body()).endsWith(line);

        journal.noReason(user, journal.waiting(user).purchases().getFirst().key());
        journal.noReason(user, journal.waiting(user).purchases().getFirst().key());
        clock.at(TODAY.plusDays(2), "08:31");
        assertThat(briefs.send(user, null).body()).endsWith("1 purchase from the last 90 days has no reason written.");
    }
}

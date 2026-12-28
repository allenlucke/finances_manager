package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.CategorizerClient;
import llc.feelingfroggy.finances.ai.ParseResult;
import llc.feelingfroggy.finances.ai.ParsedMovement;
import llc.feelingfroggy.finances.ai.ParsedTransaction;
import llc.feelingfroggy.finances.service.HoldingsWalkService;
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
import tools.jackson.databind.JsonNode;

/**
 * Importing a history again to keep the shares an earlier import of it did not. The ledger it
 * already made has been worked on since, and none of that may move.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Keeping what a history says moved")
class MovementImportTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private HoldingsWalkService walks;
    @MockitoBean private AiServiceClient aiService;
    @MockitoBean private CategorizerClient categorizer;
    @LocalServerPort private int port;

    private ApiClient api;
    private long books;
    private long brokerage;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        books = api.get("/api/v1/entities").json().get(0).get("id").asLong();
        brokerage = api.postJson("/api/v1/accounts", Map.of("name", "Example brokerage", "accountType", "BROKERAGE",
            "ledgerEntityId", books, "mask", "0001", "externalId", "key-1")).id();
    }

    private static ParsedTransaction row(String day, String amount, String direction, boolean transfer, String what) {
        return new ParsedTransaction(LocalDate.parse(day), LocalDate.parse(day).plusDays(1), what, what,
            new BigDecimal(amount), direction, null, "unread", transfer, false, "0001", "key-1", "Example");
    }

    private static ParsedMovement move(String day, String kind, String symbol, String quantity, String cash, String what) {
        return move(day, kind, symbol, quantity, cash, what, true, "key-1");
    }

    private static ParsedMovement move(String day, String kind, String symbol, String quantity, String cash,
                                       String what, boolean readable, String key) {
        return new ParsedMovement(LocalDate.parse(day), what, symbol, symbol == null ? null : "MADE UP CORP",
            new BigDecimal(quantity), new BigDecimal(cash), kind, readable, "0001", key, null, "Example");
    }

    private static final List<ParsedTransaction> LEDGER = List.of(
        row("2025-06-02", "1000", "credit", true, "ELECTRONIC FUNDS TRANSFER RECEIVED"),
        row("2025-06-03", "500", "debit", true, "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        // Two alike on one day are two, here as in the ledger.
        row("2025-06-04", "100", "debit", true, "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        row("2025-06-04", "100", "debit", true, "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        row("2025-06-16", "5", "credit", false, "DIVIDEND RECEIVED MADE UP CORP (ZZTEST)"));

    private static final List<ParsedMovement> MOVED = List.of(
        move("2025-06-02", "cash", null, "0", "1000", "ELECTRONIC FUNDS TRANSFER RECEIVED"),
        move("2025-06-03", "trade", "ZZTEST", "50", "-500", "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        move("2025-06-04", "trade", "ZZTEST", "10", "-100", "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        move("2025-06-04", "trade", "ZZTEST", "10", "-100", "YOU BOUGHT MADE UP CORP (ZZTEST)"),
        move("2025-06-11", "split", "ZZTEST", "630", "0", "DISTRIBUTION MADE UP CORP (ZZTEST)"),
        move("2025-06-16", "cash", null, "0", "5", "DIVIDEND RECEIVED MADE UP CORP (ZZTEST)"));

    private JsonNode importFile(List<ParsedTransaction> rows, List<ParsedMovement> moved) {
        when(aiService.parseCsv(any(), any(), any())).thenReturn(
            new ParseResult("fidelity_history", rows, List.of(), null, List.of(), moved));
        var r = api.postFile("/api/v1/imports", "file", "history.csv", "x".getBytes(StandardCharsets.UTF_8), Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json();
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    /** Every column of every row, so nothing about the ledger can change unseen. */
    private List<String> everything(String table) {
        return jdbc.queryForList("SELECT to_jsonb(t)::text FROM " + table + " t ORDER BY t.id", String.class);
    }

    @Test
    @DisplayName("the same file again adds each movement once and leaves the ledger as it was, and a third adds nothing")
    void theSameFileAgain() {
        // As it was imported before shares were kept, and then worked on by hand.
        assertThat(importFile(LEDGER, List.of()).get("appliedCount").asInt()).isEqualTo(5);
        assertThat(count("security_movement")).isZero();
        Long dividend = jdbc.queryForObject("SELECT id FROM transaction WHERE amount = 5", Long.class);
        Long bought = jdbc.queryForObject("SELECT id FROM transaction WHERE amount = 500", Long.class);
        long income = api.postJson("/api/v1/categories", Map.of("name", "Dividends", "kind", "INCOME",
            "ledgerEntityId", books)).id();
        jdbc.update("UPDATE transaction SET category_id = ?, note = 'checked by hand' WHERE id = ?", income, dividend);
        jdbc.update("UPDATE transaction SET deleted_at = now() WHERE id = ?", bought);
        var ledger = everything("transaction");
        String balances = api.get("/api/v1/accounts").body();
        String netWorth = api.get("/api/v1/reports/net-worth").body();

        var second = importFile(LEDGER, MOVED);

        assertThat(second.get("appliedCount").asInt()).isZero();
        assertThat(second.get("duplicateCount").asInt()).isEqualTo(5);
        assertThat(second.get("warnings")).extracting(JsonNode::asText).containsExactly(
            "Kept 6 movements of shares and cash, to work out what these accounts held on past days.");
        assertThat(everything("transaction")).isEqualTo(ledger);
        assertThat(api.get("/api/v1/accounts").body()).isEqualTo(balances);
        assertThat(api.get("/api/v1/reports/net-worth").body()).isEqualTo(netWorth);
        assertThat(count("security_movement")).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT SUM(quantity) FROM security_movement", BigDecimal.class))
            .isEqualByComparingTo("700");
        // Nothing is suggested, held or watched because a history named a symbol.
        assertThat(count("categorization") + count("holding") + count("watchlist")).isZero();
        var moved = everything("security_movement");

        var third = importFile(LEDGER, MOVED);

        assertThat(third.get("appliedCount").asInt()).isZero();
        assertThat(third.get("warnings")).isEmpty();
        assertThat(everything("security_movement")).isEqualTo(moved);
        assertThat(everything("transaction")).isEqualTo(ledger);
        assertThat(count("security")).isEqualTo(1);
    }

    @Test
    @DisplayName("a row kept before its dollar figure was gets it from the same file, once, and nothing else moves")
    void theFigureBesideTheShares() {
        var before = new ParsedMovement(LocalDate.parse("2025-06-05"), "CONTRIBUTION", null, "MU GROWTH FD",
            BigDecimal.TEN, BigDecimal.ZERO, "in_kind", true, "0001", "key-1", null, "Example");
        var now = new ParsedMovement(LocalDate.parse("2025-06-05"), "CONTRIBUTION", null, "MU GROWTH FD",
            BigDecimal.TEN, BigDecimal.ZERO, "in_kind", true, "0001", "key-1", null, "Example", new BigDecimal("100"));
        importFile(LEDGER, List.of(before));
        var ledger = everything("transaction");

        assertThat(importFile(LEDGER, List.of(now)).get("warnings")).extracting(JsonNode::asText)
            .containsExactly("Filled in what the shares were worth on 1 movement already here.");
        assertThat(jdbc.queryForObject("SELECT stated_value FROM security_movement", BigDecimal.class))
            .isEqualByComparingTo("100");
        assertThat(importFile(LEDGER, List.of(now)).get("warnings")).isEmpty();
        assertThat(everything("transaction")).isEqualTo(ledger);
    }

    @Test
    @DisplayName("a row read at last replaces the hole it left, and one still unreadable stays")
    void readAtLast() {
        String bad = "YOU BOUGHT MADE UP CORP (ZZTEST)";
        var hole = move("2025-06-04", "trade", "ZZTEST", "0", "0", bad, false, "key-1");
        importFile(List.of(), List.of(MOVED.get(1), hole));
        importFile(List.of(), List.of(MOVED.get(1), hole, MOVED.get(2)));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_movement WHERE NOT readable", Integer.class))
            .as("this file still has it").isEqualTo(1);

        importFile(List.of(), List.of(MOVED.get(1), MOVED.get(2), MOVED.get(3)));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_movement WHERE NOT readable", Integer.class)).isZero();
        assertThat(count("security_movement")).isEqualTo(3);
    }

    @Test
    @DisplayName("a file that moves only shares, in an account not set up here, names the account")
    void anAccountNotSetUp() {
        var body = importFile(List.of(), List.of(
            move("2025-06-11", "split", "ZZTEST", "9", "0", "DISTRIBUTION", true, "key-2")));
        assertThat(count("security_movement")).isZero();
        assertThat(body.get("unlinkedAccounts")).hasSize(1);
        assertThat(body.get("unlinkedAccounts").get(0).get("key").asText()).isEqualTo("key-2");
    }

    // ---------- a share-level history beside a ledger that has the money (V42) ----------

    /** As the parser sends one: no account on any row, a price, and what the dollars were. */
    private static ParsedMovement share(String day, String paid, String kind, String symbol, String quantity,
                                        String cash, String stated, String price, String flow, String what) {
        return new ParsedMovement(LocalDate.parse(day), what, symbol, null, new BigDecimal(quantity),
            new BigDecimal(cash), kind, true, null, null, null, null, stated == null ? null : new BigDecimal(stated),
            price == null ? null : new BigDecimal(price), paid == null ? null : LocalDate.parse(paid), flow);
    }

    /**
     * June: 100.00 in two funds, bought June 3. July: 100.00 paid June 30 and bought July 2, a 4.00
     * dividend put back in, and a 2.00 fee with the sale that paid it. August: 50.00.
     */
    private static final List<ParsedMovement> SHARES = List.of(
        share("2025-06-03", "2025-06-01", "in_kind", "PLAN01", "6", "0", "60.00", "10.00", "put_in", "Contribution PLAN01"),
        share("2025-06-03", "2025-06-01", "in_kind", "VTI", "0.200", "0", "40.00", "200.00", "put_in", "Contribution VTI"),
        share("2025-07-02", "2025-06-30", "in_kind", "PLAN01", "10", "0", "100.00", "10.00", "put_in", "Contribution PLAN01"),
        share("2025-07-10", null, "cash", null, "0", "4.00", null, null, "income", "Dividend Payment VTI"),
        share("2025-07-10", null, "trade", "VTI", "0.020", "-4.00", null, "200.00", null, "Dividend Reinvestment VTI"),
        share("2025-07-15", null, "trade", "VTI", "-0.010", "2.00", null, "200.00", null, "Sale VTI"),
        share("2025-07-15", null, "cash", null, "0", "-2.00", null, null, "fee", "Fee"),
        share("2025-08-04", "2025-08-01", "in_kind", "PLAN01", "5", "0", "50.00", "10.00", "put_in", "Contribution PLAN01"));

    private static ParsedTransaction plain(String day, String amount, String direction, String what) {
        return new ParsedTransaction(LocalDate.parse(day), null, what, what, new BigDecimal(amount), direction, null,
            "unread", false, false, null, null, null);
    }

    /** What the file's rows would be in the ledger, worded as it words them. */
    private static final List<ParsedTransaction> ITS_MONEY = List.of(
        plain("2025-06-03", "60.00", "credit", "Contribution PLAN01"),
        plain("2025-08-04", "50.00", "credit", "Contribution PLAN01"));

    private ApiClient.Response send(List<ParsedTransaction> rows, List<ParsedMovement> moved, long account,
                                    boolean sharesOnly) {
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("share_history", rows, List.of(), null,
            List.of(), moved, null, moved.isEmpty() ? null
                : new ParseResult.Coverage(moved.getFirst().tradeDate(), moved.getLast().tradeDate(), false)));
        return api.postFile("/api/v1/imports?accountId=" + account + "&sharesOnly=" + sharesOnly, "file", "plan.csv",
            "x".getBytes(StandardCharsets.UTF_8), Map.of());
    }

    private List<String> said(ApiClient.Response r) {
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return java.util.stream.StreamSupport.stream(r.json().get("warnings").spliterator(), false)
            .map(JsonNode::asText).toList();
    }

    private long plan() {
        return api.postJson("/api/v1/accounts", Map.of("name", "Example plan", "accountType", "RETIREMENT",
            "ledgerEntityId", books)).id();
    }

    /** The provider's own export: dollars by the day of the pay, worded its own way. */
    private void ledger(long account, String... dayAndAmount) {
        for (int i = 0; i < dayAndAmount.length; i += 2) {
            jdbc.update("""
                INSERT INTO transaction (user_id, account_id, transaction_date, amount, direction, description,
                                         dedupe_key, source, is_transfer)
                SELECT user_id, id, ?::date, ?::numeric, 'credit', 'Pay period', gen_random_uuid()::text,
                       'file_import', TRUE FROM account WHERE id = ?
                """, dayAndAmount[i], dayAndAmount[i + 1], account);
        }
    }

    @Test
    @DisplayName("shares only keeps shares and prices, adds no transaction, and says the dollars are the ledger's")
    void sharesOnly() {
        long plan = plan();
        // By the pay and with no dividend or fee: two contributions in June, though one was bought in July.
        ledger(plan, "2025-06-01", "100.00", "2025-06-30", "100.00", "2025-08-01", "50.00");
        var before = everything("transaction");
        String balances = api.get("/api/v1/accounts").body();

        var first = send(ITS_MONEY, SHARES, plan, true);

        assertThat(said(first)).containsExactly("Shares and prices were recorded. No transactions were added, because"
            + " this account's money is already here from another file.",
            "Its dollars are the ledger's in each of the 2 months it has money for.",
            "The ledger does not seem to list dividends or fees for Example plan, so this file's were left out of that"
                + " comparison.",
            "Kept 8 movements of shares and cash, to work out what these accounts held on past days.");
        assertThat(first.json().get("sharesOnly").asBoolean()).isTrue();
        assertThat(first.json().get("rowCount").asInt()).isEqualTo(8);
        assertThat(first.json().get("appliedCount").asInt()).isZero();
        assertThat(everything("transaction")).isEqualTo(before);
        assertThat(api.get("/api/v1/accounts").body()).isEqualTo(balances);
        assertThat(jdbc.queryForObject("SELECT price FROM security_movement WHERE quantity = 0.2", BigDecimal.class))
            .isEqualByComparingTo("200");
        assertThat(count("daily_close")).as("a history's price is never put with the sources' closes").isZero();
        var moved = everything("security_movement");

        var again = said(send(ITS_MONEY, SHARES, plan, true));

        assertThat(again.getFirst()).isEqualTo("Every share movement in this file was here already. No transactions were"
            + " added, because this account's money is already here from another file.");
        assertThat(again).noneMatch(n -> n.startsWith("Kept"));
        assertThat(everything("security_movement")).isEqualTo(moved);
        assertThat(everything("transaction")).isEqualTo(before);
    }

    @Test
    @DisplayName("a month whose dollars differ is named with both figures, and nothing is refused or changed")
    void aMonthThatDiffers() {
        long plan = plan();
        // By the day of the purchase, dividends and fees counted: 100, 100 + 4 - 2 = 102, and 50.
        ledger(plan, "2025-06-03", "100.60", "2025-07-02", "90.00", "2025-08-04", "50.00");

        assertThat(said(send(ITS_MONEY, SHARES, plan, true)).subList(1, 3)).containsExactly(
            "Example plan, Jul 2025: this file has $102.00 and the ledger has $90.00. Nothing was changed.",
            "In the other 2 months its dollars are the ledger's.");
        assertThat(count("security_movement")).isEqualTo(8);
        assertThat(count("transaction")).isEqualTo(3);
    }

    /** A row of a share history that is only money: a contribution, a dividend or a fee. */
    private static ParsedMovement money(String day, String amount, String flow) {
        return share(day, null, "cash", null, "0", amount, null, null, flow, "Row " + day + " " + flow);
    }

    /** What the comparison said, without the sentences about shares before it and movements after it. */
    private List<String> compared(long account, ParsedMovement... file) {
        var said = said(send(ITS_MONEY, List.of(file), account, true));
        return said.subList(1, said.size()).stream().filter(n -> !n.startsWith("Kept")).toList();
    }

    private static final String NO_DIVIDENDS = "The ledger does not seem to list dividends for Example plan, so this"
        + " file's were left out of that comparison.";

    private static String dated(int months) {
        return "In " + months + " months some of its dollars are dated the other side of a month's end from the"
            + " ledger's, and come to the same once those months are added together.";
    }

    @Test
    @DisplayName("a dividend and a fee dated across a month's end are counted in a sentence, and no month is named")
    void datedAcrossAMonthsEnd() {
        long plan = plan();
        // Dividend: ledger Jun 28, file Jul 1. Fee the other way: ledger Oct 1, file Sep 30.
        // Ledger: May 105, Jun 112, Jul 100, Aug 107, Sep 100, Oct 97.
        // File:   May 105, Jun 100, Jul 112, Aug 107, Sep 97,  Oct 100. Without dividends or fees every month is
        // 100, and only May, Jun and Aug would be apart, which is how it was wrongly said to list neither.
        ledger(plan, "2025-05-05", "100", "2025-05-20", "5", "2025-06-05", "100", "2025-06-28", "12",
            "2025-07-05", "100", "2025-08-05", "100", "2025-08-20", "7", "2025-09-05", "100", "2025-10-05", "97");

        assertThat(compared(plan, money("2025-05-05", "100", "put_in"), money("2025-05-20", "5", "income"),
            money("2025-06-05", "100", "put_in"), money("2025-07-01", "12", "income"),
            money("2025-07-05", "100", "put_in"), money("2025-08-05", "100", "put_in"),
            money("2025-08-20", "7", "income"), money("2025-09-05", "100", "put_in"),
            money("2025-09-30", "-3", "fee"), money("2025-10-05", "100", "put_in")))
            .containsExactly(dated(4), "In the other 2 months its dollars are the ledger's.");
    }

    @Test
    @DisplayName("money dated across two month ends running is still only dates, but not across an empty month")
    void datedAcrossTwoMonthEnds() {
        long plan = plan();
        // Ledger Jun 110, Jul 106, Aug 100. File Jun 100, Jul 110, Aug 106: apart by -10, 4 and 6.
        ledger(plan, "2025-06-05", "100", "2025-06-30", "10", "2025-07-05", "100", "2025-07-31", "6",
            "2025-08-05", "100");
        assertThat(compared(plan, money("2025-06-05", "100", "put_in"), money("2025-07-01", "10", "income"),
            money("2025-07-05", "100", "put_in"), money("2025-08-01", "6", "income"),
            money("2025-08-05", "100", "put_in"))).containsExactly(dated(3));

        // The same 10.00 each time: July is 110 in both, and June and August are apart by -10 and 10.
        long even = plan2();
        ledger(even, "2025-06-05", "100", "2025-06-30", "10", "2025-07-05", "100", "2025-07-31", "10",
            "2025-08-05", "100");
        assertThat(compared(even, money("2025-06-05", "100", "put_in"), money("2025-07-01", "10", "income"),
            money("2025-07-05", "100", "put_in"), money("2025-08-01", "10", "income"),
            money("2025-08-05", "100", "put_in")))
            .containsExactly(dated(2), "In the other month its dollars are the ledger's.");

        // With nothing at all in the month between, it is not a month's end that parts them.
        long empty = plan3();
        ledger(empty, "2025-06-05", "110", "2025-08-05", "100");
        assertThat(compared(empty, money("2025-06-05", "100", "put_in"), money("2025-08-05", "110", "put_in")))
            .containsExactly(
                "Third plan, Jun 2025: this file has $100.00 and the ledger has $110.00. Nothing was changed.",
                "Third plan, Aug 2025: this file has $110.00 and the ledger has $100.00. Nothing was changed.");
    }

    private long plan2() {
        return api.postJson("/api/v1/accounts", Map.of("name", "Second plan", "accountType", "RETIREMENT",
            "ledgerEntityId", books)).id();
    }

    private long plan3() {
        return api.postJson("/api/v1/accounts", Map.of("name", "Third plan", "accountType", "RETIREMENT",
            "ledgerEntityId", books)).id();
    }

    @Test
    @DisplayName("a difference no neighbour balances is still named, the newest month's included")
    void notBalancedByANeighbour() {
        long plan = plan();
        // June and July trade 12.00. August is 20.00 short with nothing beside it, and the ledger stops there,
        // so September's only row, a dividend, is not a reason to say the ledger lists none. With dividends left
        // out June is -12 and August 13, which come to a dollar and have nothing to do with each other.
        ledger(plan, "2025-06-05", "100", "2025-06-28", "12", "2025-07-05", "100", "2025-08-05", "80",
            "2025-08-20", "7");
        assertThat(compared(plan, money("2025-06-05", "100", "put_in"), money("2025-07-01", "12", "income"),
            money("2025-07-05", "100", "put_in"), money("2025-08-05", "100", "put_in"),
            money("2025-08-20", "7", "income"), money("2025-09-15", "5", "income"))).containsExactly(
            "Example plan, Aug 2025: this file has $107.00 and the ledger has $87.00. Nothing was changed.",
            "Example plan, Sep 2025: this file has $5.00 and the ledger has $0.00. Nothing was changed.",
            dated(2));
    }

    @Test
    @DisplayName("a month that agrees only with its dividend counted shows the ledger lists them")
    void oneMonthShowsItListsThem() {
        long plan = plan();
        // The ledger has June's dividend and missed July's and August's. Leaving dividends out would name one
        // month and not two, and would say it lists none.
        ledger(plan, "2025-06-05", "100", "2025-06-20", "5", "2025-07-05", "100", "2025-08-05", "100");
        assertThat(compared(plan, money("2025-06-05", "100", "put_in"), money("2025-06-20", "5", "income"),
            money("2025-07-05", "100", "put_in"), money("2025-07-20", "6", "income"),
            money("2025-08-05", "100", "put_in"), money("2025-08-20", "7", "income"))).containsExactly(
            "Example plan, Jul 2025: this file has $106.00 and the ledger has $100.00. Nothing was changed.",
            "Example plan, Aug 2025: this file has $107.00 and the ledger has $100.00. Nothing was changed.",
            "In the other month its dollars are the ledger's.");
    }

    @Test
    @DisplayName("a ledger with no dividends is said to have none, and a month named says what its figure leaves out")
    void noDividendsInTheLedger() {
        long plan = plan();
        // Fees are in both. July is 30.00 short whether its 6.00 dividend is counted or not; August has none.
        ledger(plan, "2025-06-05", "97", "2025-07-05", "70", "2025-08-05", "150", "2025-09-05", "100");
        assertThat(compared(plan, money("2025-06-05", "100", "put_in"), money("2025-06-20", "5", "income"),
            money("2025-06-25", "-3", "fee"), money("2025-07-05", "100", "put_in"),
            money("2025-07-20", "6", "income"), money("2025-08-05", "100", "put_in"),
            money("2025-09-05", "100", "put_in"), money("2025-09-20", "7", "income"))).containsExactly(
            "Example plan, Jul 2025: this file has $100.00 without its dividends and the ledger has $70.00. Nothing was"
                + " changed.",
            "Example plan, Aug 2025: this file has $100.00 and the ledger has $150.00. Nothing was changed.",
            "In the other 2 months its dollars are the ledger's.", NO_DIVIDENDS);

        // And with a contribution the ledger dates May 30 and the file June 2, both are said.
        long across = plan2();
        ledger(across, "2025-05-02", "100", "2025-05-30", "40", "2025-06-10", "100", "2025-07-05", "100");
        assertThat(compared(across, money("2025-05-02", "100", "put_in"), money("2025-06-02", "40", "put_in"),
            money("2025-06-10", "100", "put_in"), money("2025-07-05", "100", "put_in"),
            money("2025-07-20", "6", "income"))).containsExactly(dated(2),
            "In the other month its dollars are the ledger's.", NO_DIVIDENDS.replace("Example", "Second"));
    }

    @Test
    @DisplayName("with no money on record there is nothing to compare, and the result does not claim there is")
    void sharesOnlyWithAnEmptyLedger() {
        assertThat(said(send(ITS_MONEY, SHARES, plan(), true)).subList(0, 2)).containsExactly(
            "Shares and prices were recorded. No transactions were added.",
            "The ledger has no money for Example plan in the months this file covers, so there was nothing to compare its"
                + " dollars with.");
    }

    @Test
    @DisplayName("without that choice its money is added once, and refused where it would be counted twice")
    void withItsMoney() {
        long empty = plan();
        assertThat(send(ITS_MONEY, SHARES, empty, false).json().get("appliedCount").asInt()).isEqualTo(2);
        var again = send(ITS_MONEY, SHARES, empty, false);
        assertThat(again.status()).as(again.body()).isEqualTo(201);
        assertThat(again.json().get("duplicateCount").asInt()).isEqualTo(2);
        assertThat(again.json().get("sharesOnly").asBoolean()).isFalse();

        ledger(empty, "2025-07-01", "100.00");
        var refused = send(ITS_MONEY, SHARES, empty, false);
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.json().get("detail").asText()).isEqualTo("Example plan already has money on record for the"
            + " days in this file, from somewhere else. Adding this file's would count it twice, so nothing was"
            + " imported. Import it as shares only: its shares and prices are kept, and no transactions are added.");
        assertThat(count("transaction")).isEqualTo(3);
    }

    @Test
    @DisplayName("a file with no shares cannot be shares only, and a share-level history needs an account chosen")
    void whatIsRefused() {
        var none = send(ITS_MONEY, List.of(), plan(), true);
        assertThat(none.status()).isEqualTo(422);
        assertThat(none.json().get("detail").asText()).isEqualTo("This file lists no shares, so there is nothing in it to"
            + " import as shares only. Nothing was imported.");

        when(aiService.parseCsv(any(), any(), any())).thenReturn(
            new ParseResult("share_history", ITS_MONEY, List.of(), null, List.of(), SHARES));
        var nobodys = api.postFile("/api/v1/imports?sharesOnly=true", "file", "plan.csv",
            "x".getBytes(StandardCharsets.UTF_8), Map.of());
        assertThat(nobodys.status()).isEqualTo(422);
        assertThat(nobodys.json().get("detail").asText()).isEqualTo(
            "This file does not name an account, so one must be chosen.");
        assertThat(count("security_movement") + count("transaction")).isZero();
    }

    @Test
    @DisplayName("a brokerage history can be shares only too, and goes to the account each row names")
    void aBrokerageHistory() {
        importFile(LEDGER, List.of());
        when(aiService.parseCsv(any(), any(), any())).thenReturn(
            new ParseResult("fidelity_history", LEDGER, List.of(), null, List.of(), MOVED));
        var r = api.postFile("/api/v1/imports?sharesOnly=true", "file", "history.csv",
            "x".getBytes(StandardCharsets.UTF_8), Map.of());
        assertThat(said(r).subList(0, 2)).containsExactly("Shares and prices were recorded. No transactions were added,"
            + " because this account's money is already here from another file.",
            "Its dollars are the ledger's in the 1 month it has money for.");
        assertThat(count("transaction")).isEqualTo(5);
        assertThat(count("security_movement")).isEqualTo(6);
    }

    // ---------- shares rounded to nothing ----------

    /** A row with no share count: kept as a hole, or sent apart when the file rounded it to 0. */
    private static ParsedMovement noShares(String day, String what) {
        return new ParsedMovement(LocalDate.parse(day), what, "PLAN01", "Plan Fund", BigDecimal.ZERO, BigDecimal.ZERO,
            "cash", false, null, null, null, null);
    }

    private List<String> sendRounded(long account, List<ParsedMovement> moved, List<ParsedMovement> rounded) {
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("share_history", List.of(), List.of(),
            null, List.of(), moved, null, null, rounded));
        return said(api.postFile("/api/v1/imports?accountId=" + account + "&sharesOnly=true", "file", "plan.csv",
            "x".getBytes(StandardCharsets.UTF_8), Map.of()));
    }

    private HoldingsWalkService.Walk walk(long account) {
        Long user = jdbc.queryForObject("SELECT user_id FROM account WHERE id = ?", Long.class, account);
        return walks.walks(user).stream().filter(w -> w.accountId() == account).findFirst().orElseThrow();
    }

    private int holes(long account) {
        return jdbc.queryForObject("SELECT count(*) FROM security_movement WHERE account_id = ? AND NOT readable",
            Integer.class, account);
    }

    @Test
    @DisplayName("a row kept as unreadable goes when the same file is read again as rounded to 0, and the walk goes past it")
    void roundedToZero() {
        long plan = plan();
        long other = api.postJson("/api/v1/accounts", Map.of("name", "Another plan", "accountType", "RETIREMENT",
            "ledgerEntityId", books)).id();
        var shares = List.of(
            share("2025-06-03", null, "in_kind", "PLAN01", "10", "0", "100.00", "10.00", "put_in", "Contribution PLAN01"),
            share("2025-07-02", null, "in_kind", "PLAN01", "5", "0", "55.00", "11.00", "put_in", "Contribution PLAN01"));
        // Two alike on one day, and one on another.
        var nothing = List.of(noShares("2025-06-10", "Rebalance PLAN01"), noShares("2025-06-10", "Rebalance PLAN01"),
            noShares("2025-06-17", "Dividend Reinvestment PLAN01"));
        var asBefore = java.util.stream.Stream.concat(shares.stream(), nothing.stream()).toList();
        sendRounded(plan, asBefore, List.of());
        sendRounded(other, asBefore, List.of());
        // 15 shares at 11.00, in a fund no source carries.
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, quantity, last_price, market_value)
            SELECT user_id, ?, id, DATE '2025-07-10', 15, 11, 165 FROM security WHERE symbol = 'PLAN01'
            """, plan);
        jdbc.update("""
            INSERT INTO close_backfill (user_id, security_id, outcome, misses, ask_again_at)
            SELECT user_id, id, 'none', 1, now() FROM security WHERE symbol = 'PLAN01'
            """);
        assertThat(walk(plan).from() + " " + walk(plan).because()).isEqualTo(
            "2025-06-17 a row in its trade history on Jun 17, 2025 could not be read");

        var healed = sendRounded(plan, shares, nothing);

        assertThat(healed).contains("Removed 3 movements an earlier import could not read. The file shows their shares as"
            + " 0 because they were rounded.").noneMatch(n -> n.startsWith("Kept"));
        assertThat(holes(plan)).isZero();
        assertThat(holes(other)).as("another account's rows are its own").isEqualTo(3);
        assertThat(walk(plan).from() + " " + walk(plan).because()).isEqualTo(
            "2025-06-03 its trade history on record starts that day");
        assertThat(walk(plan).emptyBefore()).isTrue();
        assertThat(walk(plan).worthOn(LocalDate.parse("2025-06-16"))).isEqualByComparingTo("100.00");
        assertThat(walk(plan).worthOn(LocalDate.parse("2025-07-03"))).isEqualByComparingTo("165.00");
        var moved = everything("security_movement");

        assertThat(sendRounded(plan, shares, nothing)).noneMatch(n -> n.startsWith("Removed") || n.startsWith("Kept"));
        assertThat(everything("security_movement")).isEqualTo(moved);
        assertThat(count("transaction")).isZero();
    }

    @Test
    @DisplayName("a row that is still unreadable stays beside one worded the same that was only rounded")
    void roundedBesideUnreadable() {
        long plan = plan();
        var hole = noShares("2025-06-10", "Rebalance PLAN01");
        sendRounded(plan, List.of(hole, hole, SHARES.getFirst()), List.of());
        assertThat(holes(plan)).isEqualTo(2);

        assertThat(sendRounded(plan, List.of(hole, SHARES.getFirst()), List.of(hole))).contains("Removed 1 movement an"
            + " earlier import could not read. The file shows its shares as 0 because they were rounded.");
        assertThat(holes(plan)).isEqualTo(1);
        assertThat(sendRounded(plan, List.of(hole, SHARES.getFirst()), List.of(hole))).noneMatch(n -> n.startsWith("Removed"));
        assertThat(holes(plan)).isEqualTo(1);
    }

    @Test
    @DisplayName("a row an earlier import read another way is replaced, so a fee once taken for a sale is not counted twice")
    void readAnotherWayBefore() {
        long plan = plan();
        long other = api.postJson("/api/v1/accounts", Map.of("name", "Another plan", "accountType", "RETIREMENT",
            "ledgerEntityId", books)).id();
        var put = share("2025-06-03", null, "in_kind", "PLAN01", "10", "0", "100.00", "10.00", "put_in", "Contribution PLAN01");
        // As it was read before: a sale of 0.4 shares that left 4.00 of cash, and a fee of 0.02 in cash.
        var asASale = share("2025-06-27", null, "trade", "PLAN01", "-0.4", "4.00", null, "10.00", null, "Advisory Fee PLAN01");
        var inCash = share("2025-06-27", null, "cash", "PLAN01", "0", "-0.02", null, null, "fee", "Advisory Fee PLAN02");
        sendRounded(plan, List.of(put, asASale, inCash), List.of());
        sendRounded(other, List.of(put, asASale, inCash), List.of());
        assertThat(count("security_movement")).isEqualTo(6);

        // As it is read now: 0.4 shares given up for the fee and no cash, and the other too few to show.
        var asAFee = share("2025-06-27", null, "in_kind", "PLAN01", "-0.4", "0", "4.00", "10.00", "fee", "Advisory Fee PLAN01");
        var said = sendRounded(plan, List.of(put, asAFee), List.of(noShares("2025-06-27", "Advisory Fee PLAN02")));

        assertThat(said).contains("2 movements were here from an earlier import that read their rows another way."
            + " They were taken out, so no row is counted twice.");
        assertThat(jdbc.queryForList("""
            SELECT kind || ' ' || quantity::float8 || ' ' || cash::float8 FROM security_movement
            WHERE account_id = ? ORDER BY trade_date, id
            """, String.class, plan)).containsExactly("in_kind 10 0", "in_kind -0.4 0");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_movement WHERE account_id = ?", Integer.class,
            other)).as("another account's rows are its own").isEqualTo(3);
        var moved = everything("security_movement");

        assertThat(sendRounded(plan, List.of(put, asAFee), List.of(noShares("2025-06-27", "Advisory Fee PLAN02"))))
            .noneMatch(n -> n.contains("another way") || n.startsWith("Kept"));
        assertThat(everything("security_movement")).isEqualTo(moved);
    }

    @Test
    @DisplayName("two rows worded alike on one day with different shares are both kept, and a row this file lacks is left alone")
    void wordedAlikeIsNotReadAnotherWay() {
        long plan = plan();
        var first = share("2025-06-03", null, "in_kind", "PLAN01", "10", "0", "100.00", "10.00", "put_in", "Contribution PLAN01");
        var second = share("2025-06-03", null, "in_kind", "PLAN01", "5", "0", "50.00", "10.00", "put_in", "Contribution PLAN01");
        var later = share("2025-07-02", null, "in_kind", "PLAN01", "5", "0", "55.00", "11.00", "put_in", "Contribution PLAN01");
        sendRounded(plan, List.of(first, second, later), List.of());

        // A shorter file that stops before July says nothing of July.
        assertThat(sendRounded(plan, List.of(first, second), List.of())).noneMatch(n -> n.contains("another way"));
        assertThat(count("security_movement")).isEqualTo(3);
    }

    // ---------- days no file covers (V30) ----------

    private List<String> importCovering(String first, String last, boolean stated, String... moveDays) {
        var moved = java.util.Arrays.stream(moveDays)
            .map(day -> move(day, "cash", null, "0", "5", "DIVIDEND RECEIVED MADE UP CORP (ZZTEST)")).toList();
        when(aiService.parseCsv(any(), any(), any())).thenReturn(new ParseResult("fidelity_history", List.of(),
            List.of("line 9: something else"), null, List.of(), moved, "0001",
            new ParseResult.Coverage(LocalDate.parse(first), LocalDate.parse(last), stated)));
        var r = api.postFile("/api/v1/imports", "file", "history.csv", "x".getBytes(StandardCharsets.UTF_8), Map.of());
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return java.util.stream.StreamSupport.stream(r.json().get("warnings").spliterator(), false)
            .map(JsonNode::asText).filter(w -> w.startsWith("No history file")).toList();
    }

    @Test
    @DisplayName("a stretch between two files is named in the import result until a file covers it")
    void aGapBetweenFiles() {
        // Quiet from January to March inside one file, which is not a gap.
        assertThat(importCovering("2025-01-01", "2025-03-31", true, "2025-01-02", "2025-03-30")).isEmpty();
        // Seven days uncovered, April 1 to 7, is let pass.
        assertThat(importCovering("2025-04-08", "2025-04-30", true, "2025-04-10")).isEmpty();
        // Eight, May 1 to 8, is not.
        assertThat(importCovering("2025-05-09", "2025-05-31", true, "2025-05-10")).containsExactly(
            "No history file for Example brokerage covers May 1, 2025 to May 8, 2025. Anything that happened then is"
                + " missing. If you have a history for those days, import it.");
        // With what it takes to answer it beside it, and once answered it is not in the next result.
        var again = api.postFile("/api/v1/imports", "file", "history.csv", "x".getBytes(StandardCharsets.UTF_8), Map.of()).json();
        var gap = again.get("gaps").get(0);
        assertThat(gap.get("note").asText()).isEqualTo(again.get("warnings").get(0).asText());
        assertThat(gap.get("from").asText() + " " + gap.get("to").asText()).isEqualTo("2025-05-01 2025-05-08");
        long said = api.postJson("/api/v1/quiet-stretches", Map.of("accountId", gap.get("accountId").asLong(),
            "from", "2025-05-01", "to", "2025-05-08")).id();
        assertThat(importCovering("2025-01-10", "2025-01-20", true, "2025-01-15")).isEmpty();
        api.delete("/api/v1/quiet-stretches/" + said);
        // A file inside one already here moves nothing, and one across the gap ends it.
        assertThat(importCovering("2025-01-10", "2025-01-20", true, "2025-01-15")).hasSize(1);
        assertThat(importCovering("2025-04-15", "2025-05-15", true, "2025-05-04")).isEmpty();
    }

    @Test
    @DisplayName("files that state no range go by their rows, and the note says it may only have been quiet")
    void aGapBetweenRows() {
        importCovering("2025-01-02", "2025-03-28", false, "2025-01-02", "2025-03-28");

        assertThat(importCovering("2025-04-14", "2025-06-30", false, "2025-04-14")).containsExactly(
            "No history file for Example brokerage covers Mar 29, 2025 to Apr 13, 2025. Those files do not state a"
                + " range, so it may only have been quiet. If you have a history for those days, import it.");
    }
}

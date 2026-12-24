package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Money taken out of investments, in a giving plan that counts it (D-25, 2026-12-23): the gain from
 * an ordinary account, all of it from a retirement account, against figures worked out by hand.
 *
 * <p>Every test starts from 5,000.00 of pay last month, which is 500.00 at ten percent, and nothing
 * given. Brokerage One is worth 100,000.00: a fund worth 90,000.00 that cost 60,000.00, and
 * 10,000.00 of cash. Put in: 60,000 + 10,000 = 70,000. Gain: 30,000 of 100,000, so 30.0%.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Giving, and money taken out of investments")
class GivingWithdrawalsTest extends PostgresIntegrationTest {

    private static final DateTimeFormatter LONG = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
    private long business;
    private long checking;
    private long brokerage;
    private long pay;
    private long giving;
    private Long user;
    private final LocalDate thisMonth = LocalDate.now(ZoneId.of("America/Chicago")).withDayOfMonth(1);
    private final LocalDate start = thisMonth.minusMonths(1);
    /** The positions are from the 5th; money comes out from the 10th. */
    private final LocalDate counted = start.plusDays(4);
    private final LocalDate out = start.plusDays(9);

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        for (var e : api.get("/api/v1/entities").json()) {
            if ("personal".equals(e.get("kind").asText())) {
                personal = e.get("id").asLong();
            } else {
                business = e.get("id").asLong();
            }
        }
        user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        checking = account(personal, "Everyday Checking", "checking");
        brokerage = account(personal, "Brokerage One", "brokerage");
        pay = category("Paycheck", "income");
        giving = category("Giving", "expense");
        row(checking, start.plusDays(1), "5000.00", "credit", "Pay", pay);
        holding(brokerage, "FUNDA", false, counted, "90000.00", "60000.00");
        // The file writes no basis for cash; that is not an unknown.
        holding(brokerage, "CASHX", true, counted, "10000.00", null);
    }

    private long account(long entity, String name, String type) {
        var r = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", entity, "name", name, "accountType", type));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asLong();
    }

    private long category(String name, String kind) {
        return api.postJson("/api/v1/categories", Map.of("name", name, "kind", kind)).json().get("id").asLong();
    }

    private long row(long account, LocalDate date, String amount, String direction, String description, Long categoryId) {
        var body = new HashMap<String, Object>(Map.of("accountId", account, "transactionDate", date.toString(),
            "amount", amount, "direction", direction, "description", description));
        if (categoryId != null) {
            body.put("categoryId", categoryId);
        }
        return posted(body);
    }

    private long transfer(long from, LocalDate date, String amount, String description, long to) {
        return posted(Map.of("accountId", from, "transactionDate", date.toString(), "amount", amount,
            "direction", "debit", "description", description, "transfer", true, "transferAccountId", to));
    }

    private long posted(Map<String, Object> body) {
        var r = api.postJson("/api/v1/transactions", body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get(0).get("id").asLong();
    }

    private void holding(long account, String symbol, boolean cash, LocalDate asOf, String worth, String basis) {
        jdbc.update("INSERT INTO security (user_id, symbol, is_cash) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            user, symbol, cash);
        jdbc.update("""
            INSERT INTO holding (user_id, account_id, security_id, as_of, market_value, cost_basis)
            SELECT ?, ?, id, ?, ?, ? FROM security WHERE user_id = ? AND symbol = ?
            """, user, account, asOf, new BigDecimal(worth), basis == null ? null : new BigDecimal(basis), user, symbol);
    }

    private JsonNode plan(Boolean countWithdrawals) {
        var body = new HashMap<String, Object>(Map.of("percent", "10", "startsOn", start.toString(),
            "givingCategoryId", giving, "incomeCategoryIds", List.of(pay)));
        if (countWithdrawals != null) {
            body.put("countWithdrawals", countWithdrawals);
        }
        var r = api.putJson("/api/v1/giving", body);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private static BigDecimal money(JsonNode node, String field) {
        return new BigDecimal(node.get(field).asText());
    }

    private String since() {
        return "Since " + start.format(LONG) + ": $5,000.00 came in as Paycheck";
    }

    @Test
    @DisplayName("only the gain counts, by the account's own proportion, wherever the money went")
    void theGainCounts() {
        // 10,000 wired to the shop, booked to the shop's books: 30% of it, 3,000.00, was gain.
        long wire = row(brokerage, out, "10000.00", "debit", "Wire to the shop", null);
        assertThat(api.putJson("/api/v1/transactions/" + wire + "/books",
            Map.of("ledgerEntityId", business)).status()).isEqualTo(200);

        var report = plan(true);

        assertThat(report.get("plan").get("countWithdrawals").asBoolean()).isTrue();
        assertThat(report.get("withdrawals").size()).isEqualTo(1);
        var w = report.get("withdrawals").get(0);
        assertThat(w.get("transactionId").asLong()).isEqualTo(wire);
        assertThat(w.get("date").asText()).isEqualTo(out.toString());
        assertThat(w.get("accountName").asText()).isEqualTo("Brokerage One");
        assertThat(w.get("description").asText()).isEqualTo("Wire to the shop");
        assertThat(money(w, "amount")).isEqualByComparingTo("10000.00");
        assertThat(money(w, "counted")).isEqualByComparingTo("3000.00");
        assertThat(w.get("how").asText()).isEqualTo("30.0% of the account was gain on " + counted.format(LONG)
            + " (worth $100,000.00, put in $70,000.00).");

        // 5,000 + 3,000 = 8,000; a tenth is 800.00. Income still means the chosen categories only.
        var month = report.get("months").get(0);
        assertThat(money(month, "income")).isEqualByComparingTo("5000.00");
        assertThat(money(month, "investmentGain")).isEqualByComparingTo("3000.00");
        assertThat(money(month, "due")).isEqualByComparingTo("800.00");
        assertThat(money(report, "income")).isEqualByComparingTo("5000.00");
        assertThat(money(report, "investmentGain")).isEqualByComparingTo("3000.00");
        assertThat(money(report, "due")).isEqualByComparingTo("800.00");
        assertThat(money(report, "behind")).isEqualByComparingTo("800.00");
        assertThat(report.get("unresolved").asInt()).isZero();
        assertThat(report.get("summary").asText()).isEqualTo(since()
            + ", and $3,000.00 of gain came out of investments; 10% of that is $800.00, and $0.00 was tithed."
            + " $800.00 short.");

        // The needs-a-look sentence is measured on the same 800.00.
        assertThat(api.get("/api/v1/digest/preview").body()).contains("Tithing is $800.00 short of 10%");
    }

    @Test
    @DisplayName("a retirement account counts in full")
    void retirementInFull() {
        long retirement = account(personal, "Retirement One", "retirement");
        transfer(retirement, out, "2000.00", "Distribution", checking);

        // No positions are needed: 5,000 + 2,000 = 7,000; a tenth is 700.00.
        var report = plan(true);
        var w = report.get("withdrawals").get(0);
        assertThat(money(w, "counted")).isEqualByComparingTo("2000.00");
        assertThat(w.get("how").asText()).isEqualTo("Retirement money, counted in full.");
        assertThat(money(report, "due")).isEqualByComparingTo("700.00");
    }

    @Test
    @DisplayName("a move to checking counts the same; a purchase, or a move to another investment account, does not")
    void whatIsAWithdrawal() {
        long other = account(personal, "Brokerage Two", "brokerage");
        long retirement = account(personal, "Retirement One", "retirement");
        // 1,234.56 x 30% = 370.368, so 370.37.
        long toChecking = transfer(brokerage, out, "1234.56", "To checking", checking);
        transfer(brokerage, out.plusDays(1), "800.00", "To the other brokerage", other);
        transfer(brokerage, out.plusDays(2), "600.00", "To retirement", retirement);
        // A purchase is a transfer that names no other account: cash changing form in this one.
        long bought = row(brokerage, out.plusDays(3), "400.00", "debit", "Bought a fund", null);
        assertThat(api.putJson("/api/v1/transactions/" + bought + "/transfer", Map.of("transfer", true)).status())
            .isEqualTo(200);
        // Money put in is not money taken out, and a deleted row is neither.
        row(brokerage, out.plusDays(4), "900.00", "credit", "Deposit", null);
        long gone = row(brokerage, out.plusDays(5), "700.00", "debit", "Typed by mistake", null);
        assertThat(api.delete("/api/v1/transactions/" + gone).status()).isLessThan(300);

        var report = plan(true);
        assertThat(report.get("withdrawals").size()).isEqualTo(1);
        assertThat(report.get("withdrawals").get(0).get("transactionId").asLong()).isEqualTo(toChecking);
        assertThat(money(report, "investmentGain")).isEqualByComparingTo("370.37");
        // 5,370.37; a tenth is 537.037, so 537.04.
        assertThat(money(report, "due")).isEqualByComparingTo("537.04");
    }

    @Test
    @DisplayName("an account worth less than was put in counts nothing, and says so")
    void aLoss() {
        long losing = account(personal, "Brokerage Two", "brokerage");
        holding(losing, "FUNDB", false, counted, "8000.00", "9000.00");
        row(losing, out, "1000.00", "debit", "Wire out", null);

        var report = plan(true);
        var w = report.get("withdrawals").get(0);
        assertThat(money(w, "counted")).isEqualByComparingTo("0");
        assertThat(w.get("how").asText()).isEqualTo("The account was worth less than was put in on "
            + counted.format(LONG) + ", so nothing counts.");
        // Worked out, and the answer is nothing: not the same as not worked out.
        assertThat(report.get("unresolved").asInt()).isZero();
        assertThat(report.get("summary").asText()).isEqualTo(since()
            + ", and $0.00 of gain came out of investments; 10% of that is $500.00, and $0.00 was tithed."
            + " $500.00 short.");
    }

    @Test
    @DisplayName("a gain that cannot be worked out is said, counted apart, and never taken as zero")
    void unresolved() {
        long noBasis = account(personal, "Brokerage Two", "brokerage");
        holding(noBasis, "FUNDB", false, counted, "8000.00", "5000.00");
        holding(noBasis, "FUNDC", false, counted, "2000.00", null);
        row(noBasis, out, "1000.00", "debit", "Wire out", null);

        var one = plan(true);
        var w = one.get("withdrawals").get(0);
        assertThat(w.get("counted").isNull()).isTrue();
        assertThat(w.get("how").asText()).isEqualTo(
            "The gain could not be worked out: the positions file gives no cost basis for 1 holding.");
        assertThat(one.get("unresolved").asInt()).isEqualTo(1);
        assertThat(money(one, "due")).isEqualByComparingTo("500.00");
        assertThat(one.get("summary").asText()).isEqualTo(since()
            + ", and $0.00 of gain came out of investments; 10% of that is $500.00, and $0.00 was tithed."
            + " $500.00 short."
            + " 1 withdrawal from investments could not be worked out and is not in these figures.");

        // Two more: no positions at all, and positions worth nothing. One good one beside them.
        long never = account(personal, "Brokerage Three", "brokerage");
        row(never, out.plusDays(1), "200.00", "debit", "Wire out", null);
        long empty = account(personal, "Brokerage Four", "brokerage");
        holding(empty, "FUNDB", false, counted, "0.00", "100.00");
        row(empty, out.plusDays(2), "300.00", "debit", "Wire out", null);
        row(brokerage, out.plusDays(3), "1000.00", "debit", "Wire out", null);

        var three = api.get("/api/v1/giving").json();
        assertThat(three.get("withdrawals").size()).isEqualTo(4);
        assertThat(three.get("withdrawals").get(1).get("how").asText()).isEqualTo(
            "The gain could not be worked out: no positions have been imported for this account.");
        assertThat(three.get("withdrawals").get(2).get("how").asText()).isEqualTo(
            "The gain could not be worked out: the positions on " + counted.format(LONG)
                + " say the account was worth nothing.");
        assertThat(three.get("unresolved").asInt()).isEqualTo(3);
        // 30% of 1,000 is 300: 5,300, and a tenth is 530.00.
        assertThat(money(three, "due")).isEqualByComparingTo("530.00");
        assertThat(three.get("summary").asText()).endsWith(
            " 3 withdrawals from investments could not be worked out and are not in these figures.");
    }

    @Test
    @DisplayName("the positions nearest the day answer: the last before it, or the first after when there is none")
    void whichPositions() {
        // Before the 5th there are no positions, so the 5th's 30% answers for the 3rd: 30.00.
        row(brokerage, start.plusDays(2), "100.00", "debit", "Early wire", null);
        // On the 8th it was worth 100,000 with 50,000 put in: 50% of 100 on the 10th is 50.00. The
        // later one, on the 15th with no gain, is not the answer for the 10th.
        holding(brokerage, "FUNDA", false, start.plusDays(7), "100000.00", "50000.00");
        holding(brokerage, "FUNDA", false, start.plusDays(14), "100000.00", "100000.00");
        row(brokerage, out, "100.00", "debit", "Later wire", null);

        var found = plan(true).get("withdrawals");
        assertThat(money(found.get(0), "counted")).isEqualByComparingTo("30.00");
        assertThat(found.get(0).get("how").asText()).contains("gain on " + counted.format(LONG));
        assertThat(money(found.get(1), "counted")).isEqualByComparingTo("50.00");
        assertThat(found.get(1).get("how").asText()).contains("gain on " + start.plusDays(7).format(LONG));
    }

    @Test
    @DisplayName("nothing from books held for someone else, from the business, or from before the plan")
    void whatIsNotCounted() {
        long children = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held"))
            .json().get("id").asLong();
        long theirs = account(children, "Brokerage Two", "brokerage");
        holding(theirs, "FUNDA", false, counted, "1000.00", "500.00");
        long wire = row(theirs, out, "400.00", "debit", "Their wire", null);
        // Even booked to the household: it is the account's books that say whose money it was.
        assertThat(api.putJson("/api/v1/transactions/" + wire + "/books",
            Map.of("ledgerEntityId", personal)).status()).isEqualTo(200);
        long shops = account(business, "Shop Brokerage", "brokerage");
        row(shops, out, "250.00", "debit", "Shop wire", null);
        row(brokerage, start.minusDays(1), "10000.00", "debit", "Before the plan", null);

        var report = plan(true);
        assertThat(report.get("withdrawals").size()).isZero();
        assertThat(money(report, "investmentGain")).isEqualByComparingTo("0");
        // On, with nothing taken out: the sentence is the one it always was.
        assertThat(report.get("summary").asText()).isEqualTo(since()
            + ", 10% of that is $500.00, and $0.00 was tithed. $500.00 short.");
    }

    @Test
    @DisplayName("a wire whose other side is unknown is listed undecided, and counts once it is said where it went")
    void aWireNobodyPaired() {
        // What the importer leaves behind when it cannot pair a wire: a transfer naming no account.
        long wire = row(brokerage, out, "2000.00", "debit", "WIRE TRANSFER TO BANK (Cash)", null);
        assertThat(api.putJson("/api/v1/transactions/" + wire + "/transfer", Map.of("transfer", true)).status())
            .isEqualTo(200);
        // A purchase is the same shape and is not worded as money sent out.
        long bought = row(brokerage, out, "300.00", "debit", "YOU BOUGHT FUND A (Cash)", null);
        assertThat(api.putJson("/api/v1/transactions/" + bought + "/transfer", Map.of("transfer", true)).status())
            .isEqualTo(200);

        var before = plan(true);
        assertThat(before.get("withdrawals").size()).isEqualTo(1);
        assertThat(before.get("withdrawals").get(0).get("counted").isNull()).isTrue();
        assertThat(before.get("withdrawals").get(0).get("how").asText()).isEqualTo(
            "Not counted yet: this reads as money sent out, and the account that received it is not known."
                + " Say which account it went to, or that it is not a transfer.");
        assertThat(before.get("unresolved").asInt()).isEqualTo(1);
        assertThat(money(before, "due")).isEqualByComparingTo("500.00");

        // To its own account is refused in a sentence.
        var own = api.putJson("/api/v1/transactions/" + wire + "/transfer",
            Map.of("transfer", true, "transferAccountId", brokerage));
        assertThat(own.status()).isEqualTo(422);
        assertThat(own.body()).contains("A transfer goes to another account, not back to its own.");

        assertThat(api.putJson("/api/v1/transactions/" + wire + "/transfer",
            Map.of("transfer", true, "transferAccountId", checking)).status()).isEqualTo(200);
        var after = api.get("/api/v1/giving").json();
        // 2,000.00 x 30% = 600.00; 5,600.00, a tenth is 560.00.
        assertThat(after.get("unresolved").asInt()).isZero();
        assertThat(money(after, "investmentGain")).isEqualByComparingTo("600.00");
        assertThat(money(after, "due")).isEqualByComparingTo("560.00");
    }

    @Test
    @DisplayName("a plan that does not count withdrawals says and adds up what it always did")
    void off() {
        row(brokerage, out, "10000.00", "debit", "Wire out", null);

        assertThat(plan(true).get("withdrawals").size()).isEqualTo(1);
        // Saving without the choice is saving no.
        for (Boolean choice : new Boolean[] {null, false}) {
            var report = plan(choice);
            assertThat(report.get("plan").get("countWithdrawals").asBoolean()).isFalse();
            assertThat(report.get("withdrawals").size()).isZero();
            assertThat(report.get("unresolved").asInt()).isZero();
            assertThat(money(report, "investmentGain")).isEqualByComparingTo("0");
            assertThat(money(report, "due")).isEqualByComparingTo("500.00");
            assertThat(report.get("summary").asText()).isEqualTo(since()
                + ", 10% of that is $500.00, and $0.00 was tithed. $500.00 short.");
        }
    }
}

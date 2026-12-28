package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;
import llc.feelingfroggy.finances.domain.Dates;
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
 * Past net worth, against a made-up household worked out by hand. Days are counted back from today,
 * so {@code ago(40)} is forty days ago; every figure asserted is reached in the comment above it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Net worth on past days")
class NetWorthHistoryTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private long personal;
    private Long user;
    private final LocalDate today = LocalDate.now(ZoneId.of("America/Chicago"));

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        for (var e : api.get("/api/v1/entities").json()) {
            if ("personal".equals(e.get("kind").asText())) {
                personal = e.get("id").asLong();
            }
        }
    }

    private LocalDate ago(int days) {
        return today.minusDays(days);
    }

    private long account(long books, String name, String type) {
        var r = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", books, "name", name, "accountType", type));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json().get("id").asLong();
    }

    private long row(long account, LocalDate date, String amount, String direction, String what, Long transferTo) {
        var body = new HashMap<String, Object>(Map.of("accountId", account, "transactionDate", date.toString(),
            "amount", amount, "direction", direction, "description", what));
        if (transferTo != null) {
            body.put("transfer", true);
            body.put("transferAccountId", transferTo);
        }
        var r = api.postJson("/api/v1/transactions", body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return jdbc.queryForObject("SELECT id FROM transaction WHERE account_id = ? AND description = ?",
            Long.class, account, what);
    }

    private void state(long account, String balance, LocalDate asOf) {
        var r = api.postJson("/api/v1/accounts/" + account + "/balance", Map.of("balance", balance, "asOf", asOf.toString()));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
    }

    private void holding(long account, String symbol, LocalDate asOf, String value) {
        Long security = jdbc.queryForObject("""
            INSERT INTO security (user_id, symbol) VALUES (?, ?)
            ON CONFLICT (user_id, symbol) DO UPDATE SET symbol = EXCLUDED.symbol RETURNING id
            """, Long.class, user, symbol);
        jdbc.update("INSERT INTO holding (user_id, account_id, security_id, as_of, market_value) VALUES (?, ?, ?, ?, ?)",
            user, account, security, asOf, new BigDecimal(value));
    }

    private void secure(long debt, long asset) {
        var r = api.putJson("/api/v1/accounts/" + debt, Map.of("securedByAccountId", asset));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("securedByAccountId").asLong()).isEqualTo(asset);
    }

    private String refused(long account, Map<String, Object> change) {
        var r = api.putJson("/api/v1/accounts/" + account, change);
        assertThat(r.status()).as(r.body()).isEqualTo(422);
        return r.json().get("detail").asText();
    }

    /** "House 200000.00", for each account in one entry. */
    private static List<String> together(JsonNode entry) {
        return StreamSupport.stream(entry.get("together").spliterator(), false)
            .map(p -> p.get("name").asText() + " " + new BigDecimal(p.get("amount").asText()).setScale(2).toPlainString())
            .toList();
    }

    private JsonNode history() {
        var r = api.get("/api/v1/reports/net-worth/worked-history");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private static BigDecimal on(JsonNode line, LocalDate day) {
        for (var p : line.get("points")) {
            if (p.get("asOf").asText().equals(day.toString())) {
                return new BigDecimal(p.get("amount").asText());
            }
        }
        return null;
    }

    /** "Rainy day 2026-11-20 300.00", in the order given. */
    private static List<String> joined(JsonNode line) {
        return StreamSupport.stream(line.get("joined").spliterator(), false)
            .map(j -> j.get("name").asText() + " " + j.get("asOf").asText() + " "
                + new BigDecimal(j.get("amount").asText()).setScale(2).toPlainString()).toList();
    }

    private JsonNode accountLine(long account) {
        var r = api.get("/api/v1/accounts/" + account + "/worked-history");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r.json();
    }

    private static List<LocalDate> days(JsonNode line) {
        return StreamSupport.stream(line.get("points").spliterator(), false)
            .map(p -> LocalDate.parse(p.get("asOf").asText())).toList();
    }

    private BigDecimal headline() {
        for (var r : api.get("/api/v1/reports/net-worth").json()) {
            if (r.get("ledgerEntityId").isNull()) {
                return new BigDecimal(r.get("netWorth").asText());
            }
        }
        throw new AssertionError("no combined row");
    }

    /**
     * Checking, with its one checkpoint in the middle: 1,000.00 at the end of day 40.
     *
     * <pre>
     *   day 60  +500.00 pay            1,150.00   (1,030.00 and the 120.00 put back)
     *   day 50  -120.00 power          1,030.00   (1,000.00 and the 30.00 put back)
     *   day 45  -999.00 deleted        nothing
     *   day 40   -30.00 water          1,000.00   the checkpoint, which has the 30.00 in it
     *   day 39   -10.00 lunch            990.00   made on day 41, posted on day 39
     *   day 20   -75.50 tires            914.50
     * </pre>
     */
    private long checking() {
        long checking = account(personal, "Everyday checking", "checking");
        row(checking, ago(60), "500.00", "credit", "Pay", null);
        row(checking, ago(50), "120.00", "debit", "Power", null);
        long gone = row(checking, ago(45), "999.00", "debit", "Typed twice", null);
        assertThat(api.delete("/api/v1/transactions/" + gone).status()).isLessThan(300);
        row(checking, ago(40), "30.00", "debit", "Water", null);
        long lunch = row(checking, ago(41), "10.00", "debit", "Lunch", null);
        jdbc.update("UPDATE transaction SET posted_date = ? WHERE id = ?", ago(39), lunch);
        row(checking, ago(20), "75.50", "debit", "Tires", null);
        state(checking, "1000.00", ago(40));
        return checking;
    }

    /** A card: 550.00 owed from day 55, 600.00 from day 48 (stated on day 45), 500.00 from day 25. */
    private void card() {
        long card = account(personal, "Everyday card", "credit_card");
        row(card, ago(55), "80.00", "debit", "Shoes", null);
        row(card, ago(48), "50.00", "debit", "Books", null);
        state(card, "-600.00", ago(45));
        row(card, ago(25), "100.00", "credit", "Payment thank you", null);
    }

    @Test
    @DisplayName("a balance is the checkpoint before the day plus what came after, or the one after it walked back")
    void aroundACheckpoint() {
        checking();
        card();

        var banks = history().get("banks");

        // The card's first row is on day 55, so that is where both are known.
        assertThat(banks.get("startsOn").asText()).isEqualTo(ago(55).toString());
        assertThat(days(banks).getFirst()).isEqualTo(ago(55));
        assertThat(on(banks, ago(56))).isNull();
        // Before the checkpoint: 1,150.00 - 550.00, then the power bill, then the books.
        assertThat(on(banks, ago(55))).isEqualByComparingTo("600.00");
        assertThat(on(banks, ago(51))).isEqualByComparingTo("600.00");
        assertThat(on(banks, ago(50))).isEqualByComparingTo("480.00");
        assertThat(on(banks, ago(48))).isEqualByComparingTo("430.00");
        // The deleted 999.00 on day 45 moves nothing, and lunch waits for the day it posted.
        assertThat(on(banks, ago(45))).isEqualByComparingTo("430.00");
        assertThat(on(banks, ago(41))).isEqualByComparingTo("430.00");
        // On it, 1,000.00 - 600.00, and after it.
        assertThat(on(banks, ago(40))).isEqualByComparingTo("400.00");
        assertThat(on(banks, ago(39))).isEqualByComparingTo("390.00");
        assertThat(on(banks, ago(25))).isEqualByComparingTo("490.00");
        assertThat(on(banks, ago(20))).isEqualByComparingTo("414.50");
        assertThat(on(banks, today)).isEqualByComparingTo("414.50").isEqualByComparingTo(headline());

        assertThat(banks.get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(55))
            + ", the first day every bank account and card is known. Everyday card starts last.");
        // 414.50 - 600.00.
        assertThat(banks.get("span").asText()).isEqualTo(Dates.date(ago(55)) + " to " + Dates.date(today)
            + ", one point a day. Down $185.50 from first to last.");
    }

    @Test
    @DisplayName("each line starts where its last account is known, and says which one that is")
    void twoLines() {
        long checking = checking();
        card();
        // Savings begins late: 300.00 stated on day 35, then 200.00 moved in from checking on day 30.
        long savings = account(personal, "Rainy day", "savings");
        state(savings, "300.00", ago(35));
        row(checking, ago(30), "200.00", "debit", "To savings", savings);
        // 4,000.00 went in on day 58, which is not what it was worth then. Two positions files:
        // 5,000.00 + 2,500.50 on day 33, and 8,000.00 on day 10.
        long brokerage = account(personal, "Example brokerage", "brokerage");
        row(brokerage, ago(58), "4000.00", "credit", "Deposit", null);
        holding(brokerage, "FUNDA", ago(33), "5000.00");
        holding(brokerage, "FUNDB", ago(33), "2500.50");
        holding(brokerage, "FUNDA", ago(10), "8000.00");
        // Somebody else's money, known only from day 5: in neither line, and holding neither back.
        long books = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json().get("id").asLong();
        state(account(books, "Savings for one", "savings"), "4200.00", ago(5));

        var history = history();
        var banks = history.get("banks");
        var all = history.get("netWorth");

        assertThat(banks.get("startsOn").asText()).isEqualTo(ago(35).toString());
        assertThat(banks.get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(35))
            + ", the first day every bank account and card is known. Rainy day starts last.");
        // 990.00 + 300.00 - 600.00, and the same after the transfer: 790.00 + 500.00 - 600.00.
        assertThat(on(banks, ago(36))).isNull();
        assertThat(on(banks, ago(35))).isEqualByComparingTo("690.00");
        assertThat(on(banks, ago(31))).isEqualByComparingTo("690.00");
        assertThat(on(banks, ago(30))).isEqualByComparingTo("690.00");
        // 100.00 off the card, then 75.50 of tires.
        assertThat(on(banks, ago(25))).isEqualByComparingTo("790.00");
        assertThat(on(banks, ago(20))).isEqualByComparingTo("714.50");
        assertThat(on(banks, today)).isEqualByComparingTo("714.50");

        assertThat(all.get("startsOn").asText()).isEqualTo(ago(33).toString());
        assertThat(all.get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(33))
            + ", the first day every account is known. Example brokerage starts last."
            + " That is as far back as Example brokerage is known: it has no trade history on record before"
            + " its first positions file.");
        // Nothing to walk back through, so there is no line of its own, and that is said.
        assertThat(history.get("investments").get("startsOn").isNull()).isTrue();
        assertThat(history.get("investments").get("startReason").asText())
            .isEqualTo("No investment account is known before its first positions file yet.");
        assertThat(history.get("investmentNotes")).extracting(JsonNode::asText).containsExactly(
            "Example brokerage is not in this line. It has no trade history on record, so it is known only from"
                + " its first positions file.");
        assertThat(history.get("fillingIn").isNull()).isTrue();
        assertThat(on(all, ago(34))).isNull();
        // 690.00 + 7,500.50, kept until the next file: 714.50 + 7,500.50, then 714.50 + 8,000.00.
        assertThat(on(all, ago(33))).isEqualByComparingTo("8190.50");
        assertThat(on(all, ago(30))).isEqualByComparingTo("8190.50");
        assertThat(on(all, ago(11))).isEqualByComparingTo("8215.00");
        assertThat(on(all, ago(10))).isEqualByComparingTo("8714.50");
        assertThat(on(all, today)).isEqualByComparingTo("8714.50").isEqualByComparingTo(headline());
        // 8,714.50 - 8,190.50.
        assertThat(all.get("span").asText()).endsWith("one point a day. Up $524.00 from first to last.");
        assertThat(history.get("notes")).isEmpty();
    }

    @Test
    @DisplayName("what is known goes back to the first account, and each one that comes in later says when and with how much")
    void whatIsKnown() {
        long checking = checking();
        card();
        long savings = account(personal, "Rainy day", "savings");
        state(savings, "300.00", ago(35));
        row(checking, ago(30), "200.00", "debit", "To savings", savings);
        long brokerage = account(personal, "Example brokerage", "brokerage");
        holding(brokerage, "FUNDA", ago(33), "5000.00");
        holding(brokerage, "FUNDB", ago(33), "2500.50");
        holding(brokerage, "FUNDA", ago(10), "8000.00");
        long books = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json().get("id").asLong();
        long theirs = account(books, "Savings for one", "savings");
        state(theirs, "4200.00", ago(50));

        var history = history();
        var known = history.get("known");

        assertThat(known.get("startsOn").asText()).isEqualTo(ago(60).toString());
        assertThat(known.get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(60))
            + ", the first day any account is known, with Everyday checking.");
        // Checking alone, 1,150.00. The card comes in owing 550.00, which is not money lost.
        assertThat(on(known, ago(61))).isNull();
        assertThat(on(known, ago(60))).isEqualByComparingTo("1150.00");
        assertThat(on(known, ago(56))).isEqualByComparingTo("1150.00");
        assertThat(on(known, ago(55))).isEqualByComparingTo("600.00");
        // 990.00 - 600.00, then savings comes in with 300.00, then the brokerage with 7,500.50.
        assertThat(on(known, ago(36))).isEqualByComparingTo("390.00");
        assertThat(on(known, ago(35))).isEqualByComparingTo("690.00");
        assertThat(on(known, ago(34))).isEqualByComparingTo("690.00");
        assertThat(on(known, ago(33))).isEqualByComparingTo("8190.50");
        // The children's savings, known from day 50, is in none of it.
        assertThat(joined(known)).containsExactly("Everyday checking " + ago(60) + " 1150.00",
            "Everyday card " + ago(55) + " -550.00", "Rainy day " + ago(35) + " 300.00",
            "Example brokerage " + ago(33) + " 7500.50");

        // From the day every account is known the two are one line, up to the headline.
        var all = history.get("netWorth");
        assertThat(all.get("startsOn").asText()).isEqualTo(ago(33).toString());
        for (LocalDate day : days(all)) {
            assertThat(on(known, day)).as(day.toString()).isEqualByComparingTo(on(all, day));
        }
        assertThat(on(known, today)).isEqualByComparingTo("8714.50").isEqualByComparingTo(headline());

        // 8,714.50 - 1,150.00 = 7,564.50, of which -550.00 + 300.00 + 7,500.50 = 7,250.50 came in with them.
        assertThat(known.get("span").asText()).endsWith("Up $7,564.50 from first to last."
            + " Accounts whose records begin later added $7,250.50, and everything else added $314.00.");
        assertThat(known.get("leavesOut").asText()).startsWith("Before " + Dates.date(ago(33))
            + " this leaves out: Everyday card (until " + Dates.date(ago(55)) + "), Rainy day (until "
            + Dates.date(ago(35)) + "), Example brokerage (until " + Dates.date(ago(33)) + ").");

        // Each account by itself is on the same figures, and so is one held for somebody else.
        var card = accountLine(jdbc.queryForObject("SELECT id FROM account WHERE name = 'Everyday card'", Long.class));
        assertThat(card.get("startsOn").asText()).isEqualTo(ago(55).toString());
        assertThat(on(card, ago(55))).isEqualByComparingTo("-550.00");
        assertThat(on(card, today)).isEqualByComparingTo("-500.00");
        assertThat(on(accountLine(brokerage), ago(11))).isEqualByComparingTo("7500.50");
        assertThat(accountLine(brokerage).get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(33))
            + ", the first day this account is known: it has no trade history on record before its first positions file.");
        assertThat(on(accountLine(theirs), today)).isEqualByComparingTo("4200.00");
        assertThat(api.get("/api/v1/accounts/999999/worked-history").status()).isEqualTo(404);
    }

    @Test
    @DisplayName("an account that comes in between two month ends has a point the day before and the day itself")
    void comesInOnItsDay() {
        long checking = account(personal, "Everyday checking", "checking");
        row(checking, today.minusMonths(8).withDayOfMonth(10), "100.00", "credit", "Opening", null);
        LocalDate begins = today.minusMonths(5).withDayOfMonth(12);
        state(account(personal, "Rainy day", "savings"), "2000.00", begins);

        var history = history();

        var known = history.get("known");
        assertThat(on(known, begins.minusDays(1))).isEqualByComparingTo("100.00");
        assertThat(on(known, begins)).isEqualByComparingTo("2100.00");
        // The day before is this line's alone; the others keep to starts, month ends and recent days.
        assertThat(days(history.get("banks"))).contains(begins).doesNotContain(begins.minusDays(1));
        assertThat(days(history.get("netWorth"))).contains(begins).doesNotContain(begins.minusDays(1));
        assertThat(days(known)).isSorted().doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("month ends until ninety days ago, then every day, and never an end of the month under way")
    void spacing() {
        long checking = account(personal, "Everyday checking", "checking");
        LocalDate first = today.minusMonths(8).withDayOfMonth(10);
        // No checkpoint, so its rows are all there is: 100.00, and 40.00 less from the next month's 1st.
        row(checking, first, "100.00", "credit", "Opening", null);
        LocalDate next = first.plusMonths(1).withDayOfMonth(1);
        row(checking, next, "40.00", "debit", "Water", null);

        var banks = history().get("banks");

        LocalDate daily = today.minusDays(89);
        var days = days(banks);
        var older = days.stream().filter(d -> d.isBefore(daily)).toList();
        assertThat(older.getFirst()).isEqualTo(first);
        assertThat(older.subList(1, older.size())).isNotEmpty()
            .allSatisfy(d -> assertThat(d).isEqualTo(YearMonth.from(d).atEndOfMonth()));
        // One for the start and one for each month whose end is before the daily stretch.
        assertThat(older).hasSize(1 + (int) first.withDayOfMonth(1).until(daily.withDayOfMonth(1)).toTotalMonths());
        assertThat(days.stream().filter(d -> !d.isBefore(daily)))
            .containsExactlyElementsOf(daily.datesUntil(today.plusDays(1)).toList());
        assertThat(on(banks, first)).isEqualByComparingTo("100.00");
        assertThat(on(banks, next.minusDays(1))).isEqualByComparingTo("100.00");
        assertThat(on(banks, YearMonth.from(next).atEndOfMonth())).isEqualByComparingTo("60.00");
        assertThat(banks.get("span").asText()).isEqualTo(Dates.date(first) + " to " + Dates.date(today)
            + ", month ends and then every day from " + Dates.date(daily) + ". Down $40.00 from first to last.");
        // One account: there is no other for it to start after.
        assertThat(banks.get("startReason").asText()).doesNotContain("last");
        // Nothing comes in later, so what is known leaves nothing out and is every account throughout.
        var known = history().get("known");
        assertThat(known.get("leavesOut").isNull()).isTrue();
        assertThat(known.get("points")).isEqualTo(history().get("netWorth").get("points"));
        assertThat(known.get("span").asText()).endsWith("Down $40.00 from first to last.");
    }

    @Test
    @DisplayName("nothing on record is said, not drawn as zero, and a stated value is never carried backwards")
    void unknowns() {
        var empty = history();
        assertThat(empty.get("banks").get("startsOn").isNull()).isTrue();
        assertThat(empty.get("banks").get("points")).isEmpty();
        assertThat(empty.get("banks").get("startReason").asText())
            .isEqualTo("No bank account or card has anything on record yet.");
        assertThat(empty.get("netWorth").get("startReason").asText()).isEqualTo("No account has anything on record yet.");
        assertThat(empty.get("investments").isNull()).isTrue();
        assertThat(empty.get("known").get("startsOn").isNull()).isTrue();
        assertThat(empty.get("known").get("points")).isEmpty();
        assertThat(empty.get("known").get("startReason").asText()).isEqualTo("No account has anything on record yet.");

        // A house and a pension with stated values, and an account nothing has been brought in for.
        long house = account(personal, "House", "property");
        state(house, "200000.00", ago(12));
        long mortgage = account(personal, "Mortgage", "loan");
        state(mortgage, "-150000.00", ago(5));
        long pension = account(personal, "Old pension", "retirement");
        row(pension, ago(30), "50.00", "credit", "Contribution", null);
        state(pension, "9000.00", ago(7));
        long checking = account(personal, "Everyday checking", "checking");
        state(checking, "10.00", ago(9));
        account(personal, "Unused savings", "savings");
        row(checking, today.plusDays(3), "4.00", "debit", "Written ahead", null);

        var history = history();
        // Neither the house nor the mortgage on it is a bank account. The pension's contribution says nothing about day 30.
        assertThat(history.get("banks").get("startsOn").asText()).isEqualTo(ago(9).toString());
        assertThat(on(history.get("banks"), today)).isEqualByComparingTo("10.00");
        assertThat(history.get("netWorth").get("startsOn").asText()).isEqualTo(ago(5).toString());
        // 200,000.00 - 150,000.00 + 9,000.00 + 10.00.
        assertThat(on(history.get("netWorth"), today)).isEqualByComparingTo("59010.00");
        assertThat(history.get("netWorth").get("startReason").asText()).endsWith("Mortgage starts last.");
        // The house is apart. The mortgage is tied to nothing, so it is in the line: 9,010.00 - 150,000.00.
        assertThat(on(history.get("known"), ago(12))).isNull();
        assertThat(on(history.get("known"), ago(9))).isEqualByComparingTo("10.00");
        assertThat(on(history.get("known"), ago(6))).isEqualByComparingTo("9010.00");
        assertThat(on(history.get("known"), ago(5))).isEqualByComparingTo("-140990.00");
        assertThat(apart(history)).containsExactly("House 200000.00 " + ago(12));
        assertThat(joined(history.get("known"))).contains("Mortgage " + ago(5) + " -150000.00")
            .noneMatch(j -> j.startsWith("Unused savings") || j.startsWith("House"));
        assertThat(accountLine(jdbc.queryForObject("SELECT id FROM account WHERE name = 'Unused savings'", Long.class))
            .get("startReason").asText()).isEqualTo("Nothing is on record for this account yet.");
        assertThat(history.get("notes")).extracting(JsonNode::asText).containsExactly(
            "Unused savings has nothing on record yet and is in neither line.",
            "Anything dated after " + Dates.date(today) + " is not in the lines yet.");
    }

    @Test
    @DisplayName("a statement whose period ends after today is walked back from, and nothing is said of it")
    void aStatementEndingLater() {
        long checking = account(personal, "Everyday checking", "checking");
        row(checking, ago(4), "25.00", "debit", "Lunch", null);
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, closing_balance)
            VALUES (?, ?, ?, ?, 300.00)
            """, user, checking, ago(10), today.plusDays(5));

        var history = history();
        // 300.00 at the end of it, and nothing dated between today and then.
        assertThat(on(history.get("banks"), ago(4))).isEqualByComparingTo("300.00");
        assertThat(on(history.get("banks"), today)).isEqualByComparingTo("300.00").isEqualByComparingTo(headline());
        assertThat(history.get("notes")).isEmpty();
    }

    /** Checking, 1,000.00 from day 40 on, and in every line from then. */
    private long steadyChecking() {
        long checking = account(personal, "Everyday checking", "checking");
        state(checking, "1000.00", ago(40));
        return checking;
    }

    /** "House 200000.00 2026-11-20", for each account kept apart, in the order given. */
    private static List<String> apart(JsonNode history) {
        return StreamSupport.stream(history.get("known").get("apart").get("groups").spliterator(), false)
            .flatMap(g -> StreamSupport.stream(g.get("accounts").spliterator(), false))
            .map(a -> a.get("name").asText() + " "
                + new BigDecimal(a.get("amount").asText()).setScale(2).toPlainString() + " " + a.get("asOf").asText())
            .toList();
    }

    private static BigDecimal net(JsonNode apart) {
        return new BigDecimal(apart.get("net").asText());
    }

    @Test
    @DisplayName("property and the debts tied to it are beside the line, and with them its last point is net worth")
    void propertyIsApart() {
        steadyChecking();
        assertThat(history().get("known").get("apart").isNull()).isTrue();

        // 200,000.00 stated on day 9, and 150,000.00 owed on day 30 with 500.00 paid off since.
        long house = account(personal, "House", "property");
        state(house, "200000.00", ago(9));
        long mortgage = account(personal, "Mortgage", "loan");
        state(mortgage, "-150000.00", ago(30));
        row(mortgage, ago(20), "500.00", "credit", "Principal", null);
        secure(mortgage, house);
        // Tied to nothing, so it is in the line: 1,000.00 - 3,000.00.
        state(account(personal, "Car loan", "loan"), "-3000.00", ago(15));
        // Somebody else's house is in neither.
        long books = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json().get("id").asLong();
        state(account(books, "Cabin", "property"), "70000.00", ago(3));

        var history = history();
        var known = history.get("known");
        for (int day : List.of(40, 30, 20, 16)) {
            assertThat(on(known, ago(day))).as("day " + day).isEqualByComparingTo("1000.00");
        }
        for (int day : List.of(15, 10, 9, 0)) {
            assertThat(on(known, ago(day))).as("day " + day).isEqualByComparingTo("-2000.00");
        }
        assertThat(joined(known)).containsExactly("Everyday checking " + ago(40) + " 1000.00",
            "Car loan " + ago(15) + " -3000.00");
        assertThat(known.get("leavesOut").asText()).doesNotContain("House", "Mortgage");
        assertThat(known.get("neverIn")).isEmpty();

        // 200,000.00 - 149,500.00 = 50,500.00, and -2,000.00 + 50,500.00 = 48,500.00.
        var apart = known.get("apart");
        assertThat(apart(history)).containsExactly("House 200000.00 " + ago(9), "Mortgage -149500.00 " + ago(30));
        assertThat(apart.get("groups")).hasSize(1);
        assertThat(apart.get("groups").get(0).get("name").asText()).isEqualTo("House and Mortgage");
        assertThat(net(apart.get("groups").get(0))).isEqualByComparingTo("50500.00");
        assertThat(net(apart)).isEqualByComparingTo("50500.00");
        assertThat(headline()).isEqualByComparingTo("48500.00");
        assertThat(on(known, today).add(net(apart))).isEqualByComparingTo(headline());
        assertThat(apart.get("sentence").asText()).isEqualTo("House and Mortgage are kept beside this line:"
            + " $50,500.00 between them today. House has one stated value, from " + Dates.date(ago(9)) + ", so it has no"
            + " past to draw. Mortgage is known from " + Dates.date(ago(30)) + "."
            + " With them, net worth today is $48,500.00.");

        // The line of every account is as it was: it has them all, from the day the last is known.
        assertThat(history.get("netWorth").get("startsOn").asText()).isEqualTo(ago(9).toString());
        assertThat(on(history.get("netWorth"), ago(9))).isEqualByComparingTo("48500.00");
        assertThat(history.get("notes")).isEmpty();

        // Untied, the mortgage goes back into the line: -2,000.00 - 149,500.00. The sum is the same.
        api.putJson("/api/v1/accounts/" + mortgage, Map.of("unsecured", true));
        var untied = history();
        assertThat(on(untied.get("known"), today)).isEqualByComparingTo("-151500.00");
        assertThat(apart(untied)).containsExactly("House 200000.00 " + ago(9));
        assertThat(untied.get("known").get("apart").get("sentence").asText()).isEqualTo("House is kept beside this line:"
            + " $200,000.00 today. House has one stated value, from " + Dates.date(ago(9)) + ", so it has no"
            + " past to draw. With it, net worth today is $48,500.00.");
    }

    @Test
    @DisplayName("each property is a group of its own, and one side of a pair with nothing on record holds back nothing")
    void apartGroups() {
        // Known before the line begins, and the only thing known at first.
        long house = account(personal, "House", "property");
        long mortgage = account(personal, "Mortgage", "loan");
        state(mortgage, "-150000.00", ago(50));
        secure(mortgage, house);

        var alone = history().get("known");
        assertThat(alone.get("points")).isEmpty();
        assertThat(alone.get("startReason").asText()).isEqualTo("No account can be counted here yet.");
        assertThat(alone.get("neverIn")).isEmpty();
        assertThat(alone.get("apart").get("sentence").asText()).startsWith("Mortgage is kept beside this line: -$150,000.00 today. Mortgage has one stated balance, from ");

        steadyChecking();
        state(account(personal, "Car", "property"), "9000.00", ago(50));
        var history = history();
        var known = history.get("known");
        assertThat(known.get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(40))
            + ", the first day any account is in this line, and every account in it is known from then on.");
        assertThat(known.get("leavesOut").isNull()).isTrue();
        assertThat(known.get("apart").get("groups")).extracting(g -> g.get("name").asText())
            .containsExactly("Car", "Mortgage");
        // 9,000.00 - 150,000.00 = -141,000.00, and with the 1,000.00 in checking -140,000.00.
        assertThat(net(known.get("apart"))).isEqualByComparingTo("-141000.00");
        assertThat(headline()).isEqualByComparingTo("-140000.00");
        assertThat(on(known, today).add(net(known.get("apart")))).isEqualByComparingTo(headline());
        assertThat(known.get("apart").get("sentence").asText()).isEqualTo("Car and Mortgage are kept beside this line:"
            + " -$141,000.00 between them today. Car has one stated value, from " + Dates.date(ago(50)) + ", so it has no"
            + " past to draw. Mortgage has one stated balance, from " + Dates.date(ago(50)) + ", so it has no past to"
            + " draw. With them, net worth today is -$140,000.00.");
        assertThat(history.get("notes")).extracting(JsonNode::asText)
            .containsExactly("House has nothing on record yet and is in neither line.");
    }

    @Test
    @DisplayName("a debt known before what it is secured by waits for it, and the two come in as one with their net")
    void debtKnownFirst() {
        steadyChecking();
        long margin = account(personal, "Margin loan", "loan");
        state(margin, "-150000.00", ago(30));
        row(margin, ago(20), "500.00", "credit", "Principal", null);
        long holdings = account(personal, "Holdings", "brokerage");
        state(holdings, "200000.00", ago(9));

        // Not tied together, each comes in on its own day: 1,000.00 - 150,000.00 is the dip nobody suffered.
        var untied = history();
        assertThat(on(untied.get("known"), ago(31))).isEqualByComparingTo("1000.00");
        assertThat(on(untied.get("known"), ago(30))).isEqualByComparingTo("-149000.00");
        // 1,000.00 - 149,500.00, then the holdings.
        assertThat(on(untied.get("known"), ago(10))).isEqualByComparingTo("-148500.00");
        assertThat(on(untied.get("known"), ago(9))).isEqualByComparingTo("51500.00");
        assertThat(joined(untied.get("known"))).containsExactly("Everyday checking " + ago(40) + " 1000.00",
            "Margin loan " + ago(30) + " -150000.00", "Holdings " + ago(9) + " 200000.00");
        assertThat(untied.get("known").get("joined")).allSatisfy(j -> assertThat(j.get("together")).isEmpty());
        assertThat(untied.get("known").get("leavesOut").asText()).doesNotContain("secured");

        secure(margin, holdings);
        var history = history();
        var known = history.get("known");
        // Checking alone until day 9, then 200,000.00 - 149,500.00 = 50,500.00 more.
        for (int day : List.of(31, 30, 20, 10)) {
            assertThat(on(known, ago(day))).as("day " + day).isEqualByComparingTo("1000.00");
        }
        assertThat(on(known, ago(9))).isEqualByComparingTo("51500.00");
        assertThat(on(known, today)).isEqualByComparingTo("51500.00").isEqualByComparingTo(headline());
        assertThat(joined(known)).containsExactly("Everyday checking " + ago(40) + " 1000.00",
            "Holdings and Margin loan " + ago(9) + " 50500.00");
        assertThat(known.get("joined").get(1).get("accountId").asLong()).isEqualTo(holdings);
        assertThat(together(known.get("joined").get(1))).containsExactly("Holdings 200000.00", "Margin loan -149500.00");
        assertThat(known.get("leavesOut").asText()).isEqualTo("Before " + Dates.date(ago(9))
            + " this leaves out: Holdings and Margin loan (until " + Dates.date(ago(9)) + "). Nobody knows what an account"
            + " held before its first record, so it is counted from that day. A debt and what it is secured by are counted"
            + " together, once both are known. The jump there is not money made or lost.");
        assertThat(known.get("span").asText()).endsWith("Up $50,500.00 from first to last."
            + " Accounts whose records begin later added $50,500.00, and everything else changed nothing.");
        assertThat(known.get("neverIn")).isEmpty();
        assertThat(history.get("notes")).isEmpty();

        // Only that line knows of it. The others, and the debt by itself, are as they were.
        assertThat(history.get("netWorth")).isEqualTo(untied.get("netWorth"));
        assertThat(history.get("banks")).isEqualTo(untied.get("banks"));
        assertThat(accountLine(margin).get("startsOn").asText()).isEqualTo(ago(30).toString());

        var off = api.putJson("/api/v1/accounts/" + margin, Map.of("unsecured", true));
        assertThat(off.status()).as(off.body()).isEqualTo(200);
        assertThat(off.json().get("securedByAccountId").isNull()).isTrue();
        assertThat(history()).isEqualTo(untied);
    }

    @Test
    @DisplayName("something owned that is known before the debt on it waits for the debt, and the line starts later for it")
    void assetKnownFirst() {
        long holdings = account(personal, "Holdings", "brokerage");
        state(holdings, "200000.00", ago(50));
        state(holdings, "205000.00", ago(12));
        steadyChecking();
        long margin = account(personal, "Margin loan", "loan");
        state(margin, "-150000.00", ago(9));
        secure(margin, holdings);

        var known = history().get("known");
        // The holdings were known on day 50, and the line begins with checking on day 40.
        assertThat(known.get("startsOn").asText()).isEqualTo(ago(40).toString());
        assertThat(known.get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(40))
            + ", the first day any account is in this line, with Everyday checking.");
        assertThat(on(known, ago(50))).isNull();
        assertThat(on(known, ago(40))).isEqualByComparingTo("1000.00");
        assertThat(on(known, ago(10))).isEqualByComparingTo("1000.00");
        // 205,000.00 - 150,000.00 = 55,000.00 more.
        assertThat(on(known, ago(9))).isEqualByComparingTo("56000.00");
        assertThat(on(known, today)).isEqualByComparingTo(headline());
        assertThat(joined(known)).endsWith("Holdings and Margin loan " + ago(9) + " 55000.00");
    }

    @Test
    @DisplayName("two loans on one asset come in with it once, on the day the last of the three is known; an unlinked loan does not wait")
    void twoLoansOnOne() {
        steadyChecking();
        long holdings = account(personal, "Holdings", "brokerage");
        state(holdings, "200000.00", ago(30));
        long margin = account(personal, "Margin loan", "loan");
        state(margin, "-150000.00", ago(25));
        long second = account(personal, "Second loan", "loan");
        state(second, "-20000.00", ago(10));
        state(account(personal, "Car loan", "loan"), "-3000.00", ago(20));
        secure(second, holdings);
        secure(margin, holdings);

        var known = history().get("known");
        assertThat(on(known, ago(21))).isEqualByComparingTo("1000.00");
        // The car loan is tied to nothing: 1,000.00 - 3,000.00.
        assertThat(on(known, ago(20))).isEqualByComparingTo("-2000.00");
        assertThat(on(known, ago(11))).isEqualByComparingTo("-2000.00");
        // 200,000.00 - 150,000.00 - 20,000.00 = 30,000.00 more.
        assertThat(on(known, ago(10))).isEqualByComparingTo("28000.00");
        assertThat(on(known, today)).isEqualByComparingTo("28000.00").isEqualByComparingTo(headline());
        assertThat(joined(known)).containsExactly("Everyday checking " + ago(40) + " 1000.00",
            "Car loan " + ago(20) + " -3000.00", "Holdings, Margin loan and Second loan " + ago(10) + " 30000.00");
        assertThat(together(known.get("joined").get(2)))
            .containsExactly("Holdings 200000.00", "Margin loan -150000.00", "Second loan -20000.00");
    }

    @Test
    @DisplayName("with nothing on record for one of the two, the other is left out as well, and a note says why and by how much")
    void onlyOneOfThePairKnown() {
        long holdings = account(personal, "Holdings", "brokerage");
        long margin = account(personal, "Margin loan", "loan");
        state(margin, "-150000.00", ago(30));
        secure(margin, holdings);

        // Nothing else either: there is no line, and it is not for want of a record.
        var alone = history().get("known");
        assertThat(alone.get("points")).isEmpty();
        assertThat(alone.get("startReason").asText()).isEqualTo("No account can be counted here yet.");

        steadyChecking();
        var history = history();
        var known = history.get("known");
        assertThat(days(known)).allSatisfy(day -> assertThat(on(known, day)).isEqualByComparingTo("1000.00"));
        assertThat(known.get("neverIn")).extracting(JsonNode::asText).containsExactly("Margin loan");
        // Net worth itself counts the debt, as the headline does: 1,000.00 - 150,000.00.
        assertThat(on(history.get("netWorth"), today)).isEqualByComparingTo("-149000.00").isEqualByComparingTo(headline());
        assertThat(history.get("notes")).extracting(JsonNode::asText).containsExactly(
            "Holdings has nothing on record yet and is in neither line.",
            "What is known leaves out Margin loan altogether: a debt is counted there only together with what it is"
                + " secured by, and Holdings has nothing on record yet. So its last figure is $150,000.00 more than with"
                + " Margin loan in it. Give it a balance and all of them are counted.");

        state(holdings, "200000.00", ago(5));
        assertThat(on(history().get("known"), today)).isEqualByComparingTo("51000.00").isEqualByComparingTo(headline());

        // And the other way round: bonds with a loan nothing is known of.
        long bonds = account(personal, "Bonds", "brokerage");
        state(bonds, "9000.00", ago(8));
        secure(account(personal, "Bond loan", "loan"), bonds);
        history = history();
        assertThat(on(history.get("known"), today)).isEqualByComparingTo("51000.00");
        assertThat(history.get("notes")).extracting(JsonNode::asText).last().asString()
            .contains("leaves out Bonds altogether", "Bond loan has nothing on record yet", "$9,000.00 less than with Bonds in it");
    }

    @Test
    @DisplayName("only a debt is secured, by something owned in the same books, and a change that would break that is refused in words")
    void whatCanSecureWhat() {
        long books = api.postJson("/api/v1/entities", Map.of("name", "The shop", "kind", "business")).json().get("id").asLong();
        long house = account(personal, "House", "property");
        long mortgage = account(personal, "Mortgage", "loan");
        long other = account(personal, "Other loan", "loan");
        long shop = account(books, "Shop building", "property");

        assertThat(refused(mortgage, Map.of("securedByAccountId", mortgage))).isEqualTo("An account cannot be secured by itself.");
        assertThat(refused(mortgage, Map.of("securedByAccountId", other)))
            .isEqualTo("Other loan is a debt itself, so nothing can be secured by it.");
        assertThat(refused(mortgage, Map.of("securedByAccountId", shop))).contains("have to be in the same set of books");
        assertThat(refused(mortgage, Map.of("securedByAccountId", 999999))).contains("There is no such account");
        assertThat(refused(house, Map.of("securedByAccountId", mortgage))).contains("Only a loan or a card");
        assertThat(refused(mortgage, Map.of("securedByAccountId", house, "unsecured", true))).contains("not both");

        secure(mortgage, house);
        // A change to something else leaves it alone, and the list has it too.
        var renamed = api.putJson("/api/v1/accounts/" + mortgage, Map.of("name", "Home loan")).json();
        assertThat(renamed.get("securedByAccountId").asLong()).isEqualTo(house);
        for (var a : api.get("/api/v1/accounts").json()) {
            assertThat(a.get("securedByAccountId").isNull()).isEqualTo(a.get("id").asLong() != mortgage);
        }
        assertThat(refused(house, Map.of("accountType", "loan"))).contains("Home loan is secured by House");
        assertThat(refused(house, Map.of("ledgerEntityId", books))).contains("Take that off Home loan first");
        assertThat(refused(mortgage, Map.of("ledgerEntityId", books))).contains("same set of books");
        assertThat(refused(mortgage, Map.of("accountType", "savings"))).contains("Take House off it first.");
        assertThat(api.get("/api/v1/accounts/" + mortgage).json().get("accountType").asText()).isEqualTo("loan");

        // Turned into something else and untied in one go.
        var both = api.putJson("/api/v1/accounts/" + mortgage, Map.of("accountType", "savings", "unsecured", true));
        assertThat(both.status()).as(both.body()).isEqualTo(200);
        assertThat(both.json().get("securedByAccountId").isNull()).isTrue();
    }

    // ---------- the day an account opened ----------

    private void opened(long account, LocalDate day) {
        var r = api.putJson("/api/v1/accounts/" + account, Map.of("openedOn", day.toString()));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        assertThat(r.json().get("openedOn").asText()).isEqualTo(day.toString());
    }

    @Test
    @DisplayName("from the day it opened to its first record an account is nothing, and before it no line waits for it")
    void openedAndEmpty() {
        steadyChecking();
        // Opened on day 30, 300.00 on day 20 and 25.00 more on day 10. Its records start from nothing.
        long savings = account(personal, "Rainy day", "savings");
        row(savings, ago(20), "300.00", "credit", "First deposit", null);
        row(savings, ago(10), "25.00", "credit", "Second deposit", null);
        assertThat(history().get("banks").get("startsOn").asText()).isEqualTo(ago(20).toString());

        opened(savings, ago(30));
        var history = history();
        for (String line : List.of("banks", "netWorth", "known")) {
            var l = history.get(line);
            assertThat(l.get("startsOn").asText()).as(line).isEqualTo(ago(40).toString());
            assertThat(on(l, ago(31))).as(line).isEqualByComparingTo("1000.00");
            assertThat(on(l, ago(30))).as(line).isEqualByComparingTo("1000.00");
            assertThat(on(l, ago(21))).as(line).isEqualByComparingTo("1000.00");
            assertThat(on(l, ago(20))).as(line).isEqualByComparingTo("1300.00");
            assertThat(on(l, today)).as(line).isEqualByComparingTo("1325.00").isEqualByComparingTo(headline());
        }
        assertThat(history.get("netWorth").get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(40))
            + ", the first day every account open by then is known. Everyday checking starts last."
            + " Rainy day opened later, and is not missing before then.");

        var known = history.get("known");
        assertThat(known.get("leavesOut").isNull()).isTrue();
        assertThat(known.get("startReason").asText()).endsWith("the first day any account is known, and every account is"
            + " known from then on, or from the day it opened.");
        assertThat(known.get("span").asText()).endsWith("Up $325.00 from first to last. That has in it the first money put"
            + " into Rainy day, which is not money made.");
        assertThat(joined(known)).containsExactly("Everyday checking " + ago(40) + " 1000.00", "Rainy day " + ago(30) + " 0.00");
        var rainy = known.get("joined").get(1);
        assertThat(rainy.get("opened").asBoolean()).isTrue();
        assertThat(rainy.get("openedOn").asText()).isEqualTo(ago(30).toString());
        assertThat(rainy.get("firstMoney").get("asOf").asText()).isEqualTo(ago(20).toString());
        assertThat(new BigDecimal(rainy.get("firstMoney").get("amount").asText())).isEqualByComparingTo("300.00");
        assertThat(known.get("joined").get(0).get("opened").asBoolean()).isFalse();
        assertThat(history.get("notes")).isEmpty();

        var alone = accountLine(savings);
        assertThat(alone.get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(30))
            + ", the day it opened. The first money came in on " + Dates.date(ago(20)) + ".");
        assertThat(on(alone, ago(30))).isEqualByComparingTo("0.00");
        assertThat(on(alone, ago(20))).isEqualByComparingTo("300.00");

        // A statement of nothing is a record and not money, and changes none of it.
        state(savings, "0.00", ago(25));
        assertThat(history()).isEqualTo(history);
        // And it can be taken back.
        var off = api.putJson("/api/v1/accounts/" + savings, Map.of("openedNotKnown", true));
        assertThat(off.json().get("openedOn").isNull()).isTrue();
        assertThat(history().get("banks").get("startsOn").asText()).isEqualTo(ago(25).toString());
    }

    @Test
    @DisplayName("a line does not begin with years of nothing: an account that opened first is in it from the first record")
    void openedLongBefore() {
        steadyChecking();
        long savings = account(personal, "Rainy day", "savings");
        row(savings, ago(20), "300.00", "credit", "First deposit", null);
        opened(savings, ago(2000));

        var known = history().get("known");
        assertThat(known.get("startsOn").asText()).isEqualTo(ago(40).toString());
        assertThat(joined(known)).containsExactly("Everyday checking " + ago(40) + " 1000.00", "Rainy day " + ago(40) + " 0.00");
        assertThat(known.get("joined").get(1).get("openedOn").asText()).isEqualTo(ago(2000).toString());
        assertThat(on(known, ago(21))).isEqualByComparingTo("1000.00");
        assertThat(accountLine(savings).get("startsOn").asText()).isEqualTo(ago(2000).toString());
    }

    @Test
    @DisplayName("a first statement that opens with money says it held some before then, so those days stay unknown")
    void openedWithMoneyNobodyRecorded() {
        steadyChecking();
        long savings = account(personal, "Rainy day", "savings");
        // 250.00 at the start of the statement, 50.00 in on day 15, 300.00 at the end of it on day 10.
        row(savings, ago(15), "50.00", "credit", "Deposit", null);
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, opening_balance, closing_balance)
            VALUES (?, ?, ?, ?, 250.00, 300.00)
            """, user, savings, ago(20), ago(10));
        opened(savings, ago(30));

        var history = history();
        assertThat(history.get("banks").get("startsOn").asText()).isEqualTo(ago(15).toString());
        assertThat(on(history.get("banks"), ago(15))).isEqualByComparingTo("1300.00");
        var known = history.get("known");
        assertThat(on(known, ago(16))).isEqualByComparingTo("1000.00");
        assertThat(known.get("leavesOut").asText()).startsWith("Before " + Dates.date(ago(15)) + " this leaves out: Rainy day"
            + " (from " + Dates.date(ago(30)) + ", when it opened, until " + Dates.date(ago(15)) + ").");
        assertThat(known.get("joined").get(1).get("opened").asBoolean()).isFalse();
        assertThat(known.get("joined").get(1).get("openedOn").asText()).isEqualTo(ago(30).toString());
        String why = "Rainy day was said to have opened on " + Dates.date(ago(30)) + ", and the opening balance of $250.00 on"
            + " its first statement says it held money before then. So what it came to is not known before "
            + Dates.date(ago(15)) + ".";
        assertThat(history.get("notes")).extracting(JsonNode::asText).containsExactly(why);
        assertThat(accountLine(savings).get("startReason").asText()).endsWith(why);

        // The same without the opening balance on it: 300.00 less the 50.00 is still 250.00 from nowhere.
        jdbc.update("UPDATE statement SET opening_balance = NULL WHERE account_id = ?", savings);
        assertThat(history().get("notes").get(0).asText()).contains("its records, walked back to the first of them, leave $250.00.");
        assertThat(history().get("banks")).isEqualTo(history.get("banks"));
        // With the 250.00 on record it adds up, and nothing is left to say.
        row(savings, ago(18), "250.00", "credit", "First deposit", null);
        assertThat(history().get("notes")).isEmpty();
        assertThat(history().get("banks").get("startsOn").asText()).isEqualTo(ago(40).toString());
    }

    @Test
    @DisplayName("a first balance that is not zero is nothing before its day only when that is the day it opened")
    void openedAndFirstBalance() {
        steadyChecking();
        long loan = account(personal, "Car loan", "loan");
        state(loan, "-3000.00", ago(15));
        opened(loan, ago(15));
        assertThat(history().get("netWorth").get("startsOn").asText()).isEqualTo(ago(40).toString());
        assertThat(on(history().get("known"), ago(16))).isEqualByComparingTo("1000.00");
        assertThat(on(history().get("known"), ago(15))).isEqualByComparingTo("-2000.00");
        assertThat(history().get("notes")).isEmpty();

        // Opened earlier, it was owed on days nobody has a figure for.
        opened(loan, ago(25));
        assertThat(history().get("netWorth").get("startsOn").asText()).isEqualTo(ago(15).toString());
        assertThat(history().get("notes").get(0).asText()).isEqualTo("Car loan was said to have opened on "
            + Dates.date(ago(25)) + ", and its first record is already a balance of -$3,000.00. So what it came to is not known"
            + " before " + Dates.date(ago(15)) + ".");
        opened(loan, ago(15));

        // A plan with money going in and a value stated later: what it was worth between the two is not on record.
        long pension = account(personal, "Old pension", "retirement");
        row(pension, ago(12), "50.00", "credit", "Contribution", null);
        state(pension, "60.00", ago(7));
        opened(pension, ago(20));
        assertThat(history().get("netWorth").get("startsOn").asText()).isEqualTo(ago(7).toString());
        assertThat(history().get("known").get("leavesOut").asText()).contains("Old pension (from " + Dates.date(ago(20))
            + ", when it opened, until " + Dates.date(ago(7)) + ")");
        // Without the contribution on an earlier day, and with a value of nothing, it was nothing.
        long other = account(personal, "New plan", "retirement");
        state(other, "0.00", ago(5));
        opened(other, ago(20));
        assertThat(history().get("known").get("leavesOut").asText()).doesNotContain("New plan");
    }

    @Test
    @DisplayName("an account cannot have opened after something in it is on record, nor after today")
    void openedTooLate() {
        long savings = account(personal, "Rainy day", "savings");
        assertThat(refused(savings, Map.of("openedOn", today.plusDays(1).toString())))
            .isEqualTo("The day an account opened cannot be in the future.");
        assertThat(refused(savings, Map.of("openedOn", ago(5).toString(), "openedNotKnown", true))).contains("not both");
        // Nothing on record: any day will do, and there is still nothing to draw.
        opened(savings, ago(5));
        assertThat(accountLine(savings).get("startReason").asText()).isEqualTo("Nothing is on record for this account yet.");

        state(savings, "10.00", ago(9));
        String sentence = "Rainy day has something on record on " + Dates.date(ago(9))
            + ", so it cannot have opened after that. Give that day or an earlier one.";
        assertThat(refused(savings, Map.of("openedOn", ago(8).toString()))).isEqualTo(sentence);
        // Brought in after the day was said, an older record overrules it and says so.
        assertThat(history().get("notes").get(0).asText()).isEqualTo("Rainy day was said to have opened on "
            + Dates.date(ago(5)) + ", and it has a record from " + Dates.date(ago(9)) + ". So that day is not used.");
        opened(savings, ago(9));
        assertThat(history().get("notes")).isEmpty();
        // Something else changed leaves it alone, and the list has it.
        api.putJson("/api/v1/accounts/" + savings, Map.of("name", "Rainy days"));
        assertThat(api.get("/api/v1/accounts").json().get(0).get("openedOn").asText()).isEqualTo(ago(9).toString());

        // Each other kind of record stops it as well.
        long brokerage = account(personal, "Example brokerage", "brokerage");
        holding(brokerage, "FUNDA", ago(4), "5000.00");
        assertThat(refused(brokerage, Map.of("openedOn", ago(3).toString()))).contains("on record on " + Dates.date(ago(4)));
        jdbc.update("""
            INSERT INTO security_movement (user_id, account_id, trade_date, kind, quantity, cash, readable, description, dedupe_key)
            VALUES (?, ?, ?, 'cash', 0, 5, TRUE, 'made up', 'one')
            """, user, brokerage, ago(6));
        assertThat(refused(brokerage, Map.of("openedOn", ago(5).toString()))).contains("on record on " + Dates.date(ago(6)));
        row(brokerage, ago(7), "5.00", "credit", "Deposit", null);
        assertThat(refused(brokerage, Map.of("openedOn", ago(6).toString()))).contains("on record on " + Dates.date(ago(7)));
    }

    // ---------- property and what is owed on it, drawn ----------

    @Test
    @DisplayName("a loan stated month by month has a past, a house stated once has not, and their net starts when both are known")
    void apartHasAPast() {
        steadyChecking();
        long house = account(personal, "House", "property");
        state(house, "200000.00", ago(9));
        long mortgage = account(personal, "Mortgage", "loan");
        state(mortgage, "-151000.00", ago(200));
        state(mortgage, "-150500.00", ago(170));
        state(mortgage, "-150000.00", ago(30));
        secure(mortgage, house);

        var known = history().get("known");
        // The line itself is as it was.
        assertThat(known.get("startsOn").asText()).isEqualTo(ago(40).toString());
        assertThat(on(known, today)).isEqualByComparingTo("1000.00");
        assertThat(known.get("apart").get("sentence").asText()).isEqualTo("House and Mortgage are kept beside this line:"
            + " $50,000.00 between them today. House has one stated value, from " + Dates.date(ago(9)) + ", so it has no past"
            + " to draw. Mortgage is known from " + Dates.date(ago(200)) + ". With them, net worth today is $51,000.00.");
        var group = known.get("apart").get("groups").get(0);
        var houseLine = group.get("accounts").get(0);
        var loan = group.get("accounts").get(1);
        assertThat(houseLine.get("property").asBoolean()).isTrue();
        assertThat(houseLine.get("startsOn").asText()).isEqualTo(ago(9).toString());
        assertThat(houseLine.get("statedOn")).extracting(JsonNode::asText).containsExactly(ago(9).toString());
        assertThat(on(houseLine, ago(10))).isNull();
        assertThat(on(houseLine, ago(9))).isEqualByComparingTo("200000.00");
        assertThat(loan.get("property").asBoolean()).isFalse();
        assertThat(loan.get("startsOn").asText()).isEqualTo(ago(200).toString());
        assertThat(on(loan, ago(200))).isEqualByComparingTo("-151000.00");
        assertThat(on(loan, ago(170))).isEqualByComparingTo("-150500.00");
        assertThat(on(loan, ago(31))).isEqualByComparingTo("-150500.00");
        assertThat(on(loan, ago(30))).isEqualByComparingTo("-150000.00");
        // 200,000.00 - 150,000.00, from the day the later of the two is known.
        assertThat(group.get("netFrom").asText()).isEqualTo(ago(9).toString());
        assertThat(days(group).getFirst()).isEqualTo(ago(9));
        assertThat(on(group, ago(9))).isEqualByComparingTo("50000.00");
        assertThat(on(group, today)).isEqualByComparingTo("50000.00").isEqualByComparingTo(net(group));

        // A second value gives the house a past, in steps: each holds until the next.
        state(house, "180000.00", ago(100));
        var again = history().get("known").get("apart");
        assertThat(again.get("sentence").asText()).contains("House is known from " + Dates.date(ago(100)) + ".")
            .doesNotContain("no past");
        assertThat(on(again.get("groups").get(0), ago(10))).isEqualByComparingTo("30000.00");

        // Alone, there is nothing to take off it.
        api.putJson("/api/v1/accounts/" + mortgage, Map.of("unsecured", true));
        var alone = history().get("known").get("apart").get("groups").get(0);
        assertThat(alone.get("netFrom").isNull()).isTrue();
        assertThat(alone.get("points")).isEmpty();
    }

    // ---------- days when only a debt is known ----------

    private static String sentence(JsonNode known) {
        return known.get("debtOnly").get("sentence").asText();
    }

    @Test
    @DisplayName("a card known three years before anything owned is not net worth: the line starts later, and those days are apart")
    void onlyADebtAtFirst() {
        // 800.00 owed from day 1100, 500.00 from day 1000. A brokerage at 7,000.00 on day 50 and 7,500.00 on day 10.
        long card = account(personal, "Example card", "credit_card");
        state(card, "-800.00", ago(1100));
        row(card, ago(1000), "300.00", "credit", "Payment thank you", null);
        // A second debt in the same days: 200.00 from day 900.
        state(account(personal, "Student loan", "loan"), "-200.00", ago(900));
        long brokerage = account(personal, "Example brokerage", "brokerage");
        holding(brokerage, "FUNDA", ago(50), "7000.00");
        holding(brokerage, "FUNDA", ago(10), "7500.00");
        // Somebody else's money, known for longer than any of it, is not something owned here.
        long books = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json().get("id").asLong();
        state(account(books, "Savings for one", "savings"), "4200.00", ago(1200));

        var history = history();
        var known = history.get("known");
        assertThat(known.get("startsOn").asText()).isEqualTo(ago(50).toString());
        assertThat(days(known).getFirst()).isEqualTo(ago(50));
        // 7,000.00 - 500.00 - 200.00 = 6,300.00, and 500.00 more from day 10.
        assertThat(on(known, ago(50))).isEqualByComparingTo("6300.00");
        assertThat(on(known, today)).isEqualByComparingTo("6800.00").isEqualByComparingTo(headline());
        assertThat(known.get("span").asText()).startsWith(Dates.date(ago(50)) + " to ")
            .endsWith("Up $500.00 from first to last.");
        assertThat(known.get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(50))
            + ", the first day something you own is known, and every account is known from then on.");
        assertThat(known.get("leavesOut").isNull()).isTrue();
        assertThat(joined(known)).containsExactly("Example brokerage " + ago(50) + " 7000.00",
            "Example card " + ago(50) + " -500.00", "Student loan " + ago(50) + " -200.00");

        var owed = known.get("debtOnly");
        assertThat(owed.get("from").asText()).isEqualTo(ago(1100).toString());
        assertThat(owed.get("to").asText()).isEqualTo(ago(51).toString());
        assertThat(sentence(known)).isEqualTo("Before " + Dates.date(ago(50)) + " the only things on record are Example card"
            + " and Student loan, which are debts. That is not net worth, so the line starts when something you own is"
            + " first on record.");
        assertThat(StreamSupport.stream(owed.get("accounts").spliterator(), false)
            .map(a -> a.get("name").asText() + " " + a.get("asOf").asText())).containsExactly(
                "Example card " + ago(1100), "Student loan " + ago(900));
        assertThat(days(owed)).isSorted().doesNotHaveDuplicates();
        assertThat(days(owed).getFirst()).isEqualTo(ago(1100));
        assertThat(days(owed).getLast()).isEqualTo(ago(51));
        assertThat(on(owed, ago(1100))).isEqualByComparingTo("-800.00");
        assertThat(on(owed, ago(901))).isEqualByComparingTo("-500.00");
        assertThat(on(owed, ago(900))).isEqualByComparingTo("-700.00");
        assertThat(on(owed, ago(51))).isEqualByComparingTo("-700.00");

        // The line of every account is where it was, and so is the card by itself.
        assertThat(history.get("netWorth").get("startsOn").asText()).isEqualTo(ago(50).toString());
        assertThat(accountLine(card).get("startsOn").asText()).isEqualTo(ago(1100).toString());
    }

    @Test
    @DisplayName("a card and a checking account known from one day, or the checking first: nothing is apart")
    void aDebtWithSomethingOwned() {
        steadyChecking();
        long card = account(personal, "Example card", "credit_card");
        state(card, "-250.00", ago(40));
        var known = history().get("known");
        assertThat(known.get("debtOnly").isNull()).isTrue();
        assertThat(known.get("startsOn").asText()).isEqualTo(ago(40).toString());
        assertThat(on(known, ago(40))).isEqualByComparingTo("750.00");
        assertThat(known.get("startReason").asText()).contains("the first day any account is known");

        // One day earlier it is a debt alone for that day.
        state(card, "-260.00", ago(41));
        known = history().get("known");
        assertThat(known.get("startsOn").asText()).isEqualTo(ago(40).toString());
        assertThat(on(known, ago(40))).isEqualByComparingTo("750.00");
        assertThat(days(known.get("debtOnly"))).containsExactly(ago(41));
        assertThat(on(known.get("debtOnly"), ago(41))).isEqualByComparingTo("-260.00");
        assertThat(sentence(known)).isEqualTo("Before " + Dates.date(ago(40)) + " the only thing on record is Example card,"
            + " which is a debt. That is not net worth, so the line starts when something you own is first on record.");
    }

    @Test
    @DisplayName("with only debts on record there is no line of net worth at all, and what is owed is still given")
    void onlyDebtsEver() {
        state(account(personal, "Example card", "credit_card"), "-250.00", ago(40));
        long books = api.postJson("/api/v1/entities", Map.of("name", "Children", "kind", "held")).json().get("id").asLong();
        state(account(books, "Savings for one", "savings"), "4200.00", ago(50));

        var history = history();
        var known = history.get("known");
        assertThat(known.get("startsOn").isNull()).isTrue();
        assertThat(known.get("points")).isEmpty();
        assertThat(known.get("span").isNull()).isTrue();
        assertThat(known.get("joined")).isEmpty();
        assertThat(known.get("startReason").asText()).isEqualTo("Nothing you own is counted here yet, so there is no line.");
        assertThat(sentence(known)).isEqualTo("The only thing on record is Example card, which is a debt. That is not net"
            + " worth, so there is no line until something you own is on record.");
        assertThat(days(known.get("debtOnly")).getFirst()).isEqualTo(ago(40));
        assertThat(known.get("debtOnly").get("to").asText()).isEqualTo(today.toString());
        assertThat(on(known.get("debtOnly"), today)).isEqualByComparingTo("-250.00").isEqualByComparingTo(headline());
        // Nor is it called net worth in the line of every account. As a card it is still in the banks'.
        assertThat(history.get("netWorth").get("points")).isEmpty();
        assertThat(history.get("netWorth").get("startReason").asText())
            .isEqualTo("Only debts are on record, and that is not net worth.");
        assertThat(on(history.get("banks"), today)).isEqualByComparingTo("-250.00");
        assertThat(history.get("notes")).isEmpty();

        // A mortgage whose house has no value yet is on record as well, and beside the line.
        long mortgage = account(personal, "Mortgage", "loan");
        state(mortgage, "-1000.00", ago(60));
        long house = account(personal, "House", "property");
        secure(mortgage, house);
        known = history().get("known");
        assertThat(sentence(known)).startsWith("The only thing counted here is Example card, which is a debt.");
        assertThat(known.get("apart").get("sentence").asText()).endsWith("net worth today is -$1,250.00.");

        // With a value the house is owned and has a net worth, and it is still not in this line: 5,000.00 - 1,250.00.
        state(house, "5000.00", ago(20));
        history = history();
        assertThat(history.get("known").get("points")).isEmpty();
        assertThat(history.get("netWorth").get("startsOn").asText()).isEqualTo(ago(20).toString());
        assertThat(on(history.get("netWorth"), today)).isEqualByComparingTo("3750.00").isEqualByComparingTo(headline());
    }

    @Test
    @DisplayName("something that opened is owned from the day it opened, as nothing, and the debt before that day is apart")
    void onlyADebtUntilOneOpened() {
        state(account(personal, "Example card", "credit_card"), "-250.00", ago(40));
        long savings = account(personal, "Rainy day", "savings");
        row(savings, ago(10), "300.00", "credit", "First deposit", null);
        assertThat(history().get("known").get("startsOn").asText()).isEqualTo(ago(10).toString());

        opened(savings, ago(30));
        var history = history();
        for (String line : List.of("known", "netWorth")) {
            var l = history.get(line);
            assertThat(l.get("startsOn").asText()).as(line).isEqualTo(ago(30).toString());
            assertThat(on(l, ago(31))).as(line).isNull();
            assertThat(on(l, ago(30))).as(line).isEqualByComparingTo("-250.00");
            assertThat(on(l, ago(10))).as(line).isEqualByComparingTo("50.00");
        }
        var known = history.get("known");
        assertThat(sentence(known)).isEqualTo("Before " + Dates.date(ago(30)) + " the only thing on record is Example card,"
            + " which is a debt. That is not net worth, so the line starts on the day Rainy day opened.");
        assertThat(known.get("debtOnly").get("to").asText()).isEqualTo(ago(31).toString());
        assertThat(known.get("span").asText()).endsWith("Up $300.00 from first to last. That has in it the first money put"
            + " into Rainy day, which is not money made.");
        assertThat(history.get("netWorth").get("startReason").asText()).isEqualTo("Starts on " + Dates.date(ago(30))
            + ", the first day something you own had opened. Before it only debts are on record.");

        // Opened before the card was known, it was there with nothing in it all along.
        opened(savings, ago(400));
        known = history().get("known");
        assertThat(known.get("debtOnly").isNull()).isTrue();
        assertThat(known.get("startsOn").asText()).isEqualTo(ago(40).toString());
        assertThat(on(known, ago(40))).isEqualByComparingTo("-250.00");
    }

    @Test
    @DisplayName("something owned that waits for the debt on it is on record, so the sentence says counted and not on record")
    void onlyADebtWhileAPairWaits() {
        state(account(personal, "Example card", "credit_card"), "-250.00", ago(60));
        long holdings = account(personal, "Holdings", "brokerage");
        state(holdings, "9000.00", ago(50));
        long margin = account(personal, "Margin loan", "loan");
        state(margin, "-4000.00", ago(20));
        secure(margin, holdings);

        var known = history().get("known");
        // 9,000.00 - 4,000.00 - 250.00.
        assertThat(known.get("startsOn").asText()).isEqualTo(ago(20).toString());
        assertThat(on(known, ago(20))).isEqualByComparingTo("4750.00");
        assertThat(sentence(known)).isEqualTo("Before " + Dates.date(ago(20)) + " the only thing counted here is Example card,"
            + " which is a debt. That is not net worth, so the line starts when something you own is first counted here.");
        assertThat(on(known.get("debtOnly"), ago(21))).isEqualByComparingTo("-250.00");
    }
}

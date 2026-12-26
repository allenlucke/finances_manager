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
    @DisplayName("what is known goes back to the first account, and each one that joins says when and with how much")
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
        // Checking alone, 1,150.00. The card joins owing 550.00, which is not money lost.
        assertThat(on(known, ago(61))).isNull();
        assertThat(on(known, ago(60))).isEqualByComparingTo("1150.00");
        assertThat(on(known, ago(56))).isEqualByComparingTo("1150.00");
        assertThat(on(known, ago(55))).isEqualByComparingTo("600.00");
        // 990.00 - 600.00, then savings joins with 300.00, then the brokerage with 7,500.50.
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

        // 8,714.50 - 1,150.00 = 7,564.50, of which -550.00 + 300.00 + 7,500.50 = 7,250.50 joined.
        assertThat(known.get("span").asText()).endsWith("Up $7,564.50 from first to last."
            + " Accounts joining added $7,250.50, and everything else added $314.00.");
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
    @DisplayName("an account that joins between two month ends has a point the day before and the day itself")
    void joinsOnItsDay() {
        long checking = account(personal, "Everyday checking", "checking");
        row(checking, today.minusMonths(8).withDayOfMonth(10), "100.00", "credit", "Opening", null);
        LocalDate joins = today.minusMonths(5).withDayOfMonth(12);
        state(account(personal, "House", "property"), "2000.00", joins);

        var history = history();

        var known = history.get("known");
        assertThat(on(known, joins.minusDays(1))).isEqualByComparingTo("100.00");
        assertThat(on(known, joins)).isEqualByComparingTo("2100.00");
        // The day before is this line's alone; the others keep to starts, month ends and recent days.
        assertThat(days(history.get("banks"))).doesNotContain(joins.minusDays(1));
        assertThat(days(history.get("netWorth"))).contains(joins).doesNotContain(joins.minusDays(1));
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
        // Nothing joins later, so what is known leaves nothing out and is every account throughout.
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
        // The house alone on day 12, and the debt on it joins below zero: 209,010.00 - 150,000.00.
        assertThat(on(history.get("known"), ago(12))).isEqualByComparingTo("200000.00");
        assertThat(on(history.get("known"), ago(6))).isEqualByComparingTo("209010.00");
        assertThat(on(history.get("known"), ago(5))).isEqualByComparingTo("59010.00");
        assertThat(joined(history.get("known"))).contains("Mortgage " + ago(5) + " -150000.00")
            .noneMatch(j -> j.startsWith("Unused savings"));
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
}

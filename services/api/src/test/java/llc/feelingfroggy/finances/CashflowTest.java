package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.service.RecurringService;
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

/** The ledger's rhythm (M9, D-21): series found with their evidence, and net worth kept by day. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Cash flow, recurring charges and net worth history")
class CashflowTest extends PostgresIntegrationTest {

    /** Written out here, not borrowed from the code under test: "Dec 29, 2026". */
    private static final DateTimeFormatter SAID = DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.US);

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private Notifier notifier;
    @LocalServerPort private int port;

    private ApiClient api;
    private long checking;
    private final LocalDate today = LocalDate.now(ZoneId.of("America/Chicago"));

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        long entityId = api.get("/api/v1/entities").json().get(0).get("id").asLong();
        checking = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", entityId, "name", "Everyday checking",
            "accountType", "checking")).json().get("id").asLong();
    }

    private void debit(LocalDate on, String amount, String description) {
        var r = api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", on.toString(),
            "amount", amount, "direction", "debit", "description", description));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
    }

    @Test
    @DisplayName("the merchant key ignores digits, punctuation and store numbers")
    void merchantKey() {
        assertThat(RecurringService.merchantKey(null, "NETFLIX.COM 866-579-7172 CA")).isEqualTo("NETFLIX COM CA");
        assertThat(RecurringService.merchantKey(null, "AMAZON MKTPL*2K3J4 Amzn.com/bill")).isEqualTo("AMAZON MKTPL AMZN");
        assertThat(RecurringService.merchantKey("Spotify", "SPOTIFY USA 123")).isEqualTo("SPOTIFY");
        assertThat(RecurringService.merchantKey(null, "Point Of Sale Withdrawal KROGER #4521")).isEqualTo("KROGER");
        assertThat(RecurringService.merchantKey(null, "ACH Payment CITY POWER - 123")).isEqualTo("CITY POWER");
        assertThat(RecurringService.merchantKey(null, "Point Of Sale Withdrawal")).isEqualTo("POINT OF SALE");
        assertThat(RecurringService.cadenceOf(30)).isEqualTo("monthly");
        assertThat(RecurringService.cadenceOf(14)).isEqualTo("biweekly");
        assertThat(RecurringService.cadenceOf(45)).isNull();
    }

    @Test
    @DisplayName("a steady monthly charge is a series; one that stopped is missing; a spike and a double charge are anomalies")
    void seriesAndAnomalies() {
        // Netflix on the 15th for six months, the last one this month or last.
        LocalDate anchor = today.withDayOfMonth(15);
        if (anchor.isAfter(today)) {
            anchor = anchor.minusMonths(1);
        }
        for (int m = 5; m >= 0; m--) {
            debit(anchor.minusMonths(m), "15.49", "NETFLIX.COM 866-579-7172 CA");
        }
        // A gym charge last seen 45 days ago: one due date has passed without it.
        LocalDate gym = today.minusDays(45);
        for (int m = 4; m >= 0; m--) {
            debit(gym.minusMonths(m), "40.00", "PLANET FITNESS CLUB 0412");
        }
        // A magazine last charged 100 days ago: two due dates have passed. It stopped.
        LocalDate magazine = today.minusDays(100);
        for (int m = 4; m >= 0; m--) {
            debit(magazine.minusMonths(m), "9.00", "WEEKLY READER MAGAZINE");
        }
        // A shop that rings up the same price over and over: four same-price pairs in a week, and
        // that long ago a double charge at the bakery that nobody can dispute any more.
        for (int d = 12; d >= 8; d--) {
            debit(today.minusDays(d), "21.10", "TEE SHIRT STALL");
        }
        debit(today.minusDays(91), "8.00", "OLD BAKERY");
        debit(today.minusDays(90), "8.00", "OLD BAKERY");
        // Electric: five normal bills then a spike.
        LocalDate power = today.minusDays(6);
        for (int m = 5; m >= 1; m--) {
            debit(power.minusMonths(m), "120.00", "CITY POWER & LIGHT");
        }
        debit(power, "310.00", "CITY POWER & LIGHT");
        // A coffee charged again the next day for the same amount. (The same day would be refused by
        // the dedupe rule before it ever reached the ledger, which is the right first line of defence.)
        debit(today.minusDays(2), "6.25", "CORNER COFFEE 118");
        debit(today.minusDays(1), "6.25", "CORNER COFFEE 118");

        var report = api.get("/api/v1/cashflow?days=30").json();

        var byLabel = new java.util.HashMap<String, tools.jackson.databind.JsonNode>();
        report.get("series").forEach(s -> byLabel.put(s.get("label").asText(), s));
        var netflix = byLabel.get("NETFLIX.COM 866-579-7172 CA");
        assertThat(netflix).as(report.toString()).isNotNull();
        assertThat(netflix.get("cadence").asText()).isEqualTo("monthly");
        assertThat(new BigDecimal(netflix.get("typicalAmount").asText())).isEqualByComparingTo("15.49");
        assertThat(netflix.get("occurrences").asInt()).isEqualTo(6);
        assertThat(netflix.get("amountVaries").asBoolean()).isFalse();
        assertThat(netflix.get("nextExpected").asText()).isEqualTo(anchor.plusMonths(1).toString());
        assertThat(netflix.get("status").asText()).isIn("upcoming", "on track");

        var gymSeries = byLabel.get("PLANET FITNESS CLUB 0412");
        assertThat(gymSeries.get("status").asText()).isEqualTo("missing");
        assertThat(byLabel.get("WEEKLY READER MAGAZINE").get("status").asText()).isEqualTo("ended");

        var powerSeries = byLabel.get("CITY POWER & LIGHT");
        assertThat(powerSeries.get("amountVaries").asBoolean()).isTrue();
        assertThat(new BigDecimal(powerSeries.get("typicalAmount").asText())).isEqualByComparingTo("120.00");

        var anomalies = report.get("anomalies");
        assertThat(anomalies).extracting(a -> a.get("kind").asText()).contains("duplicate", "unusual_amount");
        assertThat(anomalies.toString()).contains("Possible duplicate: CORNER COFFEE 118 for $6.25 on "
            + today.minusDays(2).format(SAID) + " and again on " + today.minusDays(1).format(SAID));
        // How a payee always bills is not a mistake; an old double charge is still on this screen.
        assertThat(anomalies.toString()).doesNotContain("TEE SHIRT STALL");
        assertThat(anomalies.toString()).contains("Possible duplicate: OLD BAKERY for $8.00");
        // In a month: Netflix 15.49, power 120.00 at its usual amount. What is missing or stopped is in neither.
        assertThat(new BigDecimal(netflix.get("perMonth").asText())).isEqualByComparingTo("15.49");
        assertThat(new BigDecimal(powerSeries.get("perMonth").asText())).isEqualByComparingTo("120.00");
        assertThat(gymSeries.get("perMonth").isNull()).isTrue();
        assertThat(byLabel.get("WEEKLY READER MAGAZINE").get("perMonth").isNull()).isTrue();
        assertThat(anomalies.toString()).contains("CITY POWER & LIGHT was $310.00 on " + power.format(SAID)
            + ", usually about $120.00");

        // The forecast carries Netflix (and power) into the next 30 days; the missing gym is left out.
        var upcoming = report.get("upcoming");
        assertThat(upcoming.toString()).contains("NETFLIX");
        assertThat(upcoming.toString()).doesNotContain("PLANET FITNESS");
        assertThat(upcoming.toString()).doesNotContain("WEEKLY READER");
        assertThat(new BigDecimal(report.get("expectedOut").asText())).isGreaterThan(BigDecimal.ZERO);

        // The digest says the same things, and summarises the week ahead only when something is due in it.
        var digest = api.get("/api/v1/digest/preview").json().toString();
        assertThat(digest).contains("PLANET FITNESS CLUB 0412 ($40.00 monthly) has not appeared since "
            + LocalDate.parse(gymSeries.get("lastDate").asText()).format(SAID) + "; expected around "
            + LocalDate.parse(gymSeries.get("nextExpected").asText()).format(SAID));
        assertThat(digest).contains("Possible duplicate: CORNER COFFEE 118");
        // What needs a look is what can still be acted on: not a charge that stopped months ago,
        // not a three-month-old double charge, not a stall's ordinary week.
        assertThat(digest).doesNotContain("WEEKLY READER").doesNotContain("OLD BAKERY").doesNotContain("TEE SHIRT");
        boolean dueThisWeek = !api.get("/api/v1/cashflow?days=7").json().get("upcoming").isEmpty();
        assertThat(digest.contains("expected in the next 7 days")).isEqualTo(dueThisWeek);

        // Cash flow says it in the digest's own sentence, and only about the one that is missing. Hidden
        // from either, it is hidden in both, and is still missing.
        String gone = "PLANET FITNESS CLUB 0412 ($40.00 monthly) has not appeared since " + gym.format(SAID)
            + "; expected around " + gym.plusMonths(1).format(SAID);
        assertThat(gymSeries.get("missing").get("text").asText()).isEqualTo(gone);
        assertThat(gymSeries.get("missing").get("hidden").isNull()).isTrue();
        assertThat(netflix.get("missing").isNull()).isTrue();
        assertThat(byLabel.get("WEEKLY READER MAGAZINE").get("missing").isNull()).isTrue();
        String key = gymSeries.get("missing").get("key").asText();
        assertThat(api.putJson("/api/v1/digest/hidden", Map.of("key", key, "hidden", true, "note", "On hold")).status())
            .isLessThan(300);
        assertThat(api.get("/api/v1/digest/preview").json().toString()).doesNotContain(gone);
        var hidden = java.util.stream.StreamSupport.stream(
            api.get("/api/v1/cashflow?days=30").json().get("series").spliterator(), false)
            .filter(s -> s.get("key").equals(gymSeries.get("key"))).findFirst().orElseThrow();
        assertThat(hidden.get("status").asText()).isEqualTo("missing");
        assertThat(hidden.get("missing").get("hidden").get("note").asText()).isEqualTo("On hold");
        assertThat(api.putJson("/api/v1/digest/hidden", Map.of("key", key, "hidden", false)).status()).isLessThan(300);
        assertThat(api.get("/api/v1/digest/preview").json().toString()).contains(gone);

        // The person says the gym is not recurring: it leaves the series and the digest, and is listed as muted.
        var muted = api.putJson("/api/v1/cashflow/mute", Map.of("key", gymSeries.get("key").asText(),
            "label", "PLANET FITNESS CLUB 0412", "muted", true)).json();
        assertThat(muted.get("series").toString()).doesNotContain("PLANET FITNESS");
        assertThat(muted.get("muted").get(0).get("label").asText()).isEqualTo("PLANET FITNESS CLUB 0412");
        assertThat(api.get("/api/v1/digest/preview").json().toString()).doesNotContain("PLANET FITNESS");
        var unmuted = api.putJson("/api/v1/cashflow/mute", Map.of("key", gymSeries.get("key").asText(), "muted", false)).json();
        assertThat(unmuted.get("series").toString()).contains("PLANET FITNESS");
        assertThat(unmuted.get("muted")).isEmpty();
    }

    @Test
    @DisplayName("runway is the cash on hand against the monthly rate of what recurs, and the digest says when it is short")
    void runway() {
        LocalDate anchor = today.withDayOfMonth(15);
        if (anchor.isAfter(today)) {
            anchor = anchor.minusMonths(1);
        }
        for (int m = 5; m >= 0; m--) {
            debit(anchor.minusMonths(m), "15.49", "NETFLIX.COM 866-579-7172 CA");
        }
        LocalDate power = today.minusDays(6);
        for (int m = 5; m >= 0; m--) {
            debit(power.minusMonths(m), "120.00", "CITY POWER & LIGHT");
        }
        // No money in: no runway to speak of.
        assertThat(api.get("/api/v1/cashflow").json().get("runwayWeeks").isNull()).isTrue();

        // One deposit, leaving 84.56 on hand against 135.49 a month: under three weeks.
        var deposit = api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
            "amount", "897.50", "direction", "credit", "description", "Deposit"));
        assertThat(deposit.status()).as(deposit.body()).isEqualTo(201);

        var report = api.get("/api/v1/cashflow").json();
        assertThat(new BigDecimal(report.get("monthlyRecurringOut").asText())).isEqualByComparingTo("135.49");
        assertThat(new BigDecimal(report.get("liquidCash").asText())).isEqualByComparingTo("84.56");
        BigDecimal weeks = new BigDecimal(report.get("runwayWeeks").asText());
        assertThat(weeks).isBetween(new BigDecimal("2.5"), new BigDecimal("3.0"));
        var digest = api.get("/api/v1/digest/preview").json().toString();
        assertThat(digest).contains("Cash on hand ($84.56) covers about " + weeks.toPlainString()
            + " weeks of recurring charges at $135.49 a month");
    }

    @Test
    @DisplayName("each charge says what it comes to in a month, and the monthly rate is those added up")
    void perMonth() {
        // 10.00 a week is 520.00 a year, 43.33 a month. 5.00 every two weeks is 130.00 a year, 10.83 a month.
        for (int w = 5; w >= 0; w--) {
            debit(today.minusDays(3).minusWeeks(w), "10.00", "PIANO LESSONS");
            debit(today.minusDays(4).minusWeeks(2L * w), "5.00", "LAWN SERVICE");
        }
        // 100.00 a quarter is 33.33 a month.
        for (int q = 3; q >= 0; q--) {
            debit(today.minusDays(5).minusMonths(3L * q), "100.00", "WATER OFFICE");
        }
        var report = api.get("/api/v1/cashflow").json();
        var each = new java.util.HashMap<String, BigDecimal>();
        report.get("series").forEach(s -> each.put(s.get("label").asText(), new BigDecimal(s.get("perMonth").asText())));
        assertThat(each).as(report.toString()).hasSize(3)
            .containsEntry("PIANO LESSONS", new BigDecimal("43.33"))
            .containsEntry("LAWN SERVICE", new BigDecimal("10.83"))
            .containsEntry("WATER OFFICE", new BigDecimal("33.33"));
        assertThat(new BigDecimal(report.get("monthlyRecurringOut").asText())).isEqualByComparingTo("87.49");
    }

    @Test
    @DisplayName("the cash on hand is carried through the window day by day, and its lowest day is named")
    void forecast() {
        assertThat(api.get("/api/v1/cashflow?days=30").json().get("forecast")).isEmpty();
        assertThat(api.get("/api/v1/cashflow?days=30").json().get("lowest").isNull()).isTrue();

        // 60.00 out every week, next in four days; 50.00 in every week, next in six.
        for (int days : List.of(24, 17, 10, 3)) {
            debit(today.minusDays(days), "60.00", "CORNER GROCER");
        }
        for (int days : List.of(22, 15, 8, 1)) {
            var r = api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate",
                today.minusDays(days).toString(), "amount", "50.00", "direction", "credit", "description", "LESSONS PAID"));
            assertThat(r.status()).as(r.body()).isEqualTo(201);
        }
        assertThat(api.postJson("/api/v1/accounts/" + checking + "/balance",
            Map.of("balance", "100.00", "asOf", today.toString())).status()).isEqualTo(200);

        var report = api.get("/api/v1/cashflow?days=30").json();

        // 100.00 less 60.00 on day 4, 50.00 back on day 6, and ten lower each week after that.
        var worked = Map.of(0, "100.00", 3, "100.00", 4, "40.00", 5, "40.00", 6, "90.00", 11, "30.00",
            13, "80.00", 18, "20.00", 25, "10.00", 27, "60.00");
        assertThat(report.get("forecast")).hasSize(31);
        worked.forEach((day, amount) -> {
            var point = report.get("forecast").get(day);
            assertThat(point.get("date").asText()).isEqualTo(today.plusDays(day).toString());
            assertThat(new BigDecimal(point.get("amount").asText())).as("day " + day).isEqualByComparingTo(amount);
        });
        assertThat(report.get("lowest").get("date").asText()).isEqualTo(today.plusDays(25).toString());
        // The last day is the cash on hand and the two totals beside it: 100.00 + 200.00 - 240.00.
        assertThat(new BigDecimal(report.get("expectedIn").asText())).isEqualByComparingTo("200.00");
        assertThat(new BigDecimal(report.get("expectedOut").asText())).isEqualByComparingTo("240.00");
        assertThat(new BigDecimal(report.get("forecast").get(30).get("amount").asText())).isEqualByComparingTo("60.00");
        // At its lowest there is still 10.00, so nothing is short.
        assertThat(report.get("shortfall").isNull()).isTrue();
    }

    @Test
    @DisplayName("when the expected charges come to more than the cash on hand, it says so with every figure")
    void shortfall() {
        // 60.00 out every week, next in four days and then on days 11, 18 and 25. 100.00 on hand.
        for (int days : List.of(24, 17, 10, 3)) {
            debit(today.minusDays(days), "60.00", "CORNER GROCER");
        }
        assertThat(api.postJson("/api/v1/accounts/" + checking + "/balance",
            Map.of("balance", "100.00", "asOf", today.toString())).status()).isEqualTo(200);

        // 100.00 less four times 60.00 is 140.00 below nothing, on day 25.
        var report = api.get("/api/v1/cashflow?days=30").json();
        assertThat(new BigDecimal(report.get("lowest").get("amount").asText())).isEqualByComparingTo("-140.00");
        assertThat(report.get("shortfall").asText()).isEqualTo("By "
            + llc.feelingfroggy.finances.domain.Dates.date(today.plusDays(25))
            + " the expected charges come to $240.00, which is $140.00 more than the $100.00 of cash on hand.");

        // 20.00 in every week, on days 6, 13, 20 and 27: three of them by day 25, and the fourth is after it.
        for (int days : List.of(22, 15, 8, 1)) {
            assertThat(api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate",
                today.minusDays(days).toString(), "amount", "20.00", "direction", "credit", "description",
                "LESSONS PAID")).status()).isEqualTo(201);
        }
        assertThat(api.get("/api/v1/cashflow?days=30").json().get("shortfall").asText()).endsWith(
            " the expected charges come to $240.00, which is $80.00 more than the $100.00 of cash on hand"
                + " and the $60.00 expected in by then.");
    }

    @Test
    @DisplayName("no snapshot is taken while no account has anything behind its balance")
    void noSnapshotOfNothing() {
        // The account exists and nothing is known about it: its zero is not a net worth.
        api.postJson("/api/v1/reports/net-worth/snapshot", Map.of());
        assertThat(api.get("/api/v1/reports/net-worth/history").json()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM net_worth_snapshot", Integer.class)).isZero();

        // A stated balance is something known, even with no rows, and so is a stated balance of zero.
        var stated = api.postJson("/api/v1/accounts/" + checking + "/balance", Map.of("balance", "0.00"));
        assertThat(stated.status()).as(stated.body()).isEqualTo(200);
        api.postJson("/api/v1/reports/net-worth/snapshot", Map.of());
        assertThat(api.get("/api/v1/reports/net-worth/history").json()).hasSize(2);
    }

    @Test
    @DisplayName("a snapshot keeps today's net worth once, and history returns it")
    void netWorthHistory() {
        debit(today, "25.00", "Lunch");
        assertThat(api.get("/api/v1/reports/net-worth/history").json()).isEmpty();

        api.postJson("/api/v1/reports/net-worth/snapshot", Map.of());
        api.postJson("/api/v1/reports/net-worth/snapshot", Map.of());

        var history = api.get("/api/v1/reports/net-worth/history?days=30").json();
        // One combined row and one per set of books, for today, taken twice but kept once.
        assertThat(history).hasSize(2);
        var combined = history.get(0);
        assertThat(combined.get("ledgerEntityId").isNull()).isTrue();
        assertThat(combined.get("asOf").asText()).isEqualTo(today.toString());
        assertThat(new BigDecimal(combined.get("netWorth").asText())).isEqualByComparingTo("-25.00");
    }

    @Test
    @DisplayName("a recorded day can be forgotten, and a day never recorded says so")
    void forgetADay() {
        debit(today, "25.00", "Lunch");
        api.postJson("/api/v1/reports/net-worth/snapshot", Map.of());
        // A day taken before everything was loaded, as the housekeeping tick would have left it.
        jdbc.update("""
            INSERT INTO net_worth_snapshot (user_id, as_of, ledger_entity_id, net_worth, snapshot_accounts)
            SELECT user_id, as_of - 1, ledger_entity_id, -4000, 0 FROM net_worth_snapshot
            """);
        assertThat(api.get("/api/v1/reports/net-worth/history").json()).hasSize(4);

        var gone = api.delete("/api/v1/reports/net-worth/snapshot/" + today.minusDays(1));
        assertThat(gone.status()).as(gone.body()).isEqualTo(200);
        var left = api.get("/api/v1/reports/net-worth/history").json();
        assertThat(left).hasSize(2);
        assertThat(left.get(0).get("asOf").asText()).isEqualTo(today.toString());

        var never = api.delete("/api/v1/reports/net-worth/snapshot/" + today.minusDays(9));
        assertThat(never.status()).isEqualTo(404);
        assertThat(never.body()).contains("No net worth was recorded on");
    }

    /** A payment every two weeks, the last ten days ago: the next are due in 4, 18, 32, 46 and 60 days. */
    private void fortnightlyPay() {
        for (int n = 5; n >= 0; n--) {
            credit(today.minusDays(10 + 14L * n), "500.00");
        }
    }

    private void credit(LocalDate on, String amount) {
        var r = api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", on.toString(),
            "amount", amount, "direction", "credit", "description", "EXAMPLE STAFFING PAYROLL"));
        assertThat(r.status()).as(r.body()).isEqualTo(201);
    }

    private tools.jackson.databind.JsonNode report(int days) {
        return api.get("/api/v1/cashflow?days=" + days).json();
    }

    private static String dates(tools.jackson.databind.JsonNode report) {
        var found = new java.util.ArrayList<String>();
        report.get("upcoming").forEach(e -> found.add(e.get("date").asText()));
        return String.join(" ", found);
    }

    private static BigDecimal in(tools.jackson.databind.JsonNode report) {
        return new BigDecimal(report.get("expectedIn").asText());
    }

    private void ending(Map<String, Object> said) {
        var r = api.putJson("/api/v1/cashflow/ending", said);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("a series said to have two more is forecast twice, counts down as they come, and ends without being missing")
    void endingAfterSoMany() {
        fortnightlyPay();
        var usual = report(60);
        String key = usual.get("series").get(0).get("key").asText();
        // Five in sixty days: 5 x 500.
        assertThat(in(usual)).isEqualByComparingTo("2500.00");
        assertThat(usual.get("series").get(0).get("ending").isNull()).isTrue();

        ending(Map.of("key", key, "ending", true, "expectMore", 2, "saidBy", "assistant"));
        var two = report(60);
        assertThat(in(two)).isEqualByComparingTo("1000.00");
        assertThat(dates(two)).isEqualTo(today.plusDays(4) + " " + today.plusDays(18));
        var said = two.get("series").get(0).get("ending");
        assertThat(two.get("series").get(0).get("status").asText()).isEqualTo("upcoming");
        assertThat(said.get("left").asInt()).isEqualTo(2);
        assertThat(said.get("countedFrom").asText()).isEqualTo(today.minusDays(10).toString());
        assertThat(said.get("saidBy").asText()).isEqualTo("assistant");
        assertThat(said.get("saidAt").asText()).isNotBlank();

        // One comes, five days early. One is left, two weeks after it: 500.
        credit(today.minusDays(1), "500.00");
        var one = report(60);
        assertThat(one.get("series").get(0).get("ending").get("left").asInt()).isEqualTo(1);
        assertThat(in(one)).isEqualByComparingTo("500.00");
        assertThat(dates(one)).isEqualTo(today.plusDays(13).toString());

        // The other comes. Nothing more is expected, and that is not news.
        credit(today, "500.00");
        var done = report(60);
        assertThat(done.get("series").get(0).get("status").asText()).isEqualTo("ended as expected");
        assertThat(in(done)).isEqualByComparingTo("0.00");
        assertThat(done.get("upcoming")).isEmpty();
        assertThat(api.get("/api/v1/digest/preview").json().toString()).doesNotContain("has not appeared");

        // Taken back, it is forecast without a stop: due in 14, 28, 42 and 56 days, 4 x 500.
        ending(Map.of("key", key, "ending", false));
        assertThat(in(report(60))).isEqualByComparingTo("2000.00");
        assertThat(api.putJson("/api/v1/cashflow/ending", Map.of("key", key, "ending", false)).body())
            .contains("Nobody has said that one is ending.");
    }

    @Test
    @DisplayName("nothing after a day counts that day in; one that comes after its end is forecast as usual again")
    void endingAfterADay() {
        fortnightlyPay();
        String key = report(60).get("series").get(0).get("key").asText();

        ending(Map.of("key", key, "ending", true, "nothingAfter", today.plusDays(32).toString()));
        assertThat(in(report(60))).isEqualByComparingTo("1500.00");
        ending(Map.of("key", key, "ending", true, "nothingAfter", today.plusDays(31).toString()));
        assertThat(in(report(60))).isEqualByComparingTo("1000.00");
        ending(Map.of("key", key, "ending", true, "nothingAfter", today.toString()));
        assertThat(report(60).get("series").get(0).get("status").asText()).isEqualTo("ended as expected");

        // Said to be over, and it came again: the word no longer fits what is happening.
        ending(Map.of("key", key, "ending", true, "expectMore", 0));
        assertThat(in(report(60))).isEqualByComparingTo("0.00");
        credit(today, "500.00");
        var again = report(60);
        assertThat(again.get("series").get(0).get("ending").get("keptGoing").asBoolean()).isTrue();
        assertThat(again.get("series").get(0).get("status").asText()).isIn("upcoming", "on track");
        assertThat(in(again)).isEqualByComparingTo("2000.00");

        // What cannot be meant is refused with a sentence.
        var both = api.putJson("/api/v1/cashflow/ending", Map.of("key", key, "ending", true, "expectMore", 1,
            "nothingAfter", today.toString()));
        assertThat(both.status()).isEqualTo(422);
        assertThat(both.body()).contains("not both");
        assertThat(api.putJson("/api/v1/cashflow/ending", Map.of("key", key, "ending", true, "nothingAfter",
            today.minusDays(1).toString())).body()).contains("was last seen on " + today.format(SAID));
        assertThat(api.putJson("/api/v1/cashflow/ending", Map.of("key", "no such", "ending", true, "expectMore", 1)).body())
            .contains("not one of the recurring series");
    }

    @Test
    @DisplayName("the last one expected not coming is an end, and a miss with more still to come is news")
    void endingThatNeverCame() {
        // Last seen 45 days ago, so one due date has gone by and the next is still ahead.
        LocalDate gym = today.minusDays(45);
        for (int m = 4; m >= 0; m--) {
            debit(gym.minusMonths(m), "40.00", "PLANET FITNESS CLUB 0412");
        }
        String key = report(30).get("series").get(0).get("key").asText();
        assertThat(api.get("/api/v1/digest/preview").json().toString()).contains("has not appeared since");

        ending(Map.of("key", key, "ending", true, "expectMore", 1));
        assertThat(report(30).get("series").get(0).get("status").asText()).isEqualTo("ended as expected");
        assertThat(api.get("/api/v1/digest/preview").json().toString()).doesNotContain("PLANET FITNESS");

        ending(Map.of("key", key, "ending", true, "expectMore", 3));
        assertThat(report(30).get("series").get(0).get("status").asText()).isEqualTo("missing");
        assertThat(api.get("/api/v1/digest/preview").json().toString()).contains("has not appeared since");

        ending(Map.of("key", key, "ending", false));
        assertThat(report(30).get("series").get(0).get("status").asText()).isEqualTo("missing");
    }

    @Test
    @DisplayName("a line under Looks wrong can be hidden, stays marked there, and leaves the list")
    void hidingAnAnomaly() {
        debit(today.minusDays(2), "6.25", "CORNER COFFEE 118");
        debit(today.minusDays(1), "6.25", "CORNER COFFEE 118");
        // Too old for the needs-a-look list, and still under Looks wrong.
        debit(today.minusDays(91), "8.00", "OLD BAKERY");
        debit(today.minusDays(90), "8.00", "OLD BAKERY");
        for (var a : report(30).get("anomalies")) {
            assertThat(a.get("hidden").isNull()).isTrue();
            var r = api.putJson("/api/v1/digest/hidden", Map.of("key", a.get("key").asText(), "hidden", true,
                "note", "Two cups"));
            assertThat(r.status()).as(r.body()).isEqualTo(200);
        }

        var anomalies = report(30).get("anomalies");
        assertThat(anomalies).hasSize(2);
        assertThat(anomalies).allSatisfy(a -> {
            assertThat(a.get("hidden").get("note").asText()).isEqualTo("Two cups");
            assertThat(a.get("hidden").get("hiddenBy").asText()).isEqualTo("person");
        });
        assertThat(api.get("/api/v1/digest/preview").json().toString()).doesNotContain("Possible duplicate");
        assertThat(api.get("/api/v1/digest/hidden").json()).hasSize(1);
    }
}

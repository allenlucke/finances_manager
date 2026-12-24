package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.ZoneId;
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
}

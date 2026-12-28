package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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

/** Benefits written down (D-28): what is in effect, what it costs in a year, and no identifiers. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Benefits and insurance, as a record")
class BenefitTest extends PostgresIntegrationTest {

    private static final String PATH = "/api/v1/benefits";
    private static final String TOO_LONG_A_NUMBER = "That has 9 or more digits in a row, which looks like a member "
        + "or account number. Leave those out. Nothing was saved.";

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;
    private final LocalDate today = LocalDate.now(ZoneId.of("America/Chicago"));

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
    }

    /** A benefit that began a month ago, with some of it changed. */
    private Map<String, Object> plan(String kind, String name, Object... changes) {
        var body = new HashMap<String, Object>(Map.of("kind", kind, "name", name,
            "startsOn", today.minusMonths(1).toString(), "figures", List.of()));
        for (int i = 0; i < changes.length; i += 2) {
            body.put((String) changes[i], changes[i + 1]);
        }
        return body;
    }

    private JsonNode saved(Map<String, Object> body) {
        var r = api.postJson(PATH, body);
        assertThat(r.status()).as(r.body()).isEqualTo(201);
        return r.json();
    }

    private void refused(Map<String, Object> body, String why) {
        var r = api.postJson(PATH, body);
        assertThat(r.status()).as(r.body()).isEqualTo(422);
        assertThat(r.json().get("detail").asString()).isEqualTo(why);
    }

    private static List<String> names(JsonNode report) {
        var names = new ArrayList<String>();
        report.get("benefits").forEach(b -> names.add(b.get("name").asString()));
        return names;
    }

    private static BigDecimal money(JsonNode node, String field) {
        return new BigDecimal(node.get(field).asString());
    }

    @Test
    @DisplayName("a benefit comes back as it was written, and saving again replaces its figures whole")
    void createAndReplace() {
        var created = saved(plan("medical", "  Sample High Plan ", "provider", "Example Health", "covers", "Family",
            "costAmount", "100.10", "costPer", "paycheck", "notes", "  Cards come in January.\nCall first. ",
            "figures", List.of(Map.of("label", "Family deductible", "amount", "3000.00"),
                Map.of("label", "After the deductible", "text", "the plan pays 80%"),
                Map.of("label", "Out-of-pocket maximum", "amount", "7000", "text", "family"))));

        assertThat(created.get("name").asString()).isEqualTo("Sample High Plan");
        assertThat(created.get("notes").asString()).isEqualTo("Cards come in January.\nCall first.");
        assertThat(created.get("status").asString()).isEqualTo("current");
        assertThat(created.get("endsOn").isNull()).isTrue();
        assertThat(created.get("createdAt").asString()).isNotBlank();
        var figures = created.get("figures");
        assertThat(figures.size()).isEqualTo(3);
        assertThat(money(figures.get(0), "amount")).isEqualByComparingTo("3000");
        assertThat(figures.get(0).get("text").isNull()).isTrue();
        assertThat(figures.get(1).get("amount").isNull()).isTrue();
        assertThat(figures.get(1).get("text").asString()).isEqualTo("the plan pays 80%");
        assertThat(figures.get(2).get("text").asString()).isEqualTo("family");

        String one = PATH + "/" + created.get("id").asLong();
        var changed = api.putJson(one, plan("medical", "Sample High Plan",
            "figures", List.of(Map.of("label", "Single deductible", "amount", "1500"))));
        assertThat(changed.status()).as(changed.body()).isEqualTo(200);

        var listed = api.get(PATH).json().get("benefits").get(0);
        assertThat(listed).isEqualTo(changed.json());
        assertThat(listed.get("figures").size()).isEqualTo(1);
        assertThat(listed.get("figures").get(0).get("label").asString()).isEqualTo("Single deductible");
        // The whole record is replaced, so what was left out is gone.
        assertThat(listed.get("provider").isNull()).isTrue();
        assertThat(listed.get("yearlyCost").isNull()).isTrue();

        var noList = plan("medical", "Sample High Plan");
        noList.remove("figures");
        var kept = api.putJson(one, noList);
        assertThat(kept.status()).isEqualTo(422);
        assertThat(kept.json().get("detail").asString())
            .isEqualTo("Saving replaces every figure, so send the whole list, or an empty one for none.");
        assertThat(api.get(PATH).json().get("benefits").get(0).get("figures").size()).isEqualTo(1);

        assertThat(api.delete(one).status()).isEqualTo(204);
        assertThat(api.get(PATH).json().get("benefits").size()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM benefit_figure", Integer.class)).isZero();
        var gone = api.delete(one);
        assertThat(gone.status()).isEqualTo(404);
        assertThat(gone.json().get("detail").asString()).isEqualTo("There is no such benefit.");
    }

    @Test
    @DisplayName("one that ended is history, one that starts later is not in effect, and both are counted")
    void endedAndUpcoming() {
        saved(plan("other", "Now"));
        saved(plan("dental", "Last day today", "endsOn", today.toString()));
        saved(plan("medical", "Next year", "startsOn", today.plusDays(3).toString(), "costAmount", "50", "costPer", "month"));
        var old = saved(plan("vision", "Old", "costAmount", "10", "costPer", "year"));
        // Ending it is saving it again with its last day.
        api.putJson(PATH + "/" + old.get("id").asLong(), plan("vision", "Old", "costAmount", "10", "costPer", "year",
            "endsOn", today.minusDays(1).toString()));

        var now = api.get(PATH).json();
        // In the order of the kinds, not of when they were written.
        assertThat(names(now)).containsExactly("Last day today", "Now");
        assertThat(now.get("on").asString()).isEqualTo(today.toString());
        assertThat(now.get("upcoming").asInt()).isEqualTo(1);
        assertThat(now.get("ended").asInt()).isEqualTo(1);
        // Neither of the two in effect has a cost, which is not the same as costing nothing.
        assertThat(now.get("yearlyTotal").isNull()).isTrue();
        assertThat(now.get("withoutCost").asInt()).isEqualTo(2);

        var all = api.get(PATH + "?all=true").json();
        assertThat(names(all)).containsExactly("Next year", "Last day today", "Old", "Now");
        assertThat(all.get("benefits").get(0).get("status").asString()).isEqualTo("upcoming");
        assertThat(all.get("benefits").get(2).get("status").asString()).isEqualTo("ended");
        assertThat(all.get("yearlyTotal").isNull()).as("only what is in effect is in the total").isTrue();

        var later = api.get(PATH + "?on=" + today.plusDays(3)).json();
        assertThat(names(later)).containsExactly("Next year", "Now");
        assertThat(money(later, "yearlyTotal")).isEqualByComparingTo("600");
        assertThat(names(api.get(PATH + "?on=" + today.minusDays(1)).json()))
            .containsExactly("Last day today", "Old", "Now");
    }

    @Test
    @DisplayName("the yearly cost, worked by hand, at 24 paychecks and then at 26")
    void yearlyCost() {
        saved(plan("medical", "Medical", "costAmount", "100.10", "costPer", "paycheck"));
        saved(plan("dental", "Dental", "costAmount", "20.05", "costPer", "month"));
        saved(plan("life", "Life", "costAmount", "99.99", "costPer", "year"));
        saved(plan("disability", "Disability", "costAmount", "0", "costPer", "month"));
        saved(plan("retirement", "Match"));

        // 100.10 x 24 = 2,402.40. 20.05 x 12 = 240.60. 99.99 x 1. Nothing is a cost; no cost is not.
        var report = api.get(PATH).json();
        assertThat(report.get("paychecksPerYear").asInt()).isEqualTo(24);
        var rows = report.get("benefits");
        assertThat(money(rows.get(0), "yearlyCost")).isEqualByComparingTo("2402.40");
        assertThat(money(rows.get(1), "yearlyCost")).isEqualByComparingTo("240.60");
        assertThat(money(rows.get(2), "yearlyCost")).isEqualByComparingTo("99.99");
        assertThat(money(rows.get(3), "yearlyCost")).isEqualByComparingTo("0");
        assertThat(rows.get(4).get("yearlyCost").isNull()).isTrue();
        // 2,402.40 + 240.60 + 99.99 = 2,742.99
        assertThat(money(report, "yearlyTotal")).isEqualByComparingTo("2742.99");
        assertThat(report.get("withoutCost").asInt()).isEqualTo(1);

        assertThat(api.putJson(PATH + "/paychecks-per-year", Map.of("paychecksPerYear", 26)).status()).isEqualTo(204);
        // 100.10 x 26 = 2,602.60; with 240.60 and 99.99 that is 2,943.19.
        report = api.get(PATH).json();
        assertThat(report.get("paychecksPerYear").asInt()).isEqualTo(26);
        assertThat(money(report, "yearlyTotal")).isEqualByComparingTo("2943.19");

        var none = api.putJson(PATH + "/paychecks-per-year", Map.of("paychecksPerYear", 0));
        assertThat(none.status()).isEqualTo(422);
        assertThat(none.json().get("detail").asString()).isEqualTo("Paychecks in a year is a whole number from 1 to 53.");
    }

    @Test
    @DisplayName("nine digits in a row are refused wherever they are written, and nothing is saved")
    void noIdentifiers() {
        refused(plan("medical", "Plan", "notes", "Member 123456789"), TOO_LONG_A_NUMBER);
        refused(plan("medical", "Plan", "notes", "ID:A1234567890B"), TOO_LONG_A_NUMBER);
        refused(plan("medical", "Plan 123456789"), TOO_LONG_A_NUMBER);
        refused(plan("medical", "Plan", "provider", "Group 123456789"), TOO_LONG_A_NUMBER);
        refused(plan("medical", "Plan", "covers", "123456789"), TOO_LONG_A_NUMBER);
        refused(plan("medical", "Plan", "figures", List.of(Map.of("label", "Policy 123456789", "text", "x"))),
            TOO_LONG_A_NUMBER);
        refused(plan("medical", "Plan", "figures", List.of(Map.of("label", "Policy", "text", "123456789"))),
            TOO_LONG_A_NUMBER);
        refused(plan("medical", "Plan", "figures", List.of(Map.of("label", "Policy", "amount", "123456789"))),
            TOO_LONG_A_NUMBER);
        refused(plan("medical", "Plan", "costAmount", "1e999999999", "costPer", "year"), TOO_LONG_A_NUMBER);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM benefit", Integer.class)).isZero();

        // Eight digits, and dates, are ordinary.
        saved(plan("medical", "Plan", "notes", "Call 555-0100 by 2027-01-31. Form 12345678.",
            "figures", List.of(Map.of("label", "Life cover", "amount", "99999999.99"))));
    }

    @Test
    @DisplayName("what does not make sense is refused in a sentence")
    void refusals() {
        refused(plan("gym", "Plan"), "The kind of benefit is one of medical, dental, vision, hsa, fsa, life, "
            + "disability, retirement, equity, pay, other.");
        refused(plan("medical", "  "), "A benefit needs a name.");
        refused(plan("medical", "Plan", "startsOn", null), "A benefit needs the day it starts.");
        refused(plan("medical", "Plan", "endsOn", today.minusMonths(2).toString()),
            "A benefit cannot end before it starts.");
        String half = "A cost needs both an amount and whether it is per paycheck, month or year.";
        refused(plan("medical", "Plan", "costAmount", "5"), half);
        refused(plan("medical", "Plan", "costPer", "month"), half);
        refused(plan("medical", "Plan", "costAmount", "5", "costPer", "week"), "A cost is per paycheck, month or year.");
        refused(plan("medical", "Plan", "costAmount", "-5", "costPer", "month"), "An amount cannot be below zero.");
        refused(plan("medical", "Plan", "costAmount", "5.001", "costPer", "month"),
            "An amount takes at most two decimal places.");
        refused(plan("medical", "Plan", "figures", List.of(Map.of("label", "Deductible", "text", " "))),
            "\"Deductible\" needs an amount or some words.");
        refused(plan("medical", "Plan", "figures", List.of(Map.of("amount", "5"))), "Every figure needs a label.");
        refused(plan("medical", "Plan", "notes", "x".repeat(4001)), "The notes can be 4000 characters at most.");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM benefit", Integer.class)).isZero();
    }

    @Test
    @DisplayName("another person's benefits cannot be read, changed or removed")
    void anotherPersons() {
        saved(plan("dental", "Mine"));
        jdbc.execute("DROP INDEX ux_app_user_single");
        try {
            Long other = jdbc.queryForObject("""
                INSERT INTO app_user (email, display_name, password_hash)
                VALUES ('other@finances.invalid', 'Other', 'x') RETURNING id
                """, Long.class);
            long theirs = jdbc.queryForObject("""
                INSERT INTO benefit (user_id, kind, name, starts_on, cost_amount, cost_per)
                VALUES (?, 'medical', 'Theirs', '2020-01-01', 10, 'year') RETURNING id
                """, Long.class, other);
            jdbc.update("INSERT INTO benefit_figure (benefit_id, position, label, amount) VALUES (?, 0, 'Theirs', 1)", theirs);

            var report = api.get(PATH + "?all=true").json();
            assertThat(names(report)).containsExactly("Mine");
            assertThat(report.get("yearlyTotal").isNull()).isTrue();
            assertThat(api.putJson(PATH + "/" + theirs, plan("medical", "Taken")).status()).isEqualTo(404);
            assertThat(api.delete(PATH + "/" + theirs).status()).isEqualTo(404);
            assertThat(jdbc.queryForObject("SELECT name FROM benefit WHERE id = ?", String.class, theirs))
                .isEqualTo("Theirs");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM benefit_figure WHERE benefit_id = ?", Integer.class,
                theirs)).isEqualTo(1);

            var stranger = new ApiClient(port);
            stranger.primeCsrf();
            assertThat(stranger.get(PATH).status()).isEqualTo(401);
        } finally {
            jdbc.update("DELETE FROM app_user WHERE email = 'other@finances.invalid'");
            jdbc.execute("CREATE UNIQUE INDEX ux_app_user_single ON app_user ((true))");
        }
    }
}

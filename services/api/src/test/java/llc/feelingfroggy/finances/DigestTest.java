package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import llc.feelingfroggy.finances.service.HiddenFindings;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** The app speaks up (M8, D-20): the same list feeds the dashboard and the push, in sentences. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Reminders and the digest")
class DigestTest extends PostgresIntegrationTest {

    /** Written out here, not borrowed from the code under test: "Dec 29, 2026". */
    private static final DateTimeFormatter SAID = DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.US);

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private Notifier notifier;
    @LocalServerPort private int port;

    private ApiClient api;
    private long entityId;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        entityId = api.get("/api/v1/entities").json().get(0).get("id").asLong();
        when(notifier.configured()).thenReturn(true);
    }

    private long account(String name) {
        return api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", entityId, "name", name,
            "accountType", "checking")).json().get("id").asLong();
    }

    @Test
    @DisplayName("an empty ledger has nothing to say, and a quiet day sends nothing")
    void quiet() {
        assertThat(api.get("/api/v1/digest/preview").json()).isEmpty();

        var run = api.postJson("/api/v1/digest/send", Map.of()).json();

        // A manual send always goes out, even when all is quiet: the person asked.
        assertThat(run.get("items").asInt()).isZero();
        assertThat(run.get("sent").asBoolean()).isTrue();
        verify(notifier).send("Finances: all quiet", "All quiet: nothing needs a look.");
        assertThat(api.get("/api/v1/digest/runs").json()).hasSize(1);
    }

    @Test
    @DisplayName("reminders come due within their lead time, and completing one advances or retires it")
    void reminders() {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        var taxes = api.postJson("/api/v1/reminders", Map.of("title", "Estimated taxes", "dueOn",
            today.plusDays(2).toString(), "cadence", "quarterly", "leadDays", 5, "amount", "1200"));
        assertThat(taxes.status()).as(taxes.body()).isEqualTo(201);
        long taxesId = taxes.json().get("id").asLong();
        long later = api.postJson("/api/v1/reminders", Map.of("title", "Renew the LLC", "dueOn",
            today.plusDays(40).toString(), "leadDays", 7)).json().get("id").asLong();
        long overdue = api.postJson("/api/v1/reminders", Map.of("title", "Pay the card", "dueOn",
            today.minusDays(3).toString())).json().get("id").asLong();

        var items = api.get("/api/v1/digest/preview").json();

        assertThat(items).extracting(i -> i.get("text").asText()).containsExactly(
            "Pay the card: overdue by 3 days",
            "Estimated taxes ($1,200.00): due in 2 days (" + today.plusDays(2).format(SAID) + ")");
        assertThat(items.get(0).get("severity").asText()).isEqualTo("high");
        assertThat(items.get(1).get("link").asText()).isEqualTo("/dashboard");

        var done = api.postJson("/api/v1/reminders/" + taxesId + "/done", Map.of()).json();
        assertThat(done.get("dueOn").asText()).isEqualTo(today.plusDays(2).plusMonths(3).toString());
        assertThat(done.get("active").asBoolean()).isTrue();
        var retired = api.postJson("/api/v1/reminders/" + overdue + "/done", Map.of()).json();
        assertThat(retired.get("active").asBoolean()).isFalse();
        assertThat(api.get("/api/v1/digest/preview").json()).isEmpty();
        api.delete("/api/v1/reminders/" + later);
        assertThat(api.get("/api/v1/reminders").json()).hasSize(2);
    }

    @Test
    @DisplayName("a reminder put off is off the list until tomorrow, and is still due when it was due")
    void snoozed() {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        long card = api.postJson("/api/v1/reminders", Map.of("title", "Pay the card", "dueOn",
            today.minusDays(3).toString(), "cadence", "monthly")).json().get("id").asLong();
        assertThat(texts("/api/v1/digest/preview")).containsExactly("Pay the card: overdue by 3 days");

        var later = api.postJson("/api/v1/reminders/" + card + "/snooze", Map.of());

        assertThat(later.status()).as(later.body()).isEqualTo(200);
        assertThat(later.json().get("snoozedUntil").asText()).isEqualTo(today.plusDays(1).toString());
        assertThat(later.json().get("dueOn").asText()).isEqualTo(today.minusDays(3).toString());
        assertThat(texts("/api/v1/digest/preview")).isEmpty();
        assertThat(api.get("/api/v1/reminders").json()).hasSize(1);

        // The day it was put off to has come.
        jdbc.update("UPDATE reminder SET snoozed_until = ? WHERE id = ?", today, card);
        assertThat(texts("/api/v1/digest/preview")).containsExactly("Pay the card: overdue by 3 days");

        // Done ends the putting off, so its next date is not hidden by it.
        api.postJson("/api/v1/reminders/" + card + "/snooze", Map.of());
        var done = api.postJson("/api/v1/reminders/" + card + "/done", Map.of()).json();
        assertThat(done.get("snoozedUntil").isNull()).isTrue();
        assertThat(done.get("dueOn").asText()).isEqualTo(today.minusDays(3).plusMonths(1).toString());

        long once = api.postJson("/api/v1/reminders", Map.of("title", "Renew the permit", "dueOn", today.toString()))
            .json().get("id").asLong();
        api.postJson("/api/v1/reminders/" + once + "/done", Map.of());
        var refused = api.postJson("/api/v1/reminders/" + once + "/snooze", Map.of());
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.body()).contains("already done");
    }

    @Test
    @DisplayName("the list is worst first, and a statement the ledger is over says so with the sign before the dollar")
    void worstFirst() {
        long checking = account("Everyday checking");
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        // The statement fell by $150.00 and the empty ledger did not.
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, opening_balance, closing_balance)
            VALUES ((SELECT id FROM app_user LIMIT 1), ?, ?, ?, 250.0000, 100.0000)
            """, checking, today.minusDays(80), today.minusDays(50));
        long groceries = api.postJson("/api/v1/categories", Map.of("name", "Groceries", "kind", "expense"))
            .json().get("id").asLong();
        api.postJson("/api/v1/targets", Map.of("categoryId", groceries, "ledgerEntityId", entityId,
            "amount", "100", "cadence", "monthly", "effectiveFrom", today.withDayOfMonth(1).toString()));
        api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
            "amount", "160.00", "direction", "debit", "description", "Big shop", "categoryId", groceries));
        api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
            "amount", "12.00", "direction", "debit", "description", "Nobody sorted this"));

        var items = api.get("/api/v1/digest/preview").json();

        var texts = new java.util.ArrayList<String>();
        var ranks = new java.util.ArrayList<Integer>();
        items.forEach(i -> {
            texts.add(i.get("text").asText());
            ranks.add(java.util.List.of("high", "medium", "low").indexOf(i.get("severity").asText()));
        });
        assertThat(String.join(" | ", texts)).contains("by -$150.00").doesNotContain("$-");
        assertThat(ranks).hasSizeGreaterThanOrEqualTo(3).isSorted();
        assertThat(ranks).contains(0, 2);
    }

    @Test
    @DisplayName("what the ledger knows becomes sentences: a stale account, a mismatch, an over-target month")
    void ledgerItems() {
        long checking = account("Everyday checking");
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        // A statement from fifty days ago that the (empty) ledger cannot reproduce.
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, opening_balance, closing_balance)
            VALUES ((SELECT id FROM app_user LIMIT 1), ?, ?, ?, 100.0000, 250.0000)
            """, checking, today.minusDays(80), today.minusDays(50));
        long groceries = api.postJson("/api/v1/categories", Map.of("name", "Groceries", "kind", "expense"))
            .json().get("id").asLong();
        api.postJson("/api/v1/targets", Map.of("categoryId", groceries, "ledgerEntityId", entityId,
            "amount", "100", "cadence", "monthly", "effectiveFrom", today.withDayOfMonth(1).toString()));
        api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
            "amount", "160.00", "direction", "debit", "description", "Big shop", "categoryId", groceries));

        var items = api.get("/api/v1/digest/preview").json();

        assertThat(items).extracting(i -> i.get("text").asText()).containsExactly(
            "Everyday checking: the statement ending " + today.minusDays(50).format(SAID) + " disagrees with the ledger by $150.00",
            "Groceries is $60.00 over its $100.00 target this month",
            "Everyday checking: nothing imported since " + today.minusDays(50).format(SAID) + " (50 days)");
        assertThat(items).extracting(i -> i.get("link").asText()).containsExactly("/dashboard", "/budget", "/import");

        // The push says the same things, and the run remembers them.
        var run = api.postJson("/api/v1/digest/send", Map.of()).json();
        var message = ArgumentCaptor.forClass(String.class);
        verify(notifier).send(org.mockito.ArgumentMatchers.eq("Finances brief"), message.capture());
        assertThat(message.getValue()).startsWith("Needs a look:\n").contains("• Groceries is $60.00 over");
        assertThat(run.get("body").asText()).isEqualTo(message.getValue());

        // A file brought in today with nothing new in it still means the account was looked at.
        jdbc.update("""
            INSERT INTO import_batch (user_id, account_id, source_format, status, completed_at)
            VALUES ((SELECT id FROM app_user LIMIT 1), ?, 'qfx', 'applied', now())
            """, checking);
        assertThat(api.get("/api/v1/digest/preview").json().toString()).doesNotContain("nothing imported since");
        jdbc.update("DELETE FROM import_batch WHERE account_id = ?", checking);
        assertThat(api.get("/api/v1/digest/preview").json().toString()).contains("nothing imported since");

        // A longer patience makes the stale item go away; the mismatch does not care.
        api.putJson("/api/v1/digest/settings", Map.of("staleAfterDays", 90));
        assertThat(api.get("/api/v1/digest/preview").json()).hasSize(2);
        assertThat(api.get("/api/v1/digest/settings").json().get("staleAfterDays").asInt()).isEqualTo(90);

        // Whether a push has anywhere to go is said with the settings, so no screen offers to
        // send to a phone nobody connected.
        assertThat(api.get("/api/v1/digest/settings").json().get("notifierConfigured").asBoolean()).isTrue();
        when(notifier.configured()).thenReturn(false);
        assertThat(api.get("/api/v1/digest/settings").json().get("notifierConfigured").asBoolean()).isFalse();
        assertThat(api.putJson("/api/v1/digest/settings", Map.of("staleAfterDays", 90)).json()
            .get("notifierConfigured").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("rows waiting for a category are counted, and point at the review queue")
    void reviewQueueIsAnItem() {
        long checking = account("Everyday checking");
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
            "amount", "12.00", "direction", "debit", "description", "Mystery one"));
        api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
            "amount", "13.00", "direction", "debit", "description", "Mystery two"));

        var items = api.get("/api/v1/digest/preview").json();

        assertThat(items).extracting(i -> i.get("text").asText()).contains("2 transactions need a category");
        var item = items.get(items.size() - 1);
        assertThat(item.get("link").asText()).isEqualTo("/import");
        assertThat(item.get("severity").asText()).isEqualTo("low");
    }

    @Test
    @DisplayName("with no channel, the run says so instead of pretending, and not as a failure")
    void noChannel() {
        when(notifier.configured()).thenReturn(false);
        api.postJson("/api/v1/reminders", Map.of("title", "Now", "dueOn", LocalDate.now().toString()));

        var run = api.postJson("/api/v1/digest/send", Map.of()).json();

        assertThat(run.get("sent").asBoolean()).isFalse();
        assertThat(run.get("noChannel").asBoolean()).isTrue();
        // It is kept in the app, which is no failure.
        assertThat(run.get("deliveryError").isNull()).isTrue();
        verify(notifier, never()).send(anyString(), anyString());
    }

    private java.util.List<String> texts(String path) {
        var found = new java.util.ArrayList<String>();
        api.get(path).json().forEach(i -> found.add(i.get("text").asText()));
        return found;
    }

    private String keyOf(String kind) {
        for (var i : api.get("/api/v1/digest/preview").json()) {
            if (kind.equals(i.get("kind").asText())) {
                return i.get("key").asText();
            }
        }
        throw new AssertionError("Nothing of kind " + kind);
    }

    private void hide(String key, String note, String by) {
        var r = api.putJson("/api/v1/digest/hidden", Map.of("key", key, "hidden", true, "note", note, "by", by));
        assertThat(r.status()).as(r.body()).isEqualTo(200);
    }

    @Test
    @DisplayName("a yearly target is news when the year is over it, never for one big month")
    void yearlyTarget() {
        long checking = account("Everyday checking");
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        long equipment = api.postJson("/api/v1/categories", Map.of("name", "Computer equipment", "kind", "expense"))
            .json().get("id").asLong();
        api.postJson("/api/v1/targets", Map.of("categoryId", equipment, "ledgerEntityId", entityId,
            "amount", "1200", "cadence", "yearly", "effectiveFrom", today.withDayOfMonth(1).toString()));
        java.util.function.BiConsumer<String, String> spend = (amount, what) -> assertThat(
            api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
                "amount", amount, "direction", "debit", "description", what, "categoryId", equipment)).status())
            .isEqualTo(201);

        // Nine times a twelfth of it, in one day.
        spend.accept("900.00", "Laptop");
        assertThat(texts("/api/v1/digest/preview")).isEmpty();
        spend.accept("360.00", "Monitor");
        assertThat(texts("/api/v1/digest/preview"))
            .containsExactly("Computer equipment is $60.00 over its $1,200.00 target for the year");
    }

    @Test
    @DisplayName("a target that builds up is news only when what it carried in is spent as well")
    void aFund() {
        long checking = account("Everyday checking");
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        long vehicles = api.postJson("/api/v1/categories", Map.of("name", "Vehicles", "kind", "expense"))
            .json().get("id").asLong();
        api.postJson("/api/v1/targets", Map.of("categoryId", vehicles, "ledgerEntityId", entityId, "amount", "1000",
            "cadence", "yearly", "carriesForward", true, "effectiveFrom", today.withDayOfYear(1).minusYears(1).toString()));
        java.util.function.BiConsumer<String, String> spend = (amount, what) -> assertThat(
            api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
                "amount", amount, "direction", "debit", "description", what, "categoryId", vehicles)).status())
            .isEqualTo(201);

        // 1,900 of this year's 1,000 and last year's 1,000.
        spend.accept("1900.00", "Used car");
        assertThat(texts("/api/v1/digest/preview")).isEmpty();
        spend.accept("150.00", "Title and plates");
        assertThat(texts("/api/v1/digest/preview"))
            .containsExactly("Vehicles, which builds up from year to year, is overdrawn by $50.00");
    }

    @Test
    @DisplayName("a hidden item leaves the list and the push, and comes back when it is materially worse")
    void hiding() {
        long checking = account("Everyday checking");
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        long groceries = api.postJson("/api/v1/categories", Map.of("name", "Groceries", "kind", "expense"))
            .json().get("id").asLong();
        api.postJson("/api/v1/targets", Map.of("categoryId", groceries, "ledgerEntityId", entityId,
            "amount", "100", "cadence", "monthly", "effectiveFrom", today.withDayOfMonth(1).toString()));
        java.util.function.BiConsumer<String, String> spend = (amount, what) -> assertThat(
            api.postJson("/api/v1/transactions", Map.of("accountId", checking, "transactionDate", today.toString(),
                "amount", amount, "direction", "debit", "description", what, "categoryId", groceries)).status())
            .isEqualTo(201);
        spend.accept("160.00", "Big shop");
        api.postJson("/api/v1/reminders", Map.of("title", "Renew the permit", "dueOn", today.toString()));
        assertThat(texts("/api/v1/digest/preview")).containsExactlyInAnyOrder("Renew the permit: due today",
            "Groceries is $60.00 over its $100.00 target this month");

        hide(keyOf("budget"), "  Guests all week ", "person");

        assertThat(texts("/api/v1/digest/preview")).containsExactly("Renew the permit: due today");
        var hidden = api.get("/api/v1/digest/hidden").json();
        assertThat(hidden).hasSize(1);
        assertThat(hidden.get(0).get("note").asText()).isEqualTo("Guests all week");
        assertThat(hidden.get(0).get("hiddenBy").asText()).isEqualTo("person");
        assertThat(hidden.get(0).get("hiddenAt").asText()).isNotBlank();
        // The push reads the same list.
        var run = api.postJson("/api/v1/digest/send", Map.of()).json();
        assertThat(run.get("items").asInt()).isEqualTo(1);
        assertThat(run.get("body").asText()).doesNotContain("Groceries");

        // Hidden at $60 over. A quarter of the target is $25, so $80 is the same finding and $90 is not.
        spend.accept("20.00", "Milk");
        assertThat(texts("/api/v1/digest/preview")).hasSize(1);
        assertThat(texts("/api/v1/digest/hidden"))
            .containsExactly("Groceries is $80.00 over its $100.00 target this month");
        spend.accept("10.00", "Bread");
        assertThat(texts("/api/v1/digest/preview")).contains("Groceries is $90.00 over its $100.00 target this month");
        assertThat(texts("/api/v1/digest/hidden")).isEmpty();

        // Hidden again by the assistant, then brought back. Neither answer is erased.
        String key = keyOf("budget");
        hide(key, "", "assistant");
        assertThat(texts("/api/v1/digest/preview")).hasSize(1);
        assertThat(api.putJson("/api/v1/digest/hidden", Map.of("key", key, "hidden", false)).json()).isEmpty();
        assertThat(texts("/api/v1/digest/preview")).hasSize(2);
        assertThat(jdbc.queryForList("SELECT hidden_by || ' then ' || ended_by FROM hidden_finding ORDER BY id", String.class))
            .containsExactly("person then assistant", "assistant then person");

        // A reminder hidden for today is not hidden for the day it is moved to.
        hide(keyOf("reminder"), "", "person");
        assertThat(texts("/api/v1/digest/preview")).hasSize(1);
        jdbc.update("UPDATE reminder SET due_on = due_on + 1");
        assertThat(texts("/api/v1/digest/preview")).contains("Renew the permit: due tomorrow");

        var gone = api.putJson("/api/v1/digest/hidden", Map.of("key", "budget:0:0", "hidden", true));
        assertThat(gone.status()).isEqualTo(422);
        assertThat(gone.body()).contains("no longer on the list");
        assertThat(api.putJson("/api/v1/digest/hidden", Map.of("key", "budget:0:0", "hidden", false)).body())
            .contains("That is not hidden.");
        assertThat(api.putJson("/api/v1/digest/hidden", Map.of("key", key, "hidden", true, "note", "x".repeat(301))).body())
            .contains("at most 300 characters");
    }

    @Test
    @DisplayName("a mismatch comes back at any other amount, and a stale account when it has been quiet since a newer import")
    void hidingStatements() {
        long checking = account("Everyday checking");
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        jdbc.update("""
            INSERT INTO statement (user_id, account_id, period_start, period_end, opening_balance, closing_balance)
            VALUES ((SELECT id FROM app_user LIMIT 1), ?, ?, ?, 100.0000, 250.0000)
            """, checking, today.minusDays(80), today.minusDays(50));
        hide(keyOf("stale"), "Closed", "person");
        hide(keyOf("reconciliation"), "", "person");
        assertThat(texts("/api/v1/digest/preview")).isEmpty();

        assertThat(texts("/api/v1/digest/hidden")).hasSize(2);
        jdbc.update("UPDATE statement SET closing_balance = 249.99");
        assertThat(texts("/api/v1/digest/preview")).containsExactly("Everyday checking: the statement ending "
            + today.minusDays(50).format(SAID) + " disagrees with the ledger by $149.99");

        // Something was brought in since, and it has gone quiet again: that is a new silence.
        jdbc.update("""
            INSERT INTO import_batch (user_id, account_id, source_format, status, completed_at)
            VALUES ((SELECT id FROM app_user LIMIT 1), ?, 'qfx', 'applied', now() - INTERVAL '40 days')
            """, checking);
        assertThat(texts("/api/v1/digest/preview")).hasSize(2);
    }

    @Test
    @DisplayName("the same waiting rows stay hidden, and a newer one brings the line back")
    void hidingTheReviewQueue() {
        long checking = account("Everyday checking");
        LocalDate today = LocalDate.now(java.time.ZoneId.of("America/Chicago"));
        java.util.function.Consumer<String> waiting = what -> api.postJson("/api/v1/transactions", Map.of("accountId",
            checking, "transactionDate", today.toString(), "amount", "12.00", "direction", "debit", "description", what));
        waiting.accept("Mystery one");
        waiting.accept("Mystery two");
        hide(keyOf("review"), "", "person");
        assertThat(texts("/api/v1/digest/preview")).isEmpty();

        jdbc.update("UPDATE transaction SET deleted_at = now() WHERE description = 'Mystery one'");
        assertThat(texts("/api/v1/digest/preview")).isEmpty();
        assertThat(texts("/api/v1/digest/hidden")).containsExactly("1 transaction needs a category");

        waiting.accept("Mystery three");
        assertThat(texts("/api/v1/digest/preview")).containsExactly("2 transactions need a category");
    }

    @Test
    @DisplayName("a company that is a large part of the investments is one item, and hidden it comes back only when it has grown")
    void concentration() {
        Long user = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        LocalDate file = LocalDate.now(java.time.ZoneId.of("America/Chicago")).minusDays(3);
        long brokerage = api.postJson("/api/v1/accounts", Map.of("ledgerEntityId", entityId, "name", "Example brokerage",
            "accountType", "brokerage")).json().get("id").asLong();
        for (var said : Map.of("NVDA", "equity", "VTI", "etf").entrySet()) {
            Long id = jdbc.queryForObject("""
                INSERT INTO security (user_id, symbol, security_type, type_said_by, type_said_at)
                VALUES (?, ?, ?, 'person', now()) RETURNING id""", Long.class, user, said.getKey(), said.getValue());
            jdbc.update("""
                INSERT INTO holding (user_id, account_id, security_id, as_of, market_value) VALUES (?, ?, ?, ?, 0)
                """, user, brokerage, id, file);
        }
        // Out of 10,000.00 every time, so the share is the value with two places moved.
        java.util.function.Consumer<String> company = value -> {
            jdbc.update("UPDATE holding SET market_value = ?::numeric WHERE security_id = (SELECT id FROM security WHERE symbol = 'NVDA')", value);
            jdbc.update("UPDATE holding SET market_value = 10000 - ?::numeric WHERE security_id = (SELECT id FROM security WHERE symbol = 'VTI')", value);
        };
        java.util.function.BiFunction<String, String, String> says = (share, value) -> "NVDA is " + share
            + "% of the household's investments: $" + value + " of $10,000.00, by the positions files of " + file.format(SAID) + ".";

        // The fund is the other nine tenths, and is no company.
        company.accept("1000.00");
        assertThat(texts("/api/v1/digest/preview")).isEmpty();
        company.accept("1500.00");
        var item = api.get("/api/v1/digest/preview").json().get(0);
        assertThat(item.get("text").asText()).isEqualTo(says.apply("15.0", "1,500.00"));
        assertThat(item.get("kind").asText()).isEqualTo("concentration");
        assertThat(item.get("severity").asText()).isEqualTo("low");
        assertThat(item.get("link").asText()).isEqualTo("/investments");
        assertThat(item.get("key").asText()).isEqualTo("concentration:"
            + jdbc.queryForObject("SELECT id FROM security WHERE symbol = 'NVDA'", Long.class));

        // Two points more is the same finding, and a newer file is not news. A tenth past that is.
        hide(keyOf("concentration"), "", "person");
        assertThat(texts("/api/v1/digest/preview")).isEmpty();
        company.accept("1700.00");
        jdbc.update("UPDATE holding SET as_of = as_of + 1");
        assertThat(texts("/api/v1/digest/preview")).isEmpty();
        assertThat(texts("/api/v1/digest/hidden")).hasSize(1);
        jdbc.update("UPDATE holding SET as_of = as_of - 1");
        company.accept("1710.00");
        assertThat(texts("/api/v1/digest/preview")).containsExactly(says.apply("17.1", "1,710.00"));

        // Past a quarter it is medium, and back at once, though it grew by less than two points.
        company.accept("2500.00");
        assertThat(api.get("/api/v1/digest/preview").json().get(0).get("severity").asText()).isEqualTo("low");
        hide(keyOf("concentration"), "", "person");
        assertThat(texts("/api/v1/digest/preview")).isEmpty();
        company.accept("2510.00");
        var back = api.get("/api/v1/digest/preview").json().get(0);
        assertThat(back.get("severity").asText()).isEqualTo("medium");
        assertThat(back.get("text").asText()).isEqualTo(says.apply("25.1", "2,510.00"));
    }

    @Test
    @DisplayName("what counts as the same finding: no new fact, no higher severity, no more than its slack")
    void sameFinding() {
        var seen = new HiddenFindings.Hiding("k", "", "medium", java.util.Set.of("a", "b"), new BigDecimal("10"),
            null, "person", java.time.Instant.EPOCH);
        java.util.function.Function<HiddenFindings.Finding, Boolean> covers = f -> HiddenFindings.covers(seen, f);
        BigDecimal ten = BigDecimal.TEN;
        BigDecimal two = new BigDecimal("2");

        assertThat(covers.apply(new HiddenFindings.Finding("k", "medium", java.util.Set.of("a", "b"), ten, two))).isTrue();
        assertThat(covers.apply(new HiddenFindings.Finding("k", "low", java.util.Set.of("a"), two, two))).isTrue();
        assertThat(covers.apply(new HiddenFindings.Finding("k", "medium", java.util.Set.of("a"), new BigDecimal("12"), two))).isTrue();
        assertThat(covers.apply(new HiddenFindings.Finding("k", "medium", java.util.Set.of("a"), new BigDecimal("12.01"), two))).isFalse();
        assertThat(covers.apply(new HiddenFindings.Finding("k", "medium", java.util.Set.of("a", "c"), ten, two))).isFalse();
        assertThat(covers.apply(new HiddenFindings.Finding("k", "high", java.util.Set.of("a"), ten, two))).isFalse();
    }
}

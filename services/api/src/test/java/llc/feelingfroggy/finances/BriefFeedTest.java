package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.service.Notifier;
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

/** Every brief and every notification in one list, and which of them somebody has read. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("The Briefs page")
class BriefFeedTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private Notifier notifier;
    @LocalServerPort private int port;

    private ApiClient api;
    private long userId;
    private long alertId;
    private long securityId;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
        userId = jdbc.queryForObject("SELECT id FROM app_user", Long.class);
        securityId = jdbc.queryForObject("INSERT INTO security (user_id, symbol) VALUES (?, 'AAPL') RETURNING id",
            Long.class, userId);
        alertId = jdbc.queryForObject("INSERT INTO price_alert (user_id, security_id, rule, threshold) "
            + "VALUES (?, ?, 'above', 100) RETURNING id", Long.class, userId, securityId);
    }

    private String brief(String at, Integer slot, boolean sent, boolean noChannel, String error) {
        return "brief:" + jdbc.queryForObject("""
            INSERT INTO digest_run (user_id, for_date, ran_at, manual, slot, items, sent, no_channel, delivery_error, body)
            VALUES (?, ?::timestamptz::date, ?::timestamptz, ?, ?, 1, ?, ?, ?, 'Needs a look:') RETURNING id
            """, Long.class, userId, at, at, slot == null, slot, sent, noChannel, error);
    }

    private String alert(String at, boolean delivered, boolean held, boolean noChannel, String error) {
        return "alert:" + jdbc.queryForObject("""
            INSERT INTO alert_event (user_id, alert_id, fired_at, message, delivered, held, no_channel, delivery_error)
            VALUES (?, ?, ?::timestamptz, 'AAPL is above 100: 101', ?, ?, ?, ?) RETURNING id
            """, Long.class, userId, alertId, at, delivered, held, noChannel, error);
    }

    private String move(String at, boolean delivered, boolean noChannel, String error) {
        return "move:" + jdbc.queryForObject("""
            INSERT INTO unusual_move_notice (user_id, security_id, for_date, message, sent_at, delivered,
                                             no_channel, delivery_error)
            VALUES (?, ?, ?::timestamptz::date, 'AAPL moved', ?::timestamptz, ?, ?, ?) RETURNING id
            """, Long.class, userId, securityId, at, at, delivered, noChannel, error);
    }

    private static List<String> each(JsonNode feed, String field) {
        var all = new ArrayList<String>();
        feed.get("entries").forEach(e -> all.add(e.get(field).asText()));
        return all;
    }

    private long unread() {
        return api.get("/api/v1/briefs/unread").json().get("count").asLong();
    }

    @Test
    @DisplayName("briefs, alerts and moves are one list, newest first, each with what became of it")
    void oneList() {
        String first = brief("2026-06-02T13:30:00Z", 1, false, true, null);
        String kept = alert("2026-06-02T14:00:00Z", false, false, true, null);
        String move = move("2026-06-02T15:00:00Z", false, false, "Slack answered 500");
        String held = alert("2026-06-02T16:00:00Z", false, true, false, null);
        String quiet = brief("2026-06-02T17:00:00Z", 2, false, false, null);
        String third = brief("2026-06-02T21:30:00Z", 3, true, false, null);

        var feed = api.get("/api/v1/briefs").json();

        assertThat(each(feed, "key")).containsExactly(third, quiet, held, move, kept, first);
        assertThat(each(feed, "kind")).containsExactly("brief", "brief", "alert", "move", "alert", "brief");
        assertThat(each(feed, "outcome"))
            .containsExactly("sent", "nothing_new", "held", "failed", "kept_here", "kept_here");
        assertThat(each(feed, "unread")).containsExactly("true", "false", "true", "true", "true", "true");
        assertThat(feed.get("entries").get(3).get("deliveryError").asText()).isEqualTo("Slack answered 500");
        assertThat(feed.get("entries").get(3).get("symbol").asText()).isEqualTo("AAPL");
        assertThat(feed.get("entries").get(0).get("at").asText()).isEqualTo("2026-06-02T21:30:00Z");
        assertThat(feed.get("total").asLong()).isEqualTo(6);
        assertThat(feed.get("unread").asLong()).isEqualTo(5);
        assertThat(feed.get("newestBriefAt").asText()).isEqualTo("2026-06-02T21:30:00Z");
        assertThat(feed.get("more").asBoolean()).isFalse();
        // The MCP tool's list says the same of the briefs.
        var runs = api.get("/api/v1/digest/runs").json();
        assertThat(runs).extracting(r -> r.get("unread").asBoolean()).containsExactly(true, false, true);
    }

    @Test
    @DisplayName("a page says how many there are in all, and the next goes on where it stopped, two at one moment included")
    void pages() {
        var keys = new ArrayList<String>();
        for (int day = 1; day <= 3; day++) {
            keys.add(0, brief("2026-06-0" + day + "T13:30:00Z", 1, true, false, null));
            keys.add(0, alert("2026-06-0" + day + "T13:30:00Z", true, false, false, null));
        }
        var seen = new ArrayList<String>();
        String before = "";
        for (int page = 0; page < 3; page++) {
            var feed = api.get("/api/v1/briefs?size=2" + before).json();
            assertThat(feed.get("total").asLong()).isEqualTo(6);
            assertThat(feed.get("unread").asLong()).isEqualTo(6);
            assertThat(feed.get("more").asBoolean()).isEqualTo(page < 2);
            seen.addAll(each(feed, "key"));
            before = "&before=" + seen.get(seen.size() - 1);
        }
        assertThat(seen).hasSize(6).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(keys);
    }

    @Test
    @DisplayName("nothing yet is an empty list and no newest")
    void nothingYet() {
        var feed = api.get("/api/v1/briefs").json();
        assertThat(feed.get("entries")).isEmpty();
        assertThat(feed.get("newestBriefAt").isNull()).isTrue();
        var unread = api.get("/api/v1/briefs/unread").json();
        assertThat(unread.get("count").asLong()).isZero();
        assertThat(unread.get("newest").isNull()).isTrue();
    }

    @Test
    @DisplayName("opening one reads that one, keeps the first time, and the newest unread moves on")
    void readOne() {
        String brief = brief("2026-06-02T13:30:00Z", 1, false, true, null);
        String alert = alert("2026-06-02T14:00:00Z", true, false, false, null);
        String move = move("2026-06-02T15:00:00Z", true, false, null);
        assertThat(api.get("/api/v1/briefs/unread").json().get("newest").get("key").asText()).isEqualTo(move);

        var left = api.putJson("/api/v1/briefs/" + move + "/read", Map.of()).json();
        assertThat(left.get("count").asLong()).isEqualTo(2);
        assertThat(left.get("newest").get("key").asText()).isEqualTo(alert);
        var at = jdbc.queryForObject("SELECT read_at::text FROM unusual_move_notice", String.class);
        api.putJson("/api/v1/briefs/" + move + "/read", Map.of());
        assertThat(jdbc.queryForObject("SELECT read_at::text FROM unusual_move_notice", String.class)).isEqualTo(at);

        api.putJson("/api/v1/briefs/" + alert + "/read", Map.of());
        api.putJson("/api/v1/briefs/" + brief + "/read", Map.of());
        assertThat(unread()).isZero();
        // Read is not gone.
        assertThat(api.get("/api/v1/briefs").json().get("total").asLong()).isEqualTo(3);
    }

    @Test
    @DisplayName("a move with no channel set up is kept here and no failure, and is unread until it is opened")
    void moveKeptHere() {
        String kept = move("2026-06-02T15:00:00Z", false, true, null);

        var entry = api.get("/api/v1/briefs").json().get("entries").get(0);
        assertThat(entry.get("key").asText()).isEqualTo(kept);
        assertThat(entry.get("outcome").asText()).isEqualTo("kept_here");
        assertThat(entry.get("deliveryError").isNull()).isTrue();
        assertThat(entry.get("unread").asBoolean()).isTrue();
        assertThat(unread()).isEqualTo(1);

        api.putJson("/api/v1/briefs/" + kept + "/read", Map.of());
        assertThat(unread()).isZero();
        // It is one or the other: kept here for want of a channel, or tried.
        assertThatThrownBy(() -> move("2026-06-03T15:00:00Z", false, true, "Slack answered 500"))
            .hasMessageContaining("ck_unusual_move_notice_no_channel");
        assertThatThrownBy(() -> move("2026-06-03T15:00:00Z", true, true, null))
            .hasMessageContaining("ck_unusual_move_notice_no_channel");
    }

    @Test
    @DisplayName("mark all read stops at the newest one that was on the screen")
    void readThrough() {
        brief("2026-06-01T13:30:00Z", 1, false, true, null);
        alert("2026-06-02T14:00:00Z", true, false, false, null);
        String shown = brief("2026-06-02T17:00:00Z", 2, false, true, null);
        String since = alert("2026-06-02T17:01:00Z", true, false, false, null);

        var left = api.postJson("/api/v1/briefs/read-through", Map.of("key", shown)).json();

        assertThat(left.get("count").asLong()).isEqualTo(1);
        assertThat(left.get("newest").get("key").asText()).isEqualTo(since);
    }

    @Test
    @DisplayName("one that is not there is refused in words, and nothing is marked")
    void notThere() {
        brief("2026-06-02T13:30:00Z", 1, false, true, null);
        for (String key : List.of("brief:999999999", "nonsense")) {
            var refused = api.putJson("/api/v1/briefs/" + key + "/read", Map.of());
            assertThat(refused.status()).isEqualTo(404);
            assertThat(refused.json().get("detail").asText()).isEqualTo("There is no such brief or notification.");
            assertThat(api.get("/api/v1/briefs?before=" + key).status()).isEqualTo(404);
            assertThat(api.postJson("/api/v1/briefs/read-through", Map.of("key", key)).status()).isEqualTo(404);
        }
        assertThat(unread()).isEqualTo(1);
    }

    @Test
    @DisplayName("a brief that went out says which channel took it, and one that failed says why")
    void whichChannel() {
        when(notifier.configured()).thenReturn(true);
        when(notifier.reached()).thenReturn("Slack");
        api.postJson("/api/v1/digest/send", Map.of());
        doThrow(new Notifier.NotificationFailed("Slack answered 500")).when(notifier).send(anyString(), anyString());
        api.postJson("/api/v1/digest/send", Map.of());

        var entries = api.get("/api/v1/briefs").json().get("entries");

        assertThat(entries.get(1).get("outcome").asText()).isEqualTo("sent");
        assertThat(entries.get(1).get("deliveredTo").asText()).isEqualTo("Slack");
        assertThat(entries.get(0).get("outcome").asText()).isEqualTo("failed");
        assertThat(entries.get(0).get("deliveredTo").isNull()).isTrue();
        assertThat(entries.get(0).get("deliveryError").asText()).isEqualTo("Slack answered 500");
    }

    @Test
    @DisplayName("one written before names were says what its shares are called, and what it says stays as it was")
    void namesForAnOldOne() {
        long msft = jdbc.queryForObject("INSERT INTO security (user_id, symbol, name) VALUES (?, 'MSFT', 'MICROSOFT CORP') "
            + "RETURNING id", Long.class, userId);
        jdbc.update("INSERT INTO watchlist (user_id, security_id) VALUES (?, ?)", userId, msft);
        // Known to the app, and nobody's: a test was run on it once.
        jdbc.update("INSERT INTO security (user_id, symbol, name) VALUES (?, 'AM', 'Example Midstream'), "
            + "(?, 'SEC', 'Example Security')", userId, userId);
        String old = "Moved 2.0% or more:\n• MSFT +2.40% to $102.40 (Jun 2, 2026, 11:55 AM)\n• AAPL +2.00% to $51.00";
        brief("2026-06-02T13:30:00Z", 1, false, true, null);
        jdbc.update("UPDATE digest_run SET body = ?", old);
        alert("2026-06-02T14:00:00Z", true, false, false, null);

        var feed = api.get("/api/v1/briefs").json().get("entries");
        // AAPL has no name on record, so nothing is said of it.
        assertThat(feed.get(0).get("names")).isEmpty();
        assertThat(feed.get(1).get("names").toString()).isEqualTo("[{\"symbol\":\"MSFT\",\"name\":\"MICROSOFT\"}]");

        jdbc.update("UPDATE security SET name = 'Apple Inc. Common Stock' WHERE symbol = 'AAPL'");
        feed = api.get("/api/v1/briefs").json().get("entries");
        assertThat(feed.get(0).get("names").toString()).isEqualTo("[{\"symbol\":\"AAPL\",\"name\":\"Apple\"}]");
        assertThat(feed.get(1).get("names")).extracting(n -> n.get("name").asText()).containsExactly("MICROSOFT", "Apple");
        assertThat(feed.get(1).get("body").asText()).isEqualTo(old);
        assertThat(api.get("/api/v1/briefs/unread").json().get("newest").get("names")).hasSize(1);
        assertThat(api.get("/api/v1/digest/runs").json().get(0).get("names")).hasSize(2);
        assertThat(api.get("/api/v1/market/alerts").json().get(0).get("name").asText()).isEqualTo("Apple");
        assertThat(api.get("/api/v1/market/watchlist").json().get(0).get("name").asText()).isEqualTo("MICROSOFT");

        // One that has the name in it says nothing twice.
        jdbc.update("UPDATE digest_run SET body = '• MSFT (MICROSOFT) +2.40%'");
        assertThat(api.get("/api/v1/briefs").json().get("entries").get(1).get("names")).isEmpty();
    }
}

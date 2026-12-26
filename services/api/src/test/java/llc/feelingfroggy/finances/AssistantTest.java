package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;
import llc.feelingfroggy.finances.ai.AssistantClient;
import llc.feelingfroggy.finances.config.AssistantProperties;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The assistant, against a bridge that is a real HTTP server saying what the real one says (D-27).
 *
 * <p>It is a context of its own because the bridge's address is a property, and nothing here is mocked.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("The assistant")
class AssistantTest extends PostgresIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "a-token-only-the-tests-know-0123456789";
    private static final String BRIDGE_ID = "11111111-2222-3333-4444-555555555555";
    private static final String STARTED = "{\"type\":\"started\",\"conversation_id\":\"" + BRIDGE_ID + "\"}\n";
    private static final String DONE = "{\"type\":\"done\",\"conversation_id\":\"" + BRIDGE_ID + "\",\"tools\":[]}\n";
    private static final int CAP = 5;

    @FunctionalInterface
    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private static final HttpServer BRIDGE = start();
    private static final List<JsonNode> RECEIVED = new CopyOnWriteArrayList<>();
    private static volatile Handler answering;

    private static HttpServer start() {
        try {
            var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool(task -> {
                var thread = new Thread(task);
                thread.setDaemon(true);
                return thread;
            }));
            server.createContext("/", exchange -> {
                assertThat(exchange.getProtocol()).isEqualTo("HTTP/1.1");
                if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    exchange.close();
                    return;
                }
                if (exchange.getRequestURI().getPath().equals("/ask")) {
                    RECEIVED.add(JSON.readTree(exchange.getRequestBody().readAllBytes()));
                }
                answering.handle(exchange);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void bridge(DynamicPropertyRegistry registry) {
        registry.add("finances.assistant.url", () -> "http://localhost:" + BRIDGE.getAddress().getPort());
        registry.add("finances.assistant.token", () -> TOKEN);
        registry.add("finances.assistant.hourly-cap", () -> CAP);
    }

    @AfterAll
    static void stop() {
        BRIDGE.stop(0);
    }

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        RECEIVED.clear();
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid", "displayName", "Owner",
            "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
    }

    /** Each part is flushed by itself, as uvicorn does. */
    private static Handler saying(String... parts) {
        return exchange -> {
            exchange.sendResponseHeaders(200, 0);
            for (String part : parts) {
                exchange.getResponseBody().write(part.getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
            }
        };
    }

    private static List<JsonNode> events(ApiClient.Response response) {
        return response.body().lines().map(JSON::readTree).toList();
    }

    private static List<String> values(JsonNode array, String field) {
        return StreamSupport.stream(array.spliterator(), false).map(row -> row.get(field).asString("")).toList();
    }

    private long askOnce(String message) {
        answering = saying(STARTED, "{\"type\":\"text\",\"text\":\"Fine.\"}\n", DONE);
        return events(api.postJson("/api/v1/assistant/ask", Map.of("message", message))).get(0)
            .get("conversationId").asLong();
    }

    @Test
    @DisplayName("passes the answer through as it comes, and keeps both sides")
    void answers() {
        answering = saying(STARTED,
            "{\"type\":\"status\",\"text\":\"Looking at your accounts\",\"tool\":\"list_accounts\"}\n",
            // One event cut in two, in the middle of a character.
            "{\"type\":\"text\",\"text\":\"You have \"}\n{\"type\":\"te",
            "xt\",\"text\":\"$12.34 — in cash.\"}\n", "{\"type\":\"ping\"}\n", DONE);

        var response = api.postJson("/api/v1/assistant/ask", Map.of("message", "  How much cash?  ",
            "context", Map.of("screen", "Dashboard")));

        assertThat(response.status()).isEqualTo(200);
        var events = events(response);
        long id = events.get(0).get("conversationId").asLong();
        assertThat(events).extracting(event -> event.get("type").asString())
            .containsExactly("started", "status", "text", "text", "ping", "done");
        assertThat(events.get(1).get("text").asString()).isEqualTo("Looking at your accounts");
        assertThat(events.getLast().get("tools").get(0).asString()).isEqualTo("list_accounts");
        assertThat(response.body()).doesNotContain(BRIDGE_ID);
        assertThat(RECEIVED.get(0).get("message").asString()).isEqualTo("How much cash?");
        assertThat(RECEIVED.get(0).get("conversation_id").isNull()).isTrue();
        assertThat(RECEIVED.get(0).get("context").get("screen").asString()).isEqualTo("Dashboard");

        var kept = api.get("/api/v1/assistant/conversations/" + id).json();
        assertThat(kept.get("title").asString()).isEqualTo("How much cash?");
        assertThat(values(kept.get("messages"), "role")).containsExactly("person", "assistant");
        var answer = kept.get("messages").get(1);
        assertThat(answer.get("text").asString()).isEqualTo("You have $12.34 — in cash.");
        assertThat(answer.get("outcome").asString()).isEqualTo("answered");
        assertThat(answer.get("tools").get(0).asString()).isEqualTo("list_accounts");
        assertThat(jdbc.queryForObject("SELECT context ->> 'screen' FROM assistant_message WHERE role = 'person'",
            String.class)).isEqualTo("Dashboard");
    }

    @Test
    @DisplayName("the first words arrive while the rest is still being written")
    void streams() throws Exception {
        var release = new CountDownLatch(1);
        answering = exchange -> {
            saying(STARTED, "{\"type\":\"text\",\"text\":\"First.\"}\n").handle(exchange);
            awaitQuietly(release);
            exchange.getResponseBody().write(DONE.getBytes(StandardCharsets.UTF_8));
        };

        try (var browser = new Browser()) {
            assertThat(browser.readUntil("First.")).contains("application/x-ndjson").contains("X-Accel-Buffering: no")
                .doesNotContain("done");
            release.countDown();
            assertThat(browser.readUntil("done")).contains("done");
        }
    }

    @Test
    @DisplayName("a browser that hangs up is passed on, and what had arrived is kept as stopped")
    void stops() throws Exception {
        var hungUp = new CountDownLatch(1);
        answering = exchange -> {
            saying(STARTED, "{\"type\":\"text\",\"text\":\"Half an\"}\n").handle(exchange);
            try {
                while (true) {
                    exchange.getResponseBody().write("{\"type\":\"ping\"}\n".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    Thread.sleep(50);
                }
            } catch (IOException | InterruptedException gone) {
                hungUp.countDown();
            }
        };

        try (var browser = new Browser()) {
            browser.readUntil("Half an");
        }

        assertThat(hungUp.await(10, TimeUnit.SECONDS)).isTrue();
        var kept = waitForAnswer();
        assertThat(kept.get("outcome")).isEqualTo("stopped");
        assertThat(kept.get("text")).isEqualTo("Half an");
        assertThat(kept.get("error")).isNull();
    }

    @Test
    @DisplayName("a second question waits its turn, and is refused if the first is still going")
    void oneAtATime() throws Exception {
        long id = askOnce("First");
        var release = new CountDownLatch(1);
        answering = exchange -> {
            saying(STARTED, "{\"type\":\"text\",\"text\":\"Slow\"}\n").handle(exchange);
            awaitQuietly(release);
            exchange.getResponseBody().write(DONE.getBytes(StandardCharsets.UTF_8));
        };

        try (var browser = new Browser(id)) {
            browser.readUntil("Slow");
            var refused = api.postJson("/api/v1/assistant/ask", Map.of("message", "Now?", "conversationId", id));
            assertThat(refused.status()).isEqualTo(409);
            assertThat(refused.json().get("detail").asString()).contains("still answering the last question");
            release.countDown();
            browser.readUntil("done");
        }
        assertThat(api.get("/api/v1/assistant/conversations/" + id).json().get("messages")).hasSize(4);
        assertThat(api.postJson("/api/v1/assistant/ask", Map.of("message", "Now?", "conversationId", id)).status())
            .isEqualTo(200);
    }

    @Test
    @DisplayName("a failure part way is a sentence on the screen and a row in the record")
    void failures() {
        answering = saying(STARTED, "{\"type\":\"text\",\"text\":\"So far\"}\n",
            "{\"type\":\"error\",\"message\":\"That took too long and was stopped.\"}\n");

        var events = events(api.postJson("/api/v1/assistant/ask", Map.of("message", "Everything?")));

        assertThat(events.getLast().get("type").asString()).isEqualTo("error");
        assertThat(events.getLast().get("message").asString()).isEqualTo("That took too long and was stopped.");
        var kept = waitForAnswer();
        assertThat(kept.get("outcome")).isEqualTo("failed");
        assertThat(kept.get("text")).isEqualTo("So far");
        assertThat(kept.get("error")).isEqualTo("That took too long and was stopped.");
    }

    @Test
    @DisplayName("an answer that just ends is not an answer")
    void cutOff() {
        answering = saying(STARTED, "{\"type\":\"text\",\"text\":\"So\"}\n");

        var events = events(api.postJson("/api/v1/assistant/ask", Map.of("message", "Well?")));

        assertThat(events.getLast().get("message").asString()).isEqualTo(AssistantClient.CUT_OFF);
        assertThat(waitForAnswer().get("outcome")).isEqualTo("failed");
    }

    @Test
    @DisplayName("a follow-up goes back to the same session, and one whose session never began starts one")
    void followUp() {
        long id = askOnce("First");
        api.postJson("/api/v1/assistant/ask", Map.of("message", "Second", "conversationId", id));
        assertThat(RECEIVED.get(1).get("conversation_id").asString()).isEqualTo(BRIDGE_ID);
        assertThat(api.get("/api/v1/assistant/conversations/" + id).json().get("messages")).hasSize(4);

        answering = saying("{\"type\":\"error\",\"message\":\"The finance tools did not start.\"}\n");
        long failed = events(api.postJson("/api/v1/assistant/ask", Map.of("message", "Third"))).get(0)
            .get("conversationId").asLong();
        api.postJson("/api/v1/assistant/ask", Map.of("message", "Again", "conversationId", failed));
        assertThat(RECEIVED.get(3).get("conversation_id").isNull()).isTrue();
    }

    @Test
    @DisplayName("conversations are listed newest first, and deleting one deletes what was said")
    void historyAndDeletion() {
        long first = askOnce("First");
        long second = askOnce("Second");
        api.postJson("/api/v1/assistant/ask", Map.of("message", "More", "conversationId", first));

        assertThat(values(api.get("/api/v1/assistant/conversations").json(), "title"))
            .containsExactly("First", "Second");
        assertThat(api.delete("/api/v1/assistant/conversations/" + first).status()).isEqualTo(204);
        assertThat(api.get("/api/v1/assistant/conversations/" + first).status()).isEqualTo(404);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM assistant_message WHERE conversation_id = ?",
            Integer.class, first)).isZero();
        assertThat(values(api.get("/api/v1/assistant/conversations").json(), "title")).containsExactly("Second");
        assertThat(api.get("/api/v1/assistant/conversations/" + second).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("another person's conversation cannot be listed, read, continued or deleted")
    void anotherPersonsConversation() {
        askOnce("Mine");
        jdbc.execute("DROP INDEX ux_app_user_single");
        try {
            Long other = jdbc.queryForObject("""
                INSERT INTO app_user (email, display_name, password_hash)
                VALUES ('other@finances.invalid', 'Other', 'x') RETURNING id
                """, Long.class);
            long theirs = jdbc.queryForObject(
                "INSERT INTO assistant_conversation (user_id, title) VALUES (?, 'Theirs') RETURNING id", Long.class, other);
            String path = "/api/v1/assistant/conversations/" + theirs;

            assertThat(values(api.get("/api/v1/assistant/conversations").json(), "title")).containsExactly("Mine");
            assertThat(api.get(path).status()).isEqualTo(404);
            assertThat(api.delete(path).status()).isEqualTo(404);
            var asked = api.postJson("/api/v1/assistant/ask", Map.of("message", "Hello", "conversationId", theirs));
            assertThat(asked.status()).isEqualTo(404);
            assertThat(asked.json().get("detail").asString()).isEqualTo("There is no such conversation.");
            assertThat(RECEIVED).hasSize(1);
        } finally {
            jdbc.update("DELETE FROM app_user WHERE email = 'other@finances.invalid'");
            jdbc.execute("CREATE UNIQUE INDEX ux_app_user_single ON app_user ((true))");
        }
    }

    @Test
    @DisplayName("too many in an hour is refused in words, before anything is sent")
    void cap() {
        for (int i = 0; i < CAP; i++) {
            askOnce("Question " + i);
        }

        var refused = api.postJson("/api/v1/assistant/ask", Map.of("message", "One more"));

        assertThat(refused.status()).isEqualTo(429);
        assertThat(refused.json().get("detail").asString()).startsWith("That is 5 questions in an hour")
            .contains("You can ask again in 60 minutes.");
        assertThat(RECEIVED).hasSize(CAP);
    }

    @Test
    @DisplayName("an empty question, too much context, no session and no CSRF token are all refused")
    void refusals() {
        assertThat(api.postJson("/api/v1/assistant/ask", Map.of("message", "  ")).status()).isEqualTo(400);
        assertThat(api.postJson("/api/v1/assistant/ask", Map.of("message", "Hi",
            "context", Map.of("about", "x".repeat(5000)))).status()).isEqualTo(422);
        assertThat(api.postJsonWithoutCsrf("/api/v1/assistant/ask", Map.of("message", "Hi")).status()).isEqualTo(403);
        var stranger = new ApiClient(port);
        stranger.primeCsrf();
        assertThat(stranger.postJson("/api/v1/assistant/ask", Map.of("message", "Hi")).status()).isEqualTo(401);
        assertThat(stranger.get("/api/v1/assistant/status").status()).isEqualTo(401);
        assertThat(RECEIVED).isEmpty();
    }

    @Test
    @DisplayName("status passes on what the bridge says")
    void status() {
        answering = saying("{\"state\":\"not-signed-in\",\"message\":\"Claude Code is not signed in on this Mac.\"}");
        var said = api.get("/api/v1/assistant/status").json();
        assertThat(said.get("state").asString()).isEqualTo("not-signed-in");
        assertThat(said.get("message").asString()).isEqualTo("Claude Code is not signed in on this Mac.");

        answering = saying("{\"state\":\"ready\",\"message\":\"Ready.\"}");
        assertThat(api.get("/api/v1/assistant/status").json().get("state").asString()).isEqualTo("ready");

        answering = saying("not json");
        assertThat(api.get("/api/v1/assistant/status").json().get("message").asString())
            .isEqualTo(AssistantClient.NO_ANSWER);
    }

    @Test
    @DisplayName("not set up, not running and a different token each say what to do")
    void unreachable() throws IOException {
        String bridge = "http://localhost:" + BRIDGE.getAddress().getPort();
        assertThat(client(bridge, "").status())
            .isEqualTo(new AssistantClient.Status("not-configured", AssistantClient.NOT_CONFIGURED));
        assertThat(client(bridge, "another-token").status())
            .isEqualTo(new AssistantClient.Status("problem", AssistantClient.WRONG_TOKEN));
        int nobody;
        try (var socket = new ServerSocket(0)) {
            nobody = socket.getLocalPort();
        }
        assertThat(client("http://localhost:" + nobody, TOKEN).status())
            .isEqualTo(new AssistantClient.Status("not-running", AssistantClient.NOT_RUNNING));
    }

    @Test
    @DisplayName("a bridge that goes silent is given up on")
    void silence() {
        var release = new CountDownLatch(1);
        answering = exchange -> {
            saying(STARTED).handle(exchange);
            awaitQuietly(release);
        };
        var client = new AssistantClient(new AssistantProperties(
            "http://localhost:" + BRIDGE.getAddress().getPort(), TOKEN, Duration.ofMillis(500), 0));
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> client.ask(null, "Hello", null, event -> { }))
                .isInstanceOf(AssistantClient.AssistantUnavailable.class).hasMessage(AssistantClient.CUT_OFF);
        } finally {
            release.countDown();
        }
    }

    private static AssistantClient client(String url, String token) {
        return new AssistantClient(new AssistantProperties(url, token, Duration.ofSeconds(5), 0));
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The row is written after the last event is sent, or after the browser is found to have gone. */
    private Map<String, Object> waitForAnswer() {
        for (int i = 0; i < 100; i++) {
            var rows = jdbc.queryForList("SELECT text, outcome, error FROM assistant_message WHERE role = 'assistant'");
            if (!rows.isEmpty()) {
                return rows.getFirst();
            }
            awaitQuietly(new CountDownLatch(1), 100);
        }
        throw new AssertionError("No answer was kept");
    }

    private static void awaitQuietly(CountDownLatch latch, long millis) {
        try {
            latch.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A bare socket, so a test can read half an answer and hang up. */
    private final class Browser implements AutoCloseable {
        private final Socket socket;
        private final StringBuilder seen = new StringBuilder();

        private Browser() throws IOException {
            this(null);
        }

        private Browser(Long conversationId) throws IOException {
            String csrf = "tests-own-csrf-token";
            String session = api.sessionCookie().orElseThrow();
            String body = "{\"message\":\"Slowly\",\"conversationId\":" + conversationId + "}";
            socket = new Socket("localhost", port);
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(("POST /api/v1/assistant/ask HTTP/1.1\r\nHost: localhost\r\n"
                + "Cookie: SESSION=" + session + "; XSRF-TOKEN=" + csrf + "\r\nX-XSRF-TOKEN: " + csrf
                + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length() + "\r\n\r\n" + body)
                .getBytes(StandardCharsets.UTF_8));
        }

        private String readUntil(String words) throws IOException {
            var buffer = new byte[4096];
            while (seen.indexOf(words) < 0) {
                int read = socket.getInputStream().read(buffer);
                assertThat(read).as("still open, having said: " + seen).isPositive();
                seen.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
            }
            return seen.toString();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}

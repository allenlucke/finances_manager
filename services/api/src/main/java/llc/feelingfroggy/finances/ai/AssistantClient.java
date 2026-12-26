package llc.feelingfroggy.finances.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import llc.feelingfroggy.finances.config.AssistantProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Talks to the assistant's bridge (D-27), which answers a question one line of JSON at a time.
 *
 * <p>The JDK's client and not {@code RestClient}: closing a {@code RestClient} response reads it to the
 * end first, and an answer the person has stopped waiting for has to be hung up on instead. HTTP/1.1,
 * because the bridge is uvicorn (see CLAUDE.md).
 */
@Component
public class AssistantClient {

    public static final String NOT_CONFIGURED = "The assistant is not set up yet. Run make assistant-token, "
        + "then make up, then make assistant.";
    public static final String NOT_RUNNING = "The assistant is not running. Start it with make assistant.";
    public static final String WRONG_TOKEN = "The assistant was started with a different token from the app's. "
        + "Run make up, then start make assistant again.";
    public static final String NO_ANSWER = "The assistant did not answer. Try again, or restart make assistant.";
    public static final String CUT_OFF = "The assistant stopped before it finished. Try again.";

    private static final Logger log = LoggerFactory.getLogger(AssistantClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final AssistantProperties properties;
    private final HttpClient http = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(3))
        .build();

    public AssistantClient(AssistantProperties properties) {
        this.properties = properties;
    }

    /**
     * {@code state}: ready, not-configured, not-running, not-signed-in, no-claude, or problem for anything
     * else. {@code message} is always a sentence.
     */
    public record Status(String state, String message) {
    }

    /** It could not be asked, or stopped part way. The message is written for the person. */
    public static class AssistantUnavailable extends RuntimeException {
        private final String state;

        AssistantUnavailable(String state, String message) {
            super(message);
            this.state = state;
        }
    }

    public Status status() {
        if (!properties.configured()) {
            return new Status("not-configured", NOT_CONFIGURED);
        }
        try {
            var request = request("/status").timeout(Duration.ofSeconds(20)).GET().build();
            var response = checked(http.send(request, HttpResponse.BodyHandlers.ofString()));
            JsonNode said = JSON.readTree(response.body());
            String message = said.path("message").asString("");
            return message.isBlank() ? new Status("problem", NO_ANSWER)
                : new Status(said.path("state").asString("problem"), message);
        } catch (AssistantUnavailable refused) {
            return new Status(refused.state, refused.getMessage());
        } catch (IOException e) {
            var why = unreachable(e);
            return new Status(why.state, why.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Status("problem", NO_ANSWER);
        } catch (RuntimeException notJson) {
            return new Status("problem", NO_ANSWER);
        }
    }

    /**
     * Asks, and hands over each event as it arrives. Returns when the answer is complete.
     *
     * <p>If {@code onEvent} throws, the bridge is hung up on, which is what stops Claude Code.
     *
     * @throws AssistantUnavailable if the answer did not come, or not all of it
     */
    public void ask(String bridgeId, String message, Map<String, Object> context, Consumer<JsonNode> onEvent) {
        if (!properties.configured()) {
            throw new AssistantUnavailable("not-configured", NOT_CONFIGURED);
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("conversation_id", bridgeId);
        body.put("message", message);
        body.put("context", context);
        InputStream stream;
        try {
            var request = request("/ask").timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
            stream = checked(http.send(request, HttpResponse.BodyHandlers.ofInputStream())).body();
        } catch (IOException e) {
            throw unreachable(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssistantUnavailable("problem", CUT_OFF);
        }
        read(stream, onEvent);
    }

    private void read(InputStream stream, Consumer<JsonNode> onEvent) {
        // The request's own timeout ends when the headers arrive. This ends the wait for the rest.
        var overdue = new AtomicBoolean();
        var deadline = CompletableFuture.runAsync(() -> {
            overdue.set(true);
            closeQuietly(stream);
        }, CompletableFuture.delayedExecutor(properties.timeout().toMillis(), TimeUnit.MILLISECONDS));
        try (var lines = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) {
                JsonNode event = JSON.readTree(line);
                switch (event.path("type").asString("")) {
                    case "done" -> {
                        onEvent.accept(event);
                        return;
                    }
                    case "error" -> throw new AssistantUnavailable("problem",
                        event.path("message").asString(CUT_OFF));
                    default -> onEvent.accept(event);
                }
            }
            throw new AssistantUnavailable("problem", CUT_OFF);
        } catch (IOException e) {
            log.warn("The assistant's answer was cut off{}: {}", overdue.get() ? " for taking too long" : "",
                e.toString());
            throw new AssistantUnavailable("problem", CUT_OFF);
        } finally {
            deadline.cancel(false);
        }
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // Closing it was the point.
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create(properties.url() + path))
            .header("Authorization", "Bearer " + properties.token());
    }

    private static <T> HttpResponse<T> checked(HttpResponse<T> response) {
        if (response.statusCode() == 200) {
            return response;
        }
        log.warn("The assistant's bridge answered {}", response.statusCode());
        throw new AssistantUnavailable("problem", response.statusCode() == 401 ? WRONG_TOKEN : NO_ANSWER);
    }

    private static AssistantUnavailable unreachable(IOException e) {
        log.info("The assistant's bridge could not be reached: {}", e.toString());
        return e instanceof ConnectException || e instanceof HttpConnectTimeoutException
            ? new AssistantUnavailable("not-running", NOT_RUNNING)
            : new AssistantUnavailable("problem", NO_ANSWER);
    }
}

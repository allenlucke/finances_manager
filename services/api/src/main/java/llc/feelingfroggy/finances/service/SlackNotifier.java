package llc.feelingfroggy.finances.service;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import llc.feelingfroggy.finances.config.SlackProperties;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Posts to a Slack channel through an incoming webhook (M13b).
 *
 * <p>The webhook's address is the whole credential: anybody who has it can post to the channel. It is
 * never logged, never in an error and never in an answer of the API.
 */
@Component
@Order(2)
public class SlackNotifier implements NotificationChannel {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SlackProperties properties;
    private final HttpClient http;

    public SlackNotifier(SlackProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    }

    @Override
    public String name() {
        return "Slack";
    }

    @Override
    public boolean configured() {
        return !properties.webhookUrl().isBlank();
    }

    @Override
    public void send(String title, String message) {
        var request = HttpRequest.newBuilder(NotificationChannel.address("SLACK_WEBHOOK_URL", properties.webhookUrl()))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(
                JSON.writeValueAsString(Map.of("text", plain(title + "\n" + message))), StandardCharsets.UTF_8))
            .build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() >= 300) {
                throw new Notifier.NotificationFailed("Slack answered " + response.statusCode());
            }
        } catch (java.io.IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new Notifier.NotificationFailed("Slack could not be reached", e);
        }
    }

    /**
     * Slack reads {@code <...>} as a link or a mention, and a sentence can quote a payee's name, which
     * comes from outside. These three are the characters it asks to have escaped.
     */
    private static String plain(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}

package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import llc.feelingfroggy.finances.config.MarketProperties;
import llc.feelingfroggy.finances.config.SlackProperties;
import llc.feelingfroggy.finances.service.ChannelNotifier;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.service.NtfyNotifier;
import llc.feelingfroggy.finances.service.SlackNotifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.ObjectMapper;

/** Slack through an incoming webhook, against a real server on this machine, and the one that sends to all. */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("Delivery through Slack, and through every channel that is set up")
class SlackNotifierTest {

    private static final String SECRET = "/services/MADE-UP/not-a-real-webhook";

    private record Received(String path, String type, String protocol, String body) {
    }

    private final AtomicReference<Received> seen = new AtomicReference<>();
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String answering(int status) throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.set(new Received(exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("Content-Type"), exchange.getProtocol(), body));
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        return "http://localhost:" + server.getAddress().getPort() + SECRET;
    }

    private static SlackNotifier slack(String url) {
        return new SlackNotifier(new SlackProperties(url));
    }

    private static NtfyNotifier ntfy(String url) {
        return new NtfyNotifier(new MarketProperties(false, Duration.ofMinutes(5), url));
    }

    /** All a failure could put in a log: its message, its causes and theirs. */
    private static String everythingSaid(Throwable failure) {
        var out = new StringWriter();
        failure.printStackTrace(new PrintWriter(out));
        return out.toString();
    }

    @Test
    @DisplayName("posts the title and the message as one text, and nothing in it can be a mention or a link")
    void posts() throws IOException {
        var slack = slack(answering(200));
        assertThat(slack.configured()).isTrue();

        slack.send("Finances, 8:30 AM brief", "Needs a look:\n• New: Charge from <!channel> & Sons");

        assertThat(seen.get().path()).isEqualTo(SECRET);
        assertThat(seen.get().type()).startsWith("application/json");
        assertThat(seen.get().protocol()).isEqualTo("HTTP/1.1");
        var body = new ObjectMapper().readTree(seen.get().body());
        assertThat(body.size()).isEqualTo(1);
        assertThat(body.get("text").asText()).isEqualTo(
            "Finances, 8:30 AM brief\nNeeds a look:\n• New: Charge from &lt;!channel&gt; &amp; Sons");
    }

    @Test
    @DisplayName("a refusal, no answer and an address that is not one are sentences without the address")
    void failuresNeverSayTheAddress(CapturedOutput output) throws IOException {
        String url = answering(404);
        var refused = catchThrowable(() -> slack(url).send("x", "y"));
        assertThat(refused).isInstanceOf(Notifier.NotificationFailed.class).hasMessage("Slack answered 404");
        server.stop(0);
        var unreachable = catchThrowable(() -> slack(url).send("x", "y"));
        assertThat(unreachable).isInstanceOf(Notifier.NotificationFailed.class).hasMessage("Slack could not be reached");
        var malformed = catchThrowable(() -> slack("https://hooks.example.invalid/a b" + SECRET).send("x", "y"));
        assertThat(malformed).isInstanceOf(Notifier.NotificationFailed.class)
            .hasMessage("SLACK_WEBHOOK_URL is not a web address");

        for (var failure : List.of(refused, unreachable, malformed)) {
            assertThat(everythingSaid(failure)).doesNotContain(SECRET);
        }
        assertThat(new SlackProperties(url).toString()).doesNotContain(SECRET);
        assertThat(output.getAll()).doesNotContain(SECRET);
    }

    @Test
    @DisplayName("it goes to every channel that is set up, and one that fails is named and does not stop the other")
    void everyChannel() throws IOException {
        var none = new ChannelNotifier(List.of(ntfy(""), slack("")));
        assertThat(none.configured()).isFalse();
        assertThatThrownBy(() -> none.send("x", "y")).hasMessageContaining("NTFY_URL")
            .hasMessageContaining("SLACK_WEBHOOK_URL");

        String url = answering(200);
        var slackOnly = new ChannelNotifier(List.of(ntfy(""), slack(url)));
        assertThat(slackOnly.configured()).isTrue();
        assertThat(slackOnly.channels()).containsExactly(new Notifier.ChannelState("ntfy", false),
            new Notifier.ChannelState("Slack", true));
        slackOnly.send("x", "y");
        assertThat(seen.getAndSet(null)).isNotNull();

        // Port 1 answers nobody.
        var both = new ChannelNotifier(List.of(ntfy("http://localhost:1/topic"), slack(url)));
        assertThatThrownBy(() -> both.send("x", "y"))
            .hasMessage("ntfy could not be reached; Slack took it")
            .matches(e -> ((Notifier.NotificationFailed) e).reachedAnother());
        assertThat(seen.get()).isNotNull();

        var neither = new ChannelNotifier(List.of(ntfy("http://localhost:1/topic"), slack("http://localhost:1/x")));
        assertThatThrownBy(() -> neither.send("x", "y"))
            .hasMessage("ntfy could not be reached; Slack could not be reached")
            .matches(e -> !((Notifier.NotificationFailed) e).reachedAnother());
    }
}

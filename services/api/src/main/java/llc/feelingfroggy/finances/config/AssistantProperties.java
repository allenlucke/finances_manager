package llc.feelingfroggy.finances.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where the assistant's bridge is, on the owner's own machine and outside Docker (D-27).
 *
 * @param url       the bridge; from a container the host is {@code host.docker.internal}
 * @param token     the secret it shares with this process; blank means the assistant is not set up
 * @param timeout   the longest one answer may take here, a little more than the bridge allows itself
 * @param hourlyCap questions in an hour, so that a loop cannot use up the owner's plan
 */
@ConfigurationProperties(prefix = "finances.assistant")
public record AssistantProperties(String url, String token, Duration timeout, int hourlyCap) {

    public AssistantProperties {
        url = url == null || url.isBlank() ? "http://localhost:8010" : url.strip();
        token = token == null ? "" : token.strip();
        timeout = timeout == null ? Duration.ofSeconds(270) : timeout;
        hourlyCap = hourlyCap <= 0 ? 30 : hourlyCap;
    }

    public boolean configured() {
        return !token.isEmpty();
    }
}

package llc.feelingfroggy.finances.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Slack, as one of the channels an alert or a brief goes to (M13b).
 *
 * @param webhookUrl an incoming webhook's address. Blank means Slack is not set up. It is a secret, and
 *     a record prints its parts, so this one does not.
 */
@ConfigurationProperties(prefix = "finances.slack")
public record SlackProperties(String webhookUrl) {

    public SlackProperties {
        if (webhookUrl == null) {
            webhookUrl = "";
        }
    }

    @Override
    public String toString() {
        return "SlackProperties[" + (webhookUrl.isBlank() ? "not set up" : "set up") + "]";
    }
}

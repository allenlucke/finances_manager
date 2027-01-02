package llc.feelingfroggy.finances.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The record of insider filings as they are seen (M13l).
 *
 * @param enabled whether the SEC's list is looked at during the session. Off in tests and off by default;
 *     compose turns it on. With no contact set for the SEC nothing is asked all the same.
 */
@ConfigurationProperties(prefix = "finances.insider-watch")
public record InsiderWatchProperties(boolean enabled) {
}

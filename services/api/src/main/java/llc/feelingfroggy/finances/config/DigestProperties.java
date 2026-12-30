package llc.feelingfroggy.finances.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The briefs (M8, M13b).
 *
 * @param scheduled whether the API sends the briefs on its own, at the times each person set. Off in tests; compose turns it on. The dashboard's "needs a look" card is
 *     composed on request regardless.
 */
@ConfigurationProperties(prefix = "finances.digest")
public record DigestProperties(boolean scheduled) {
}

package llc.feelingfroggy.finances.service;

import java.net.URI;

/** One way to reach a person. {@link ChannelNotifier} sends to each that is set up. */
public interface NotificationChannel {

    /** As a person knows it: "ntfy", "Slack". */
    String name();

    boolean configured();

    /** @throws Notifier.NotificationFailed naming the channel, and never its address */
    void send(String title, String message);

    /**
     * The address to post to. What Java says about a bad one quotes it whole, and whoever has a channel's
     * address can post to it, so that is never passed on.
     */
    static URI address(String setting, String url) {
        try {
            var uri = URI.create(url.strip());
            if (uri.getHost() != null && ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) {
                return uri;
            }
        } catch (IllegalArgumentException e) {
            // Said below, without the address.
        }
        throw new Notifier.NotificationFailed(setting + " is not a web address");
    }
}

package llc.feelingfroggy.finances.service;

import java.util.List;

/**
 * Where an alert or a brief goes: every channel that is set up ({@link ChannelNotifier}). With none set
 * up it says so, and nothing depends on any one of them.
 */
public interface Notifier {

    /** The settings by name, because the person who reads this is the one who sets them. */
    String NO_CHANNEL = "No notification channel is configured (NTFY_URL and SLACK_WEBHOOK_URL are blank).";

    /** @throws NotificationFailed when a channel refused or could not be reached */
    void send(String title, String message);

    /** Whether any channel is set up. */
    boolean configured();

    /** Every channel there is, by name, and whether it is set up. Never its address: that is a secret. */
    List<ChannelState> channels();

    record ChannelState(String name, boolean configured) {
    }

    class NotificationFailed extends RuntimeException {

        private final boolean reachedAnother;

        public NotificationFailed(String message, Throwable cause) {
            super(message, cause);
            this.reachedAnother = false;
        }

        public NotificationFailed(String message) {
            this(message, false);
        }

        public NotificationFailed(String message, boolean reachedAnother) {
            super(message);
            this.reachedAnother = reachedAnother;
        }

        /** One channel failed and another took it, so the person has it. */
        public boolean reachedAnother() {
            return reachedAnother;
        }
    }
}

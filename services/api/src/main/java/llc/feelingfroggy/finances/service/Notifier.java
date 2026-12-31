package llc.feelingfroggy.finances.service;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Where an alert or a brief goes: every channel that is set up ({@link ChannelNotifier}). With none set
 * up it says so, and nothing depends on any one of them.
 */
public interface Notifier {


    /** @throws NotificationFailed when a channel refused or could not be reached */
    void send(String title, String message);

    /** Whether any channel is set up. */
    boolean configured();

    /** Every channel there is, by name, and whether it is set up. Never its address: that is a secret. */
    List<ChannelState> channels();

    /** "ntfy and Slack": the ones that are set up, which are the ones that took what {@link #send} did not refuse. */
    default String reached() {
        String names = channels().stream().filter(ChannelState::configured).map(ChannelState::name)
            .collect(Collectors.joining(" and "));
        return names.isEmpty() ? null : names;
    }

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

    /** None is set up, so nothing was tried and nothing failed: what was to be sent is kept here. */
    class NoChannel extends NotificationFailed {

        public NoChannel() {
            super("No channel is set up (NTFY_URL and SLACK_WEBHOOK_URL are blank).");
        }
    }
}

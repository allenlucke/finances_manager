package llc.feelingfroggy.finances.service;

import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/** Sends to every channel that is set up. One that fails does not keep it from the others. */
@Component
public class ChannelNotifier implements Notifier {

    private final List<NotificationChannel> channels;

    public ChannelNotifier(List<NotificationChannel> channels) {
        this.channels = channels;
    }

    @Override
    public boolean configured() {
        return channels.stream().anyMatch(NotificationChannel::configured);
    }

    @Override
    public List<ChannelState> channels() {
        return channels.stream().map(c -> new ChannelState(c.name(), c.configured())).toList();
    }

    @Override
    public void send(String title, String message) {
        if (!configured()) {
            throw new NotificationFailed(NO_CHANNEL);
        }
        var failures = new ArrayList<String>();
        var reached = new ArrayList<String>();
        for (var channel : channels) {
            if (!channel.configured()) {
                continue;
            }
            try {
                channel.send(title, message);
                reached.add(channel.name());
            } catch (NotificationFailed e) {
                failures.add(e.getMessage());
            }
        }
        if (!failures.isEmpty()) {
            throw new NotificationFailed(String.join("; ", failures)
                + (reached.isEmpty() ? "" : "; " + String.join(" and ", reached) + " took it"), !reached.isEmpty());
        }
    }
}

package llc.feelingfroggy.finances.service;

import java.util.List;
import java.util.stream.Collectors;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;

/** A list of events that was not saved, with every row that is wrong and why. */
public class EventsRefused extends DomainRuleViolation {

    /** @param row counted from 1, in the order they were sent */
    public record Refused(int row, String symbol, String reason) {
    }

    private final transient List<Refused> refused;

    public EventsRefused(List<Refused> refused) {
        super("Nothing was saved. " + refused.stream().map(r -> "Row " + r.row()
            + (r.symbol() == null || r.symbol().isBlank() ? "" : " (" + r.symbol() + ")") + ": " + r.reason())
            .collect(Collectors.joining(" ")));
        this.refused = List.copyOf(refused);
    }

    public List<Refused> refused() {
        return refused;
    }
}

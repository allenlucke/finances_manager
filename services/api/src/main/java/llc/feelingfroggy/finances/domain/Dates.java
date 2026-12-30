package llc.feelingfroggy.finances.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Dates as a person reads them, in every sentence the server writes: "Dec 29, 2026". The web writes
 * them the same way ({@code shortDate} in {@code money.ts}), so a digest line and the screen it links
 * to never show one day two ways. JSON fields and exports keep ISO dates; those are for machines.
 */
public final class Dates {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.US);
    private static final DateTimeFormatter MOMENT = DateTimeFormatter.ofPattern("MMM d, uuuu, h:mm a", Locale.US);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US);

    private Dates() {
    }

    /** "Dec 29, 2026". */
    public static String date(LocalDate date) {
        return date.format(DATE);
    }

    /** "8:30 AM". */
    public static String time(LocalTime time) {
        return time.format(TIME);
    }

    /** "Dec 29, 2026, 6:19 PM", on the clock of the zone given. */
    public static String moment(Instant instant, ZoneId zone) {
        return instant.atZone(zone).format(MOMENT);
    }
}

package llc.feelingfroggy.finances.support;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

/** What time it is, said by the test, on the app's own zone: New York is an hour ahead. */
public final class MovedClock extends Clock {

    private static final ZoneId ZONE = ZoneId.of("America/Chicago");

    private Instant now;

    public static Instant moment(LocalDate day, String time) {
        return LocalDateTime.of(day, LocalTime.parse(time)).atZone(ZONE).toInstant();
    }

    public void at(LocalDate day, String time) {
        now = moment(day, time);
    }

    @Override
    public ZoneId getZone() {
        return ZONE;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return Clock.fixed(now, zone);
    }

    @Override
    public Instant instant() {
        return now;
    }
}

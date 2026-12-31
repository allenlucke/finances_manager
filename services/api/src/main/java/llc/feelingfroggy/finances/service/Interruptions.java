package llc.feelingfroggy.finances.service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** How much may be sent between briefs in a day. One cap, over price alerts and unusual moves together (D-20). */
@Service
public class Interruptions {

    private final NoticePreferences preferences;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public Interruptions(NoticePreferences preferences, JdbcTemplate jdbc, Clock clock) {
        this.preferences = preferences;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * How many more may be sent today. Only one that got through has interrupted anybody, so one kept in
     * the app for want of a channel is not counted. With no brief on
     * there is nothing to hold one for, so there is no limit.
     */
    public int leftToday(Long userId) {
        var p = preferences.of(userId);
        if (!p.anyBriefOn()) {
            return Integer.MAX_VALUE;
        }
        Timestamp midnight = Timestamp.from(LocalDate.now(clock).atStartOfDay(clock.getZone()).toInstant());
        Integer sent = jdbc.queryForObject("""
            SELECT (SELECT count(*) FROM alert_event WHERE user_id = ? AND delivered AND fired_at >= ?)
                 + (SELECT count(*) FROM unusual_move_notice WHERE user_id = ? AND delivered AND sent_at >= ?)
            """, Integer.class, userId, midnight, userId, midnight);
        return p.alertCap() - (sent == null ? 0 : sent);
    }
}

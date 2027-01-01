package llc.feelingfroggy.finances.service;

import java.sql.Date;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Sends an unusual move on its own while the market is open (M13c): once a share a day, inside the cap that
 * price alerts have. One past the cap is not sent, and the next brief has it with the other prices.
 *
 * <p>With no channel set up it is kept in the app instead, still once a share a day. That interrupts nobody,
 * so the cap neither holds one back nor counts it. A channel set up later that day does not send it again.
 *
 * <p>Runs after a scheduled price refresh, so it only ever speaks of a price just asked for.
 */
@Service
public class UnusualMoveNotices {

    private static final Logger log = LoggerFactory.getLogger(UnusualMoveNotices.class);
    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final LocalTime OPENS = LocalTime.of(9, 30);
    private static final LocalTime CLOSES = LocalTime.of(16, 0);

    private final UnusualMoveService unusual;
    private final Interruptions interruptions;
    private final Notifier notifier;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final SymbolNames names;

    public UnusualMoveNotices(UnusualMoveService unusual, Interruptions interruptions, Notifier notifier,
                              JdbcTemplate jdbc, Clock clock, SymbolNames names) {
        this.names = names;
        this.unusual = unusual;
        this.interruptions = interruptions;
        this.notifier = notifier;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    private record Candidate(long securityId, UnusualMoveService.Verdict verdict) {
    }

    /** @return how many were sent; one only kept in the app is not */
    public int send(Long userId) {
        Instant now = Instant.now(clock);
        var there = now.atZone(NEW_YORK);
        if (there.getDayOfWeek() == DayOfWeek.SATURDAY || there.getDayOfWeek() == DayOfWeek.SUNDAY
                || there.toLocalTime().isBefore(OPENS) || !there.toLocalTime().isBefore(CLOSES)) {
            return 0;
        }
        boolean noChannel = !notifier.configured();
        int left = noChannel ? Integer.MAX_VALUE : interruptions.leftToday(userId);
        if (left <= 0) {
            return 0;
        }
        // A trade of this session, so a holiday and a share that has not traded today say nothing.
        OffsetDateTime opened = there.with(OPENS).toInstant().atOffset(ZoneOffset.UTC);
        List<Candidate> found = jdbc.queryForList("""
            SELECT f.security_id FROM v_followed_security f JOIN v_latest_quote q ON q.security_id = f.security_id
            WHERE f.user_id = ? AND q.close_date IS NULL AND q.as_of >= ? AND q.source <> 'fake'
              AND NOT EXISTS (SELECT 1 FROM unusual_move_notice n
                              WHERE n.security_id = f.security_id AND n.for_date = ?)
            """, Long.class, userId, opened, Date.valueOf(there.toLocalDate())).stream()
            .map(id -> new Candidate(id, unusual.of(id))).filter(c -> c.verdict().unusual())
            // The rarest first: there may not be room for all of them.
            .sorted(Comparator.comparingDouble(c -> (double) c.verdict().larger() / c.verdict().sessions())).toList();
        var known = found.isEmpty() ? null : names.known(userId);
        int sent = 0;
        for (Candidate c : found) {
            if (sent >= left) {
                break;
            }
            String says = known.firstInFull(c.verdict().says(), new HashSet<>());
            // Kept before it is sent, or a channel that keeps failing would be tried every five minutes.
            Long id = jdbc.queryForObject("""
                INSERT INTO unusual_move_notice (user_id, security_id, for_date, message, sent_at, no_channel)
                VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                """, Long.class, userId, c.securityId(), Date.valueOf(there.toLocalDate()), says,
                now.atOffset(ZoneOffset.UTC), noChannel);
            if (noChannel) {
                continue;
            }
            boolean delivered = true;
            String error = null;
            try {
                notifier.send("Unusual move", says);
            } catch (Notifier.NotificationFailed e) {
                delivered = e.reachedAnother();
                error = e.getMessage();
                log.warn("an unusual move was not delivered everywhere: {}", e.getMessage());
            }
            jdbc.update("UPDATE unusual_move_notice SET delivered = ?, delivery_error = ?, delivered_to = ? WHERE id = ?",
                delivered, error, error == null ? notifier.reached() : null, id);
            if (delivered) {
                sent++;
            }
        }
        return sent;
    }
}

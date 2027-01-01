package llc.feelingfroggy.finances.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every brief, and every price alert and unusual move said on its own, newest first, and which of them a
 * person has read (D-20). {@code v_brief_feed} is the one place they are put together and the one rule for
 * what is unread. Nothing here sends or deletes anything.
 */
@Service
public class BriefFeedService {

    /**
     * @param key "brief:12", "alert:5" or "move:7"
     * @param slot which of the day's three briefs, or null
     * @param outcome sent, kept_here, failed, held or nothing_new; see the view
     * @param deliveredTo the channels that took it, by name, when that was kept
     * @param briefedAt when a brief named this alert
     * @param names what the shares in it are called, for those the text has by ticker only
     */
    public record Entry(String key, String kind, Instant at, Integer slot, LocalTime slotTime, boolean manual,
                        String symbol, String body, String outcome, String deliveredTo, String deliveryError,
                        Instant briefedAt, boolean unread, List<SymbolNames.Name> names) {
    }

    /** A page of it. {@code total} and {@code unread} are of all there is, never of the page. */
    public record Feed(List<Entry> entries, long total, long unread, Instant newestBriefAt, boolean more) {
    }

    /** @param newest the newest one nobody has read, or null */
    public record Unread(long count, Entry newest) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final SymbolNames names;

    public BriefFeedService(JdbcTemplate jdbc, Clock clock, SymbolNames names) {
        this.names = names;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public boolean exists(Long userId, String key) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM v_brief_feed WHERE user_id = ? AND entry_key = ?)", Boolean.class,
            userId, key));
    }

    /** @param before the key of the last one already shown, or null for the newest */
    public Feed feed(Long userId, String before, int size) {
        int limit = Math.min(Math.max(size, 1), 100);
        var known = names.known(userId);
        // One more than asked for says whether there are older ones.
        List<Entry> found = jdbc.query("""
            SELECT * FROM v_brief_feed WHERE user_id = ?
              AND (?::text IS NULL OR (said_at, entry_key) <
                  (SELECT b.said_at, b.entry_key FROM v_brief_feed b WHERE b.user_id = ? AND b.entry_key = ?))
            ORDER BY said_at DESC, entry_key DESC LIMIT ?
            """, (rs, i) -> entry(rs, known), userId, before, userId, before, limit + 1);
        return jdbc.queryForObject("""
            SELECT count(*) AS total, count(*) FILTER (WHERE unread) AS unread,
                   max(said_at) FILTER (WHERE kind = 'brief') AS newest_brief
            FROM v_brief_feed WHERE user_id = ?
            """,
            (rs, i) -> new Feed(found.subList(0, Math.min(limit, found.size())), rs.getLong("total"),
                rs.getLong("unread"), instant(rs, "newest_brief"), found.size() > limit),
            userId);
    }

    public Unread unread(Long userId) {
        var known = names.known(userId);
        Long count = jdbc.queryForObject("SELECT count(*) FROM v_brief_feed WHERE user_id = ? AND unread",
            Long.class, userId);
        return new Unread(count == null ? 0 : count, jdbc.query("""
            SELECT * FROM v_brief_feed WHERE user_id = ? AND unread
            ORDER BY said_at DESC, entry_key DESC LIMIT 1
            """, (rs, i) -> entry(rs, known), userId).stream().findFirst().orElse(null));
    }

    /** Somebody opened it. The first time is the one that is kept. */
    @Transactional
    public void read(Long userId, String key) {
        mark(userId, "entry_key = ?", key);
    }

    /** All of them up to this one. What came in after it has not been on anybody's screen, and stays unread. */
    @Transactional
    public void readThrough(Long userId, String key) {
        mark(userId, """
            (said_at, entry_key) <=
                (SELECT b.said_at, b.entry_key FROM v_brief_feed b WHERE b.user_id = f.user_id AND b.entry_key = ?)
            """, key);
    }

    private void mark(Long userId, String which, String key) {
        Timestamp now = Timestamp.from(Instant.now(clock));
        for (String[] kind : new String[][] {
                {"brief", "digest_run"}, {"alert", "alert_event"}, {"move", "unusual_move_notice"}}) {
            jdbc.update("UPDATE " + kind[1] + " SET read_at = ? WHERE read_at IS NULL AND id IN "
                + "(SELECT f.source_id FROM v_brief_feed f WHERE f.user_id = ? AND f.kind = ? AND f.unread AND "
                + which + ")", now, userId, kind[0], key);
        }
    }

    private static Entry entry(ResultSet rs, SymbolNames.Known known) throws SQLException {
        String symbol = rs.getString("symbol");
        // An alert and an unusual move keep whose they are. A brief is text, so its shares are looked for in it.
        var left = known.leftOut(rs.getString("body")).stream().filter(n -> symbol == null || n.symbol().equals(symbol))
            .toList();
        return new Entry(rs.getString("entry_key"), rs.getString("kind"), instant(rs, "said_at"),
            rs.getObject("slot", Integer.class), rs.getObject("slot_time", LocalTime.class), rs.getBoolean("manual"),
            symbol, rs.getString("body"), rs.getString("outcome"), rs.getString("delivered_to"),
            rs.getString("delivery_error"), instant(rs, "briefed_at"), rs.getBoolean("unread"), left);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var at = rs.getObject(column, OffsetDateTime.class);
        return at == null ? null : at.toInstant();
    }
}

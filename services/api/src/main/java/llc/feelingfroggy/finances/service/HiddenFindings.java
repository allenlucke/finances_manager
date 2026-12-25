package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * "Seen, hide this", remembered for exactly as long as it is the same finding (D-20).
 *
 * <p>A finding has a key made of its kind and what it is about, and never of its sentence: a
 * sentence says "113 days" today and "114 days" tomorrow. What the person saw is kept beside the
 * key, and {@link #covers} is the one rule for whether what is found now is still that.
 */
@Service
public class HiddenFindings {

    private static final int NOTE_LIMIT = 300;

    /**
     * What a finding is, apart from its wording.
     *
     * @param key      its kind and its subject
     * @param severity a finding that has become more severe is always shown again
     * @param facts    what it rests on; one that was not there when it was hidden brings it back,
     *                 and one that has gone does not
     * @param size     how bad it is, larger being worse; null when that is not a matter of degree
     * @param slack    how much worse it may get and still be the same finding
     */
    public record Finding(String key, String severity, Set<String> facts, BigDecimal size, BigDecimal slack) {

        static Finding of(String key, String severity, Object... facts) {
            return sized(key, severity, null, null, facts);
        }

        static Finding sized(String key, String severity, BigDecimal size, BigDecimal slack, Object... facts) {
            var said = new TreeSet<String>();
            for (Object fact : facts) {
                said.add(String.valueOf(fact).replace('\n', ' '));
            }
            return new Finding(key, severity, said, size, slack);
        }

        static Finding of(String key, String severity, Collection<String> facts) {
            return of(key, severity, facts.toArray());
        }
    }

    /** One thing a person hid: what it said then, why, who and when. */
    public record Hiding(String key, String said, String severity, Set<String> facts, BigDecimal size,
                         String note, String hiddenBy, Instant hiddenAt) {

        boolean covers(Finding now) {
            return HiddenFindings.covers(this, now);
        }
    }

    private final JdbcTemplate jdbc;

    public HiddenFindings(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static boolean covers(Hiding hidden, Finding now) {
        if (rank(now.severity()) > rank(hidden.severity()) || !hidden.facts().containsAll(now.facts())) {
            return false;
        }
        if (now.size() == null) {
            return true;
        }
        BigDecimal slack = now.slack() == null ? BigDecimal.ZERO : now.slack();
        return hidden.size() != null && now.size().compareTo(hidden.size().add(slack)) <= 0;
    }

    private static int rank(String severity) {
        return switch (severity) {
            case "high" -> 2;
            case "medium" -> 1;
            default -> 0;
        };
    }

    /** Everything hidden and not brought back, by key, whether or not it is still being found. */
    public Map<String, Hiding> active(Long userId) {
        var found = new HashMap<String, Hiding>();
        jdbc.query("""
            SELECT item_key, said, severity, facts, size, note, hidden_by, hidden_at
            FROM hidden_finding WHERE user_id = ? AND ended_at IS NULL
            """,
            rs -> {
                String facts = rs.getString("facts");
                found.put(rs.getString("item_key"), new Hiding(rs.getString("item_key"), rs.getString("said"),
                    rs.getString("severity"), facts.isEmpty() ? Set.of() : Set.copyOf(List.of(facts.split("\n"))),
                    rs.getBigDecimal("size"), rs.getString("note"), rs.getString("hidden_by"),
                    rs.getObject("hidden_at", OffsetDateTime.class).toInstant()));
            }, userId);
        return found;
    }

    @Transactional
    public void hide(Long userId, Finding finding, String said, String note, String by) {
        String kept = note == null || note.isBlank() ? null : note.strip();
        if (kept != null && kept.length() > NOTE_LIMIT) {
            throw new DomainRuleViolation("A note is at most " + NOTE_LIMIT + " characters.");
        }
        end(userId, finding.key(), by);
        jdbc.update("""
            INSERT INTO hidden_finding (user_id, item_key, said, severity, facts, size, note, hidden_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            userId, finding.key(), said, finding.severity(), String.join("\n", finding.facts()), finding.size(), kept, by);
    }

    /** Shown again. The row stays, with who ended it and when. */
    @Transactional
    public void bringBack(Long userId, String key, String by) {
        if (end(userId, key, by) == 0) {
            throw new DomainRuleViolation("That is not hidden.");
        }
    }

    private int end(Long userId, String key, String by) {
        return jdbc.update("""
            UPDATE hidden_finding SET ended_at = now(), ended_by = ?
            WHERE user_id = ? AND item_key = ? AND ended_at IS NULL
            """, by, userId, key);
    }
}

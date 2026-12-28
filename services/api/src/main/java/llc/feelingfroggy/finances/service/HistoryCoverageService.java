package llc.feelingfroggy.finances.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import llc.feelingfroggy.finances.ai.ParseResult.Coverage;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Which days an account's brokerage histories speak for ({@code history_coverage}, V30), and the
 * stretches between them that none does.
 *
 * <p>A gap is a caution and never a stop: the walk back through a history goes on across it, because
 * nothing may have happened then. A quiet stretch inside one file is not a gap. Nor is one a person
 * said was quiet ({@code quiet_stretch}, V40), until they take that back.
 */
@Service
public class HistoryCoverageService {

    /** A file's ends are often its first and last rows, and a week without one is ordinary. */
    static final int LONGEST_QUIET = 7;

    private final JdbcTemplate jdbc;

    public HistoryCoverageService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record Range(long accountId, LocalDate first, LocalDate last, boolean stated) {
    }

    /**
     * Days between two files that neither covers, first and last included.
     *
     * @param stated both files give their own range, so the days are missing for certain
     */
    public record Gap(LocalDate from, LocalDate to, boolean stated) {

        /** "Jan 6, 2026 to Feb 2, 2026". */
        public String days() {
            return Dates.date(from) + " to " + Dates.date(to);
        }

        /** What a person should make of it, and how to settle it. */
        public String advice() {
            return (stated ? "Anything that happened then is missing."
                : "Those files do not state a range, so it may only have been quiet.")
                + " If you have a history for those days, import it.";
        }
    }

    /** One gap as a person reads it, and what it takes to answer it. */
    public record NamedGap(Long accountId, String accountName, LocalDate from, LocalDate to, String note) {
        static NamedGap of(Long accountId, String accountName, Gap gap, String note) {
            return new NamedGap(accountId, accountName, gap.from(), gap.to(), note);
        }
    }

    /** @param saidBy {@code person} or {@code assistant} */
    public record Quiet(Long id, Long accountId, String accountName, LocalDate from, LocalDate to, String note,
                        String saidBy, Instant saidAt) {
    }

    public void record(Long userId, Long batchId, Collection<Long> accountIds, Coverage covers) {
        for (Long account : accountIds) {
            jdbc.update("""
                INSERT INTO history_coverage (user_id, account_id, import_batch_id, first_day, last_day, stated)
                VALUES (?, ?, ?, ?, ?, ?)
                """, userId, account, batchId, covers.firstDay(), covers.lastDay(), covers.stated());
        }
    }

    /** Oldest first, by account. An account whose files leave no gap is not in it. */
    public Map<Long, List<Gap>> gaps(Long userId) {
        var gaps = new TreeMap<Long, List<Gap>>();
        Range reached = null;
        for (Range next : jdbc.query("""
                SELECT account_id, first_day, last_day, stated FROM history_coverage
                WHERE user_id = ? ORDER BY account_id, first_day, last_day, stated
                """, (rs, i) -> new Range(rs.getLong("account_id"), rs.getObject("first_day", LocalDate.class),
                    rs.getObject("last_day", LocalDate.class), rs.getBoolean("stated")), userId)) {
            if (reached == null || reached.accountId() != next.accountId()) {
                reached = next;
                continue;
            }
            if (ChronoUnit.DAYS.between(reached.last(), next.first()) - 1 > LONGEST_QUIET) {
                gaps.computeIfAbsent(next.accountId(), k -> new ArrayList<>()).add(new Gap(
                    reached.last().plusDays(1), next.first().minusDays(1), reached.stated() && next.stated()));
            }
            if (next.last().isAfter(reached.last()) || (next.last().equals(reached.last()) && next.stated())) {
                reached = next;
            }
        }
        return withoutQuiet(userId, gaps);
    }

    /** Each gap less what was said to be quiet in it. What is left is held to the same week. */
    private Map<Long, List<Gap>> withoutQuiet(Long userId, Map<Long, List<Gap>> gaps) {
        // By their first days, so each cut leaves what is before it finished with.
        for (Quiet quiet : quiet(userId, null).stream().sorted(Comparator.comparing(Quiet::from)).toList()) {
            var left = new ArrayList<Gap>();
            for (Gap gap : gaps.getOrDefault(quiet.accountId(), List.of())) {
                if (quiet.to().isBefore(gap.from()) || quiet.from().isAfter(gap.to())) {
                    left.add(gap);
                    continue;
                }
                Stream.of(new Gap(gap.from(), quiet.from().minusDays(1), gap.stated()),
                        new Gap(quiet.to().plusDays(1), gap.to(), gap.stated()))
                    .filter(part -> ChronoUnit.DAYS.between(part.from(), part.to()) + 1 > LONGEST_QUIET)
                    .forEach(left::add);
            }
            if (left.isEmpty()) {
                gaps.remove(quiet.accountId());
            } else {
                gaps.put(quiet.accountId(), left);
            }
        }
        return gaps;
    }

    /** What was said and not taken back, by account and then by day. Null for every account. */
    @Transactional(readOnly = true)
    public List<Quiet> quiet(Long userId, Long accountId) {
        return jdbc.query("""
            SELECT q.id, q.account_id, a.name, q.first_day, q.last_day, q.note, q.said_by, q.said_at
            FROM quiet_stretch q JOIN account a ON a.id = q.account_id
            WHERE q.user_id = ? AND q.undone_at IS NULL AND (?::bigint IS NULL OR q.account_id = ?)
            ORDER BY a.name, q.account_id, q.first_day, q.id
            """,
            (rs, i) -> new Quiet(rs.getLong("id"), rs.getLong("account_id"), rs.getString("name"),
                rs.getObject("first_day", LocalDate.class), rs.getObject("last_day", LocalDate.class),
                rs.getString("note"), rs.getString("said_by"),
                rs.getObject("said_at", OffsetDateTime.class).toInstant()),
            userId, accountId, accountId);
    }

    /**
     * Takes somebody's word that nothing happened. Only for days inside a gap the app names, and never
     * against a record of something that did happen.
     */
    @Transactional
    public Quiet confirm(Long userId, Long accountId, LocalDate from, LocalDate to, String note, String saidBy) {
        String name = jdbc.queryForList("SELECT name FROM account WHERE id = ? AND user_id = ?", String.class,
            accountId, userId).stream().findFirst()
            .orElseThrow(() -> new DomainRuleViolation("There is no such account."));
        if (to.isBefore(from)) {
            throw new DomainRuleViolation("The last day is before the first.");
        }
        List<Gap> gaps = gaps(userId).getOrDefault(accountId, List.of());
        if (gaps.stream().noneMatch(gap -> !from.isBefore(gap.from()) && !to.isAfter(gap.to()))) {
            throw new DomainRuleViolation(Dates.date(from) + " to " + Dates.date(to) + " is not inside a gap between"
                + " the history files for " + name + ". " + (gaps.isEmpty() ? "They leave no gap."
                    : "What they do not cover is " + gaps.stream().map(Gap::days).collect(Collectors.joining(", and "))
                        + "."));
        }
        LocalDate happened = jdbc.queryForObject("""
            SELECT MIN(day) FROM (
                SELECT transaction_date AS day FROM v_transaction_resolved WHERE account_id = ?
                UNION ALL SELECT trade_date FROM security_movement WHERE account_id = ?) r
            WHERE day BETWEEN ? AND ?
            """, LocalDate.class, accountId, accountId, from, to);
        if (happened != null) {
            throw new DomainRuleViolation(name + " has something on record on " + Dates.date(happened)
                + ", so those days were not quiet.");
        }
        Long id = jdbc.queryForObject("""
            INSERT INTO quiet_stretch (user_id, account_id, first_day, last_day, note, said_by)
            VALUES (?, ?, ?, ?, ?, ?) RETURNING id
            """, Long.class, userId, accountId, from, to, note == null || note.isBlank() ? null : note.strip(), saidBy);
        return quiet(userId, accountId).stream().filter(q -> q.id().equals(id)).findFirst().orElseThrow();
    }

    /** False when there is no such stretch, or it was taken back already. */
    @Transactional
    public boolean undo(Long userId, Long id) {
        return jdbc.update("UPDATE quiet_stretch SET undone_at = now() WHERE id = ? AND user_id = ? AND undone_at IS NULL",
            id, userId) > 0;
    }
}

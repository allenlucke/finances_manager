package llc.feelingfroggy.finances.service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import llc.feelingfroggy.finances.ai.ParseResult.Coverage;
import llc.feelingfroggy.finances.domain.Dates;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Which days an account's brokerage histories speak for ({@code history_coverage}, V30), and the
 * stretches between them that none does.
 *
 * <p>A gap is a caution and never a stop: the walk back through a history goes on across it, because
 * nothing may have happened then. A quiet stretch inside one file is not a gap.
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
        return gaps;
    }
}

package llc.feelingfroggy.finances.service;

import java.time.LocalTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** When the briefs go out, how many alerts may interrupt between them, and what counts as stale (D-20). */
@Service
public class NoticePreferences {

    public static final int BRIEFS = 3;

    /**
     * One of the day's briefs.
     *
     * @param slot 1 to 3, which stays the same when its time is changed
     */
    public record Slot(int slot, LocalTime at, boolean on) {
    }

    /** @param alertCap price alerts sent on their own in a day; one past it waits for the next brief */
    public record Preferences(boolean digestEnabled, List<Slot> briefs, int staleAfterDays, int draftWaitHours,
                              boolean quietWhenEmpty, int alertCap) {

        public static final Preferences DEFAULT = new Preferences(true, List.of(
            new Slot(1, LocalTime.of(8, 30), true), new Slot(2, LocalTime.of(12, 0), true),
            new Slot(3, LocalTime.of(16, 30), true)), 35, 24, true, 3);

        public Optional<Slot> brief(int slot) {
            return briefs.stream().filter(b -> b.slot() == slot).findFirst();
        }

        /** Whether any brief goes out by itself. */
        public boolean anyBriefOn() {
            return digestEnabled && briefs.stream().anyMatch(Slot::on);
        }
    }

    private final JdbcTemplate jdbc;

    public NoticePreferences(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Preferences of(Long userId) {
        var rows = jdbc.query("""
            SELECT digest_enabled, digest_time, first_on, second_time, second_on, third_time, third_on,
                   stale_after_days, draft_wait_hours, quiet_when_empty, alert_cap
            FROM notice_preference WHERE user_id = ?
            """,
            (rs, i) -> new Preferences(rs.getBoolean("digest_enabled"), List.of(
                    new Slot(1, rs.getObject("digest_time", LocalTime.class), rs.getBoolean("first_on")),
                    new Slot(2, rs.getObject("second_time", LocalTime.class), rs.getBoolean("second_on")),
                    new Slot(3, rs.getObject("third_time", LocalTime.class), rs.getBoolean("third_on"))),
                rs.getInt("stale_after_days"), rs.getInt("draft_wait_hours"), rs.getBoolean("quiet_when_empty"),
                rs.getInt("alert_cap")),
            userId);
        return rows.isEmpty() ? Preferences.DEFAULT : rows.get(0);
    }

    @Transactional
    public Preferences save(Long userId, Preferences p) {
        if (p.staleAfterDays() < 1 || p.staleAfterDays() > 365) {
            throw new DomainRuleViolation("Stale after is between 1 and 365 days");
        }
        if (p.draftWaitHours() < 1 || p.draftWaitHours() > 720) {
            throw new DomainRuleViolation("Draft wait is between 1 and 720 hours");
        }
        if (p.alertCap() < 0 || p.alertCap() > 50) {
            throw new DomainRuleViolation("Price alerts sent on their own are between 0 and 50 a day");
        }
        var times = new HashSet<LocalTime>();
        for (Slot b : p.briefs()) {
            if (b.on() && !times.add(b.at())) {
                throw new DomainRuleViolation("Two briefs are set for " + Dates.time(b.at())
                    + ". Give one another time, or turn it off.");
            }
        }
        Slot first = p.brief(1).orElseThrow();
        Slot second = p.brief(2).orElseThrow();
        Slot third = p.brief(3).orElseThrow();
        jdbc.update("""
            INSERT INTO notice_preference (user_id, digest_enabled, digest_time, first_on, second_time, second_on,
                                           third_time, third_on, stale_after_days, draft_wait_hours,
                                           quiet_when_empty, alert_cap)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id) DO UPDATE SET digest_enabled = EXCLUDED.digest_enabled,
                digest_time = EXCLUDED.digest_time, first_on = EXCLUDED.first_on,
                second_time = EXCLUDED.second_time, second_on = EXCLUDED.second_on,
                third_time = EXCLUDED.third_time, third_on = EXCLUDED.third_on,
                stale_after_days = EXCLUDED.stale_after_days, draft_wait_hours = EXCLUDED.draft_wait_hours,
                quiet_when_empty = EXCLUDED.quiet_when_empty, alert_cap = EXCLUDED.alert_cap
            """,
            userId, p.digestEnabled(), first.at(), first.on(), second.at(), second.on(), third.at(), third.on(),
            p.staleAfterDays(), p.draftWaitHours(), p.quietWhenEmpty(), p.alertCap());
        return of(userId);
    }
}

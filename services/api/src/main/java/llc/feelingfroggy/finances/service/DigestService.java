package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.OptionTerms;
import llc.feelingfroggy.finances.domain.Reminder;
import llc.feelingfroggy.finances.repo.ReminderRepository;
import llc.feelingfroggy.finances.service.HiddenFindings.Finding;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What needs a look (M8, D-20).
 *
 * <p>Composed from what the system already knows — nothing here writes a ledger row or invents a
 * figure. Every item is a sentence with the number in it, and says where to go. The dashboard's card,
 * the MCP tool and the briefs ({@link BriefService}) all read this one list, so they never disagree.
 */
@Service
public class DigestService {

    private static final int ANOMALY_DAYS = 30;

    /** @param key what it is about, without the figures in its sentence: the handle to hide it by */
    public record Item(String kind, String severity, String text, String link, String key) {
    }

    /** An item the person has seen and hidden, and that is still the same finding. */
    public record HiddenItem(String kind, String severity, String text, String link, String key, String note,
                             String hiddenBy, Instant hiddenAt) {
    }

    /** An item with what it rests on, which decides how long hiding it lasts. */
    private record Found(Item item, Finding finding) {

        static Found of(String kind, String text, String link, Finding finding) {
            return new Found(new Item(kind, finding.severity(), text, link, finding.key()), finding);
        }
    }

    private final JdbcTemplate jdbc;
    private final ReminderRepository reminders;
    private final RecurringService recurring;
    private final NoticePreferences preferences;
    private final Clock clock;
    private final GivingService giving;
    private final RefreshService refresh;
    private final HiddenFindings hiddenFindings;
    private final StatementMatchService statements;
    private final PortfolioService portfolio;
    private final FilingService filings;

    public DigestService(JdbcTemplate jdbc, ReminderRepository reminders, RecurringService recurring,
                         NoticePreferences preferences, Clock clock, GivingService giving, RefreshService refresh,
                         HiddenFindings hiddenFindings, StatementMatchService statements,
                         PortfolioService portfolio, FilingService filings) {
        this.filings = filings;
        this.portfolio = portfolio;
        this.statements = statements;
        this.hiddenFindings = hiddenFindings;
        this.giving = giving;
        this.refresh = refresh;
        this.jdbc = jdbc;
        this.reminders = reminders;
        this.recurring = recurring;
        this.preferences = preferences;
        this.clock = clock;
    }

    // --- composing -------------------------------------------------------------------------

    /**
     * Everything that needs a look right now, worst first, without what the person has seen and
     * hidden. The dashboard, the MCP tool and the push all read this, so hiding a thing hides it
     * in all three.
     */
    public List<Item> compose(Long userId) {
        var hidden = hiddenFindings.active(userId);
        return find(userId).stream().filter(f -> !isHidden(hidden, f)).map(Found::item).toList();
    }

    /** What {@link #compose} left out. Something hidden that is no longer found is not here. */
    public List<HiddenItem> hidden(Long userId) {
        var hidden = hiddenFindings.active(userId);
        return find(userId).stream().filter(f -> isHidden(hidden, f)).map(f -> {
            Item i = f.item();
            var h = hidden.get(i.key());
            return new HiddenItem(i.kind(), i.severity(), i.text(), i.link(), i.key(), h.note(), h.hiddenBy(),
                h.hiddenAt());
        }).toList();
    }

    private static boolean isHidden(Map<String, HiddenFindings.Hiding> hidden, Found found) {
        var h = hidden.get(found.finding().key());
        return h != null && h.covers(found.finding());
    }

    /** "Seen, hide this", for a line of this list or an older one under Looks wrong on Cash flow. */
    @Transactional
    public void hide(Long userId, String key, String note, String by) {
        var found = new ArrayList<>(find(userId));
        recurring.report(userId, 7).anomalies().forEach(a -> found.add(anomaly(a)));
        Found f = found.stream().filter(x -> x.item().key().equals(key)).findFirst()
            .orElseThrow(() -> new DomainRuleViolation("That is no longer on the list, so there is nothing to hide."));
        hiddenFindings.hide(userId, f.finding(), f.item().text(), note, by);
    }

    public void bringBack(Long userId, String key, String by) {
        hiddenFindings.bringBack(userId, key, by);
    }

    /*
     * Each kind below gives its finding a key and says, where it is made, what makes it a different
     * one. A finding that has become more severe always comes back; see HiddenFindings.covers.
     */
    private List<Found> find(Long userId) {
        var p = preferences.of(userId);
        LocalDate today = LocalDate.now(clock);
        Instant now = Instant.now(clock);
        var items = new ArrayList<Found>();
        items.addAll(mismatchedStatements(userId));
        items.addAll(troubledOrders(userId, now, p));
        items.addAll(dueReminders(userId, today));
        items.addAll(overBudget(userId, today));
        items.addAll(staleAccounts(userId, today, p));
        items.addAll(undeliveredAlerts(userId, now));
        items.addAll(strategiesInTrouble(userId));
        items.addAll(cashflow(userId));
        items.addAll(filings(userId));
        // Comes back when an account that was not due then is due now, or one was brought up to date
        // and is due again. The same accounts a day later are the same finding.
        refresh.reminder(userId).ifPresent(plan -> items.add(Found.of("refresh", plan.summary(), "/new-files",
            Finding.of("refresh", "low", plan.accounts().stream().filter(RefreshService.AccountStatus::due)
                .map(a -> a.accountId() + " since " + a.lastChecked()).toList()))));
        // Comes back when another month has closed, or when it is short by over a tenth more.
        giving.shortfall(userId).ifPresent(s -> items.add(Found.of("giving", s.text(), "/tithing",
            Finding.sized("giving", "low", s.shortBy(), s.shortBy().movePointLeft(1), s.through()))));
        items.addAll(concentrations(userId));
        items.addAll(waitingForACategory(userId));
        // Worst first. The sort is stable, so within one severity the order above stands.
        items.sort(java.util.Comparator.comparingInt(f -> rank(f.item().severity())));
        return items;
    }

    /**
     * One company that is a large part of the investments. Comes back when its share has grown by more than
     * two points, or has passed a quarter (which makes it medium). A newer positions file is not news.
     */
    private List<Found> concentrations(Long userId) {
        return portfolio.concentrations(userId).stream()
            .map(c -> Found.of("concentration", c.text(), "/investments",
                Finding.sized("concentration:" + c.securityId(), c.severity(), c.share(), PortfolioService.SLACK)))
            .toList();
    }

    /**
     * A company's filing that says something is wrong with it. Hidden, nothing brings it back: it is one
     * filing, and it does not change. Another is another item.
     */
    private List<Found> filings(Long userId) {
        return filings.serious(userId).stream()
            .map(f -> Found.of("filing", f.text(), "/markets/" + f.symbol(),
                Finding.of("filing:" + f.accessionNumber(), "medium")))
            .toList();
    }

    /** The review queue's size: rows in none of the spend figures until someone decides. */
    private List<Found> waitingForACategory(Long userId) {
        long[] counts = jdbc.queryForObject("""
            SELECT count(*), count(*) FILTER (WHERE set_aside), COALESCE(max(id), 0) FROM transaction
            WHERE user_id = ? AND deleted_at IS NULL AND category_id IS NULL AND is_transfer = false
            """, (rs, i) -> new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)}, userId);
        long n = counts == null ? 0 : counts[0];
        long aside = counts == null ? 0 : counts[1];
        if (n == 0) {
            return List.of();
        }
        // Set aside is still waiting, so it is still counted; it is said apart so that a number
        // that has not moved in a month does not hide the three rows that arrived yesterday.
        String text = (n == 1 ? "1 transaction needs a category" : n + " transactions need a category")
            + (aside == 0 ? "" : aside == n ? ", all set aside for later" : ", " + aside + " of them set aside for later");
        // Comes back when a row newer than any of these is waiting: ids only go up, so the highest
        // one waiting says so. The same rows, or fewer of them, are the same finding.
        return List.of(Found.of("review", text, "/import",
            Finding.sized("review", "low", BigDecimal.valueOf(counts[2]), BigDecimal.ZERO)));
    }

    /** What the ledger's rhythm says: a charge that stopped, a duplicate, a spike, the week ahead. */
    private List<Found> cashflow(Long userId) {
        var items = new ArrayList<Found>();
        RecurringService.Report report = recurring.report(userId, 7);
        // An anomaly is something to act on while it can still be disputed. One from last spring is
        // history: it stays on the Cashflow screen and leaves this list.
        LocalDate recent = LocalDate.now(clock).minusDays(ANOMALY_DAYS);
        for (var a : report.anomalies()) {
            if (!a.date().isBefore(recent)) {
                items.add(anomaly(a));
            }
        }
        for (var s : report.series()) {
            if (s.missing() != null) {
                items.add(Found.of("missing_charge", s.missing().text(), "/cashflow", s.missingFinding()));
            }
        }
        if (report.runwayWeeks() != null && report.runwayWeeks().compareTo(new BigDecimal("4")) < 0) {
            // Comes back when there is a week less of it, when it falls under two weeks (which makes it
            // high), or when a new month begins: being short of cash is worth hearing about again.
            // Size is weeks short of the four that are enough, so that larger is worse.
            items.add(Found.of("runway", "Cash on hand (" + dollars(report.liquidCash()) + ") covers about " + report.runwayWeeks().toPlainString()
                    + " weeks of recurring charges at " + dollars(report.monthlyRecurringOut()) + " a month", "/cashflow",
                Finding.sized("runway", report.runwayWeeks().compareTo(new BigDecimal("2")) < 0 ? "high" : "medium",
                    new BigDecimal("4").subtract(report.runwayWeeks()), BigDecimal.ONE,
                    LocalDate.now(clock).withDayOfMonth(1))));
        }
        if (!report.upcoming().isEmpty()) {
            long debits = report.upcoming().stream().filter(e -> "debit".equals(e.direction())).count();
            if (debits > 0) {
                // Comes back when a charge that was not among these comes within the week. Their total
                // moves as they are paid, and that is the same week.
                var due = report.series().stream()
                    .filter(s -> "debit".equals(s.direction())
                        && ("upcoming".equals(s.status()) || "on track".equals(s.status()))
                        && !s.nextExpected().isAfter(LocalDate.now(clock).plusDays(7)))
                    .map(s -> s.key() + " on " + s.nextExpected()).toList();
                items.add(Found.of("upcoming", debits + " recurring charge" + (debits == 1 ? "" : "s")
                    + " expected in the next 7 days, about " + dollars(report.expectedOut()), "/cashflow",
                    Finding.of("upcoming", "low", due)));
            }
        }
        return items;
    }

    /** The same rows for the same money; RecurringService.Anomaly.finding says so. */
    private static Found anomaly(RecurringService.Anomaly a) {
        return Found.of(a.kind(), a.text(), "/cashflow", a.finding());
    }

    /**
     * One no neighbour explains comes back when the difference is any other amount: every cent of it is a row
     * not found. An account's sentence about dates comes back when another statement is left over, or when
     * the ones left over differ by more. More statements that differ only by dates are the same finding.
     */
    private List<Found> mismatchedStatements(Long userId) {
        var items = new ArrayList<Found>();
        var report = statements.report(userId);
        for (var s : report.unmatched()) {
            items.add(Found.of("reconciliation",
                s.accountName() + ": the statement ending " + Dates.date(s.end()) + " disagrees with the ledger by "
                    + dollars(s.difference()),
                "/dashboard", Finding.of("reconciliation:" + s.id(), "high",
                    s.difference().stripTrailingZeros().toPlainString())));
        }
        for (var d : report.dated()) {
            items.add(Found.of("reconciliation", d.text(), "/dashboard",
                Finding.sized("reconciliation-dated:" + d.accountId(), "low", StatementMatchService.total(d.left()),
                    BigDecimal.ZERO, d.left().stream().map(StatementMatchService.Statement::id).toArray())));
        }
        return items;
    }

    /** Comes back when the order's status changes. The hours a draft has waited are the same wait. */
    private List<Found> troubledOrders(Long userId, Instant now, NoticePreferences.Preferences p) {
        var items = new ArrayList<Found>();
        Timestamp waitedSince = Timestamp.from(now.minus(Duration.ofHours(p.draftWaitHours())));
        items.addAll(jdbc.query("""
            SELECT o.id, o.status, o.side, o.quantity, s.symbol, o.venue, o.created_at, o.confirmed_at, o.last_error,
                   o.option_strike, o.option_kind
            FROM trade_order o JOIN security s ON s.id = o.security_id
            WHERE o.user_id = ? AND (
                  (o.status = 'draft' AND o.created_at < ?)
               OR (o.status = 'confirmed' AND o.venue = 'manual' AND o.confirmed_at < ?)
               OR (o.status IN ('failed', 'rejected') AND o.closed_at > ?))
            ORDER BY o.id
            """,
            (rs, i) -> {
                BigDecimal quantity = rs.getBigDecimal("quantity");
                String what = rs.getString("side") + " " + quantity.stripTrailingZeros().toPlainString() + " "
                    + (rs.getString("option_kind") == null ? rs.getString("symbol")
                        : OptionTerms.named(rs.getString("symbol"), rs.getBigDecimal("option_strike"),
                            rs.getString("option_kind"), quantity.compareTo(BigDecimal.ONE) > 0));
                String status = rs.getString("status");
                String text;
                if ("draft".equals(status)) {
                    long hours = Duration.between(rs.getObject("created_at", OffsetDateTime.class).toInstant(), now).toHours();
                    text = "Draft order #" + rs.getLong("id") + " (" + what + ") has waited " + hours + " hours for a decision";
                } else if ("confirmed".equals(status)) {
                    text = "Order #" + rs.getLong("id") + " (" + what + ") is confirmed for Fidelity but not marked placed";
                } else {
                    text = "Order #" + rs.getLong("id") + " (" + what + ") was " + status
                        + (rs.getString("last_error") == null ? "" : ": " + rs.getString("last_error"));
                }
                return Found.of("order", text, "/markets",
                    Finding.of("order:" + rs.getLong("id"), "draft".equals(status) ? "medium" : "high", status));
            },
            userId, waitedSince, waitedSince, Timestamp.from(now.minus(Duration.ofHours(24)))));
        return items;
    }

    /**
     * Comes back when it becomes overdue (which makes it high), or for its next occurrence. The days
     * left until it, or since, are the same reminder.
     */
    private List<Found> dueReminders(Long userId, LocalDate today) {
        var items = new ArrayList<Found>();
        for (Reminder r : reminders.findByUserIdAndActiveTrueOrderByDueOnAsc(userId)) {
            if (r.isDue(today)) {
                items.add(Found.of("reminder", r.describe(today), "/dashboard", Finding.of("reminder:" + r.getId(),
                    r.getDueOn().isBefore(today) ? "high" : "medium", r.getDueOn())));
            }
        }
        return items;
    }

    /**
     * Comes back in a new month, when the target is changed, or when it is over by a further quarter
     * of the target. One more small purchase in a month already over is the same finding.
     *
     * <p>A yearly target is over only when the calendar year is, never on one month, and a new month
     * of the same year is the same finding. One that builds up from year to year is over only when what
     * it carried in is spent as well.
     */
    private List<Found> overBudget(Long userId, LocalDate today) {
        return jdbc.query("""
            SELECT ledger_entity_id, category_id, month, category_name, year_target IS NOT NULL AS yearly,
                   year_carried_in IS NOT NULL AS fund,
                   COALESCE(year_target, target_amount) AS target, -COALESCE(year_remaining, remaining) AS over
            FROM v_spend_vs_target
            WHERE user_id = ? AND month = date_trunc('month', ?::date) AND category_kind = 'expense'
              AND COALESCE(year_remaining, remaining) < 0
            ORDER BY over DESC
            """,
            (rs, i) -> {
                boolean yearly = rs.getBoolean("yearly");
                BigDecimal target = rs.getBigDecimal("target");
                BigDecimal over = rs.getBigDecimal("over");
                LocalDate month = rs.getObject("month", LocalDate.class);
                return Found.of("budget",
                    rs.getBoolean("fund")
                        ? rs.getString("category_name") + ", which builds up from year to year, is overdrawn by "
                            + dollars(over)
                        : rs.getString("category_name") + " is " + dollars(over) + " over its " + dollars(target)
                            + (yearly ? " target for the year" : " target this month"),
                    "/budget", Finding.sized("budget:" + rs.getLong("ledger_entity_id") + ":" + rs.getLong("category_id"),
                        "medium", over, target.multiply(new BigDecimal("0.25")),
                        yearly ? "year " + month.getYear() : month, target));
            },
            userId, today);
    }

    /**
     * An account nothing has been brought in for in a long while. A file imported yesterday counts
     * even when it held nothing new: a savings account with no activity since September, loaded
     * yesterday, was reported as 113 days stale because only its last statement date was read.
     *
     * <p>Comes back when something was brought in and it has gone stale again. More days of the same
     * silence are the same finding, so an account that is finished with stays hidden.
     */
    private List<Found> staleAccounts(Long userId, LocalDate today, NoticePreferences.Preferences p) {
        return jdbc.query("""
            SELECT a.id, a.name,
                   GREATEST((SELECT max(period_end) FROM statement s WHERE s.account_id = a.id),
                            (SELECT max(as_of) FROM holding h WHERE h.account_id = a.id),
                            (SELECT max((b.completed_at AT TIME ZONE ?)::date) FROM import_batch b
                              WHERE b.account_id = a.id AND b.status = 'applied'),
                            (SELECT max((t.created_at AT TIME ZONE ?)::date) FROM transaction t
                              WHERE t.account_id = a.id AND t.source = 'file_import')) AS last_seen
            FROM account a
            WHERE a.user_id = ? AND a.is_active
            ORDER BY a.name
            """,
            (rs, i) -> {
                LocalDate lastSeen = rs.getObject("last_seen", LocalDate.class);
                if (lastSeen == null) {
                    return null;
                }
                long days = ChronoUnit.DAYS.between(lastSeen, today);
                if (days < p.staleAfterDays()) {
                    return null;
                }
                return Found.of("stale", rs.getString("name") + ": nothing imported since "
                    + Dates.date(lastSeen) + " (" + days + " days)", "/import",
                    Finding.of("stale:" + rs.getLong("id"), "low", lastSeen));
            },
            clock.getZone().getId(), clock.getZone().getId(), userId)
            .stream().filter(java.util.Objects::nonNull).toList();
    }

    /**
     * Comes back when another alert could not be delivered. One held for the next brief is not a failure, nor
     * is one kept here because no channel is set up.
     */
    private List<Found> undeliveredAlerts(Long userId, Instant now) {
        List<String> events = jdbc.queryForList("""
            SELECT id::text FROM alert_event
            WHERE user_id = ? AND delivered = false AND NOT held AND NOT no_channel AND fired_at > ?
            """, String.class, userId, Timestamp.from(now.minus(Duration.ofHours(24))));
        int count = events.size();
        if (count == 0) {
            return List.of();
        }
        return List.of(Found.of("alerts",
            count + " price alert" + (count == 1 ? "" : "s") + " fired in the last day but could not be delivered",
            "/markets", Finding.of("alerts", "low", events)));
    }

    /** Comes back when it cannot be evaluated for another reason. */
    private List<Found> strategiesInTrouble(Long userId) {
        return jdbc.query("""
            SELECT id, name, last_evaluation FROM strategy
            WHERE user_id = ? AND active AND last_evaluation LIKE 'could not evaluate%'
            ORDER BY name
            """,
            (rs, i) -> Found.of("strategy",
                "Strategy \"" + rs.getString("name") + "\" " + rs.getString("last_evaluation"), "/strategies",
                Finding.of("strategy:" + rs.getLong("id"), "medium", rs.getString("last_evaluation"))),
            userId);
    }

    // --- reminders -------------------------------------------------------------------------

    public List<Reminder> reminders(Long userId) {
        return reminders.findByUserIdOrderByActiveDescDueOnAsc(userId);
    }

    @Transactional
    public Reminder addReminder(Long userId, String title, String notes, LocalDate dueOn, String cadence,
                                Integer leadDays, BigDecimal amount) {
        return reminders.save(new Reminder(userId, title, notes, dueOn, cadence, leadDays, amount));
    }

    @Transactional
    public Reminder updateReminder(Long userId, Long id, Map<String, Object> ignored, String title, String notes,
                                   LocalDate dueOn, String cadence, Integer leadDays, BigDecimal amount,
                                   Boolean active) {
        var r = reminders.findByIdAndUserId(id, userId).orElseThrow(() -> new DomainRuleViolation("No such reminder"));
        r.update(title, notes, dueOn, cadence, leadDays, amount, active);
        return reminders.save(r);
    }

    @Transactional
    public Reminder completeReminder(Long userId, Long id) {
        var r = reminders.findByIdAndUserId(id, userId).orElseThrow(() -> new DomainRuleViolation("No such reminder"));
        r.complete(LocalDate.now(clock));
        return reminders.save(r);
    }

    /** Off the list and out of the push until tomorrow. */
    @Transactional
    public Reminder snoozeReminder(Long userId, Long id) {
        var r = reminders.findByIdAndUserId(id, userId).orElseThrow(() -> new DomainRuleViolation("No such reminder"));
        r.snooze(LocalDate.now(clock));
        return reminders.save(r);
    }

    @Transactional
    public void deleteReminder(Long userId, Long id) {
        reminders.delete(reminders.findByIdAndUserId(id, userId)
            .orElseThrow(() -> new DomainRuleViolation("No such reminder")));
    }

    private static String dollars(BigDecimal amount) {
        // With the thousands separator, as every screen writes money: "$1800.00" beside "$1,800.00"
        // on the same page read as two different habits.
        // The sign goes before the dollar sign: "-$1,311.00", never "$-1,311.00".
        return (amount.signum() < 0 ? "-$" : "$") + String.format(java.util.Locale.US, "%,.2f", amount.abs());
    }

    private static int rank(String severity) {
        return switch (severity) {
            case "high" -> 0;
            case "medium" -> 1;
            default -> 2;
        };
    }
}

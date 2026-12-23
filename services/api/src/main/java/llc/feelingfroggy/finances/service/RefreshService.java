package llc.feelingfroggy.finances.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * What to fetch next, and the words to ask for it (M11).
 *
 * <p>Nothing connects to a bank. Files arrive because a person, or a browser assistant working
 * for them, downloads them — and that only keeps happening if something says when it is due and
 * makes asking effortless. This works out, per account, when it was last brought up to date and
 * what to ask for now, and writes the request as one prompt to paste.
 *
 * <p><strong>"Last checked" is when something was last brought in, not the newest transaction.</strong>
 * A savings account with no activity since September that was imported yesterday is up to date;
 * judging it by its newest row would call it three months stale for ever.
 *
 * <p>The prompt's standing rules are fixed text, and two of them were learned the hard way: never
 * sign out (signing back in needs a code sent to someone else's phone), and get everything for a
 * site in one visit.
 */
@Service
public class RefreshService {

    /** Bank, card and brokerage accounts move every week; a loan or a retirement plan monthly. */
    static final int WEEKLY = 7;
    static final int MONTHLY = 30;
    /** Asked-for ranges reach back past the last check: late postings land there, and repeats are dropped on import. */
    static final int OVERLAP_DAYS = 7;

    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("MMMM d, uuuu", Locale.US);

    /**
     * @param lastChecked the last day anything was brought in for the account; null if never
     * @param daysSince   days since then; null if never
     * @param everyDays   how often this kind of account is worth checking
     * @param due         past that. An account nothing was ever brought in for is never due: it is
     *                    kept by hand, or its first import is the person's to start, and a weekly
     *                    line about it would never go away. It is still in the prompt.
     * @param ask         what to get for it, as one sentence of the prompt
     */
    public record AccountStatus(Long accountId, String name, String mask, String accountType,
                                LocalDate lastChecked, Long daysSince, int everyDays, boolean due, String ask) {
    }

    /** @param prompt null when there is nothing to fetch at all */
    public record Plan(boolean due, String summary, List<AccountStatus> accounts, String prompt) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RefreshService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Plan plan(Long userId) {
        LocalDate today = LocalDate.now(clock);
        String zone = clock.getZone().getId();
        // A house is worth what someone says it is; there is no file to fetch for it.
        List<AccountStatus> accounts = jdbc.query("""
            SELECT a.id, a.name, a.mask, a.account_type,
                   GREATEST(
                     (SELECT max((t.created_at AT TIME ZONE ?)::date) FROM transaction t
                       WHERE t.account_id = a.id AND t.source = 'file_import'),
                     (SELECT max((b.completed_at AT TIME ZONE ?)::date) FROM import_batch b
                       WHERE b.account_id = a.id AND b.status = 'applied'),
                     (SELECT max((s.created_at AT TIME ZONE ?)::date) FROM statement s WHERE s.account_id = a.id),
                     (SELECT max(h.as_of) FROM holding h WHERE h.account_id = a.id)) AS last_checked
            FROM account a
            WHERE a.user_id = ? AND a.is_active AND a.account_type <> 'property'
            ORDER BY a.name, a.id
            """,
            (rs, i) -> {
                LocalDate last = rs.getObject("last_checked", LocalDate.class);
                String type = rs.getString("account_type");
                int every = "loan".equals(type) || "retirement".equals(type) ? MONTHLY : WEEKLY;
                Long days = last == null ? null : ChronoUnit.DAYS.between(last, today);
                return new AccountStatus(rs.getLong("id"), rs.getString("name"), rs.getString("mask"), type,
                    last, days, every, days != null && days >= every,
                    ask(rs.getString("name"), rs.getString("mask"), type, last, today));
            },
            zone, zone, zone, userId);

        if (accounts.isEmpty()) {
            return new Plan(false, "There are no accounts to bring up to date.", accounts, null);
        }
        List<AccountStatus> overdue = accounts.stream().filter(AccountStatus::due).toList();
        return new Plan(!overdue.isEmpty(), summary(accounts, overdue), accounts, prompt(accounts, today));
    }

    /** The one line for "needs a look", or nothing when every account is inside its week or month. */
    public Optional<String> reminder(Long userId) {
        Plan plan = plan(userId);
        return plan.due() ? Optional.of(plan.summary()) : Optional.empty();
    }

    private static String summary(List<AccountStatus> accounts, List<AccountStatus> overdue) {
        if (overdue.isEmpty()) {
            return "Every account was brought up to date within its week or month.";
        }
        AccountStatus worst = overdue.stream()
            .max((x, y) -> Long.compare(x.daysSince(), y.daysSince())).orElseThrow();
        String count = overdue.size() == 1 ? "1 account is" : overdue.size() + " accounts are";
        return count + " due for new files: " + worst.name() + " was last brought up to date "
            + worst.daysSince() + " days ago. The request to paste is ready.";
    }

    private static String label(String name, String mask) {
        return mask == null || mask.isBlank() ? name : name + " (ending " + mask + ")";
    }

    private static String ask(String name, String mask, String type, LocalDate last, LocalDate today) {
        String since = last == null ? "as far back as the site offers"
            : "from " + last.minusDays(OVERLAP_DAYS).format(LONG_DATE);
        String who = label(name, mask);
        return switch (type) {
            case "loan" -> who + ": read the current principal balance and the date it is as of. No file is needed.";
            case "brokerage", "retirement" -> who + ": download the current positions as a CSV file, and the "
                + "account activity or history " + since + " through today as a CSV file.";
            default -> who + ": download the transactions " + since + " through today, as a QFX file if the "
                + "site offers one and otherwise CSV. Also read the current balance and its date.";
        };
    }

    private static String prompt(List<AccountStatus> accounts, LocalDate today) {
        var lines = new ArrayList<String>();
        lines.add("Please collect new financial files for me. Today is " + today.format(LONG_DATE) + ".");
        lines.add("");
        lines.add("Rules for the whole task:");
        lines.add("- Use the browser where I am already signed in, and open your own new tab for each site.");
        lines.add("- STAY SIGNED IN. Do not sign out of any site, and do not close tabs I already had open.");
        lines.add("- Look and download only. Do not move money or change any setting.");
        lines.add("- Do not type passwords, codes or account numbers. If a site asks you to sign in or "
            + "wants a code, stop there and tell me.");
        lines.add("- Get everything listed for a site in one visit, so no second sign-in is needed.");
        lines.add("- Save every file to my Downloads folder and leave it on this computer. Do not upload, "
            + "email or share anything.");
        lines.add("- Refer to accounts by their last four characters only.");
        lines.add("- If something cannot be found, say \"not found\" for it and carry on with the rest.");
        lines.add("");
        lines.add("What to get:");
        int n = 1;
        for (AccountStatus a : accounts) {
            lines.add(n++ + ". " + a.ask());
        }
        lines.add("");
        lines.add("When you are done, give me one list: for each account, the name of the file you saved "
            + "(or \"not found\"), the dates it covers, and any balance you read with its date.");
        return String.join("\n", lines);
    }
}

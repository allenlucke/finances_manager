package llc.feelingfroggy.finances.service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
     * @param ask         what to get for it, in one sentence; accounts at one site share an item in the prompt
     */
    public record AccountStatus(Long accountId, String name, String mask, String accountType,
                                LocalDate lastChecked, Long daysSince, int everyDays, boolean due, String ask) {
    }

    /** @param prompt null when there is nothing to fetch at all */
    public record Plan(boolean due, String summary, List<AccountStatus> accounts, String prompt) {
    }

    /** An account with the site its files come from, which only the prompt needs. */
    private record AtSite(AccountStatus account, String site) {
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
        List<AtSite> found = jdbc.query("""
            SELECT a.id, a.name, a.mask, a.account_type, i.name AS institution,
                   GREATEST(
                     (SELECT max((t.created_at AT TIME ZONE ?)::date) FROM transaction t
                       WHERE t.account_id = a.id AND t.source = 'file_import'),
                     (SELECT max((b.completed_at AT TIME ZONE ?)::date) FROM import_batch b
                       WHERE b.account_id = a.id AND b.status = 'applied'),
                     (SELECT max((s.created_at AT TIME ZONE ?)::date) FROM statement s WHERE s.account_id = a.id),
                     (SELECT max(h.as_of) FROM holding h WHERE h.account_id = a.id)) AS last_checked
            FROM account a
            LEFT JOIN institution i ON i.id = a.institution_id
            WHERE a.user_id = ? AND a.is_active AND a.account_type <> 'property'
            ORDER BY a.name, a.id
            """,
            (rs, i) -> {
                LocalDate last = rs.getObject("last_checked", LocalDate.class);
                String type = rs.getString("account_type");
                int every = "loan".equals(type) || "retirement".equals(type) ? MONTHLY : WEEKLY;
                Long days = last == null ? null : ChronoUnit.DAYS.between(last, today);
                var status = new AccountStatus(rs.getLong("id"), rs.getString("name"), rs.getString("mask"), type,
                    last, days, every, days != null && days >= every,
                    ask(rs.getString("name"), rs.getString("mask"), type, last, today));
                return new AtSite(status, site(status.name(), rs.getString("institution")));
            },
            zone, zone, zone, userId);
        List<AccountStatus> accounts = found.stream().map(AtSite::account).toList();

        if (accounts.isEmpty()) {
            return new Plan(false, "There are no accounts to bring up to date.", accounts, null);
        }
        List<AccountStatus> overdue = accounts.stream().filter(AccountStatus::due).toList();
        return new Plan(!overdue.isEmpty(), summary(accounts, overdue), accounts, prompt(found, today));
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

    private static String since(LocalDate last) {
        return last == null ? "as far back as the site offers"
            : "from " + last.minusDays(OVERLAP_DAYS).format(LONG_DATE);
    }

    private static String ask(String name, String mask, String type, LocalDate last, LocalDate today) {
        String since = since(last);
        String who = label(name, mask);
        return switch (type) {
            case "loan" -> who + ": read the current principal balance and the date it is as of. No file is needed.";
            case "brokerage", "retirement" -> who + ": download the current positions as a CSV file, and the "
                + "account activity or history " + since + " through today as a CSV file.";
            default -> who + ": download the transactions " + since + " through today, as a QFX file if the "
                + "site offers one and otherwise CSV. Also read the current balance and its date.";
        };
    }

    /** The institution when the account has one, otherwise the first word of its name. */
    private static String site(String name, String institution) {
        return institution != null && !institution.isBlank() ? institution.strip() : name.strip().split("\\s+")[0];
    }

    /** Accounts asked for in the same words. A brokerage and a retirement plan both give positions. */
    private static String askKind(String type) {
        return "retirement".equals(type) ? "brokerage" : "loan".equals(type) || "brokerage".equals(type) ? type : "bank";
    }

    /**
     * What to get, one item per site and kind of ask. A brokerage gives all its accounts in one
     * download, so a line each repeated the same sentence eight times. A site's items stay
     * together, because the rules say to get everything for a site in one visit.
     */
    private static List<String> items(List<AtSite> accounts) {
        var sites = new LinkedHashMap<String, Map<String, List<AtSite>>>();
        for (AtSite a : accounts) {
            sites.computeIfAbsent(a.site().toLowerCase(Locale.ROOT), k -> new LinkedHashMap<>())
                .computeIfAbsent(askKind(a.account().accountType()), k -> new ArrayList<>()).add(a);
        }
        return sites.values().stream().flatMap(kinds -> kinds.entrySet().stream())
            .map(e -> e.getValue().size() == 1 ? e.getValue().getFirst().account().ask()
                : groupAsk(e.getKey(), e.getValue()))
            .toList();
    }

    /**
     * One item for several accounts at a site. It asks from the earliest date any of them needs:
     * the overlap is dropped on import, and a missed week is not.
     */
    private static String groupAsk(String kind, List<AtSite> group) {
        String site = group.getFirst().site();
        var names = group.stream().map(a -> label(shortName(a.account().name(), site), a.account().mask())).toList();
        String who = " at " + site + ": " + String.join(", ", names.subList(0, names.size() - 1))
            + " and " + names.getLast() + ". ";
        boolean never = group.stream().anyMatch(a -> a.account().lastChecked() == null);
        String since = since(never ? null : group.stream().map(a -> a.account().lastChecked())
            .min(LocalDate::compareTo).orElseThrow());
        return switch (kind) {
            case "loan" -> "Loans" + who + "Read the current principal balance of each and the date it is as of. "
                + "No file is needed.";
            case "brokerage" -> holdingsWord(group) + who + "Download the current positions as a CSV file, and the "
                + "account activity or history " + since + " through today as a CSV file. "
                + "One file covering all of them is fine if the site offers it.";
            default -> "Accounts" + who + "Download the transactions of each " + since + " through today, as a QFX "
                + "file if the site offers one and otherwise CSV. One file covering all of them is fine if the site "
                + "offers it. Also read the current balance of each and its date.";
        };
    }

    private static String holdingsWord(List<AtSite> group) {
        long retirement = group.stream().filter(a -> "retirement".equals(a.account().accountType())).count();
        return retirement == 0 ? "Brokerage accounts"
            : retirement == group.size() ? "Retirement accounts" : "Brokerage and retirement accounts";
    }

    /** "Acme One" at Acme is "One": the site is already named once in the item. */
    private static String shortName(String name, String site) {
        String rest = name.strip();
        if (rest.length() > site.length() && rest.regionMatches(true, 0, site, 0, site.length())
                && !Character.isLetterOrDigit(rest.charAt(site.length()))) {
            String left = rest.substring(site.length()).replaceFirst("^[\\s:,\\-]+", "");
            return left.isEmpty() ? rest : left;
        }
        return rest;
    }

    private static String prompt(List<AtSite> accounts, LocalDate today) {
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
        for (String item : items(accounts)) {
            lines.add(n++ + ". " + item);
        }
        lines.add("");
        lines.add("When you are done, give me one list: for each account, the name of the file you saved "
            + "(or \"not found\"), the dates it covers, and any balance you read with its date.");
        return String.join("\n", lines);
    }
}

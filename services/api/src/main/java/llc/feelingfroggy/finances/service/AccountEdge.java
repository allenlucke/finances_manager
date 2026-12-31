package llc.feelingfroggy.finances.service;

import java.util.regex.Pattern;

/**
 * Whether a row of an investment account's history moved money over the account's edge, or only around
 * inside it. {@link PerformanceService} asks, because money put in is not something the account earned.
 *
 * <p>A dividend, interest, a fee, a tax held back at the source, a trade and a split are all inside: they
 * are part of how the account did. A deposit, a contribution, a match, a transfer, a withdrawal and
 * anything paid straight out of the account are across.
 *
 * <p>The file's own words decide, because nothing else on record does: {@code security_movement} keeps
 * what a row did to shares and cash and not why. The order below matters. A dividend from a company with
 * "Match" in its name is a dividend.
 */
final class AccountEdge {

    enum Side { ACROSS, INSIDE, UNKNOWN }

    private static final Pattern FEE = word("fees?");
    private static final Pattern SURELY_ACROSS = Pattern.compile("(?i)^\\s*transfer(red)?\\b|\\b(electronic funds transfer"
        + "|wire transfer|transfer of assets|debit card|direct (debit|deposit)|bill pay(ment)?|check (paid|received)"
        + "|contributions?|contr|deferrals?)\\b");
    private static final Pattern INSIDE = Pattern.compile("(?i)\\b(dividends?|interest|cap(ital)? gains?|reinvest\\w*"
        + "|foreign tax|expenses?|charges?|commissions?|in lieu|merger|spin-?off|split|redemption|redeemed|matured"
        + "|return of capital|royalty|bought|sold|buy|sell|purchased?|sale|realized"
        + "|expired|expiration|assigned|assignment|exercised?"
        + "|exchange[ds]?|revenue credits?|initial allocation|rebalanc\\w*|reallocat\\w*|adjust\\w*)\\b");
    private static final Pattern ACROSS = Pattern.compile("(?i)\\b(transfer\\w*|journal\\w*|deposit\\w*|withdr[ae]w\\w*"
        + "|rollover|match\\w*|conversion|acat|ach|employer|payroll|cash advance|tax withheld)\\b");
    private static final Pattern DISTRIBUTION = Pattern.compile("(?i)\\bdistr(ibutions?)?\\b");

    private AccountEdge() {
    }

    /** @param sign which way the money or the shares went: above zero is into the account */
    static Side of(String description, int sign) {
        String text = description == null ? "" : description;
        if (FEE.matcher(text).find()) {
            return Side.INSIDE;
        }
        if (SURELY_ACROSS.matcher(text).find()) {
            return Side.ACROSS;
        }
        if (INSIDE.matcher(text).find()) {
            return Side.INSIDE;
        }
        if (ACROSS.matcher(text).find()) {
            return Side.ACROSS;
        }
        if (DISTRIBUTION.matcher(text).find()) {
            // A fund pays one in. A retirement account pays one out.
            return sign < 0 ? Side.ACROSS : Side.INSIDE;
        }
        return Side.UNKNOWN;
    }

    private static Pattern word(String of) {
        return Pattern.compile("(?i)\\b" + of + "\\b");
    }
}

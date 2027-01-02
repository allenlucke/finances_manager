package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import llc.feelingfroggy.finances.ai.MarketDataClient.InsiderFiling;
import llc.feelingfroggy.finances.ai.MarketDataClient.InsiderTrade;

/**
 * Which insider filing is a purchase worth recording (M13l). The only place that says, and fixed before the
 * first one was recorded: a rule changed after looking at what came of it would measure nothing.
 */
final class InsiderPurchaseRules {

    static final BigDecimal LEAST_DOLLARS = new BigDecimal("250000");
    static final BigDecimal LEAST_PRICE = new BigDecimal("5.00");
    /** A company recorded this recently is not recorded again. */
    static final int DAYS_APART = 30;

    /** An exchange in front and brackets round it are taken off. Anything else that is not a ticker is none. */
    private static final Pattern TICKER = Pattern.compile(
        "(?:(?:NYSE|NASDAQ|NYSE AMERICAN|AMEX)\\s*:\\s*)?\\(?([A-Z][A-Z0-9]{0,5}(?:[.-][A-Z]{1,2})?)\\)?");

    private InsiderPurchaseRules() {
    }

    /**
     * @param verdict {@code recorded}, or the first rule it did not meet, as the database has them
     * @param dollars what was paid in all; null unless it is recorded
     */
    record Judged(String verdict, BigDecimal dollars, BigDecimal lowestPrice, String relationship) {

        private Judged(String verdict) {
            this(verdict, null, null, null);
        }

        boolean recorded() {
            return "recorded".equals(verdict);
        }
    }

    /** @param companyRecorded whether the same company was recorded in the {@value #DAYS_APART} days before */
    static Judged judge(InsiderFiling filing, boolean companyRecorded) {
        if (!"4".equals(filing.form())) {
            return new Judged("4/A".equals(filing.form()) ? "amendment" : "unreadable");
        }
        if (filing.safeOwners().size() != 1) {
            return new Judged("owners");
        }
        var owner = filing.safeOwners().getFirst();
        if (!owner.officer() && !owner.director()) {
            return new Judged("not_an_insider");
        }
        List<InsiderTrade> bought = filing.safeTrades().stream()
            .filter(t -> "P".equals(t.code()) && Boolean.TRUE.equals(t.acquired())).toList();
        if (bought.isEmpty()) {
            return new Judged("no_purchase");
        }
        // A price that is only in a footnote leaves the total unknown, and an unknown is not guessed at.
        if (filing.issuerCik() == null || bought.stream().anyMatch(t -> !above0(t.shares()) || !above0(t.price()))) {
            return new Judged("not_priced");
        }
        BigDecimal dollars = bought.stream().map(t -> t.shares().multiply(t.price()))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal lowest = bought.stream().map(InsiderTrade::price).min(BigDecimal::compareTo).orElseThrow();
        if (dollars.compareTo(LEAST_DOLLARS) < 0) {
            return new Judged("too_small");
        }
        if (lowest.compareTo(LEAST_PRICE) < 0) {
            return new Judged("low_price");
        }
        if (companyRecorded) {
            return new Judged("company_repeated");
        }
        return new Judged("recorded", dollars, lowest, owner.officer() && owner.director() ? "officer and director"
            : owner.officer() ? "officer" : "director");
    }

    private static boolean above0(BigDecimal n) {
        return n != null && n.signum() > 0;
    }

    /** What to ask a price with, or null when the filing names nothing that is a ticker. */
    static String ticker(String written) {
        String said = written == null ? "" : written.strip().toUpperCase(Locale.ROOT);
        var found = TICKER.matcher(said);
        if (!found.matches() || "NONE".equals(found.group(1))) {
            return null;
        }
        // The SEC writes a class of share with a dash, and the price source with a dot.
        return found.group(1).replace('-', '.');
    }
}

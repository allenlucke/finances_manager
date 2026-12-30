package llc.feelingfroggy.finances.domain;

import static llc.feelingfroggy.finances.domain.OptionTerms.dollars;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * What an option order means, in figures, before anybody confirms it (M13f). The one place any of it is
 * worked out. Costs the broker charges are not in it. It says what can happen, never how likely it is.
 *
 * @param premium the limit times the shares: taken in for a contract that is sold, paid for one bought back
 * @param obligation the strike times the shares; null for one bought back, which ends an obligation
 * @param breakEven the share's price at which the whole comes to nothing; null when what the shares cost is
 *     not known, and for one bought back
 * @param mostMade null when it is not known
 * @param mostLost for a put, when the share goes to nothing; null for the others
 */
public record OptionMeaning(BigDecimal shares, BigDecimal premium, BigDecimal obligation, BigDecimal breakEven,
                            BigDecimal mostMade, BigDecimal mostLost, List<String> says) {

    public static OptionMeaning of(TradeOrder order) {
        OptionTerms terms = order.getOption();
        if (terms == null) {
            return null;
        }
        BigDecimal shares = order.getQuantity().multiply(OptionTerms.SHARES);
        BigDecimal limit = order.getLimitPrice();
        String symbol = order.getSecurity().getSymbol();
        return switch (terms.intent()) {
            case OptionTerms.COVERED_CALL -> coveredCall(symbol, shares, limit, terms);
            case OptionTerms.CASH_SECURED_PUT -> securedPut(symbol, shares, limit, terms);
            default -> boughtBack(symbol, shares, limit, terms);
        };
    }

    private static OptionMeaning coveredCall(String symbol, BigDecimal shares, BigDecimal limit, OptionTerms terms) {
        BigDecimal premium = cents(limit.multiply(shares));
        BigDecimal obligation = cents(terms.strike().multiply(shares));
        var says = new ArrayList<String>();
        says.add(takenIn(premium, limit, shares));
        says.add("If " + symbol + " is above " + dollars(terms.strike()) + " on " + Dates.date(terms.expiresOn())
            + ", the " + count(shares) + " shares are sold at " + dollars(terms.strike()) + " each, "
            + dollars(obligation) + " in all, whatever the price is then.");
        says.add("The holder can take the shares at that price on any day before then too.");
        BigDecimal breakEven = null;
        BigDecimal most = null;
        if (terms.basis() == null) {
            says.add("The broker did not say what the shares cost, so the break-even and the most that can be made "
                + "are not known.");
        } else {
            breakEven = terms.basis().subtract(limit);
            most = cents(terms.strike().subtract(terms.basis()).multiply(shares).add(premium));
            says.add("The shares cost " + dollars(cents(terms.basis())) + " each in the paper account. With the "
                + "premium, the two together break even at " + dollars(cents(breakEven)) + " a share.");
            says.add(most.signum() >= 0
                ? "The most that can be made on the shares and the premium together is " + dollars(most)
                    + ", however high " + symbol + " goes."
                : "Sold at that strike, the shares and the premium together lose " + dollars(most.negate())
                    + ", and that is the best they can do.");
        }
        says.add("If " + symbol + " falls, the loss on the shares is still yours, less the premium.");
        return new OptionMeaning(shares, premium, obligation, breakEven, most, null, List.copyOf(says));
    }

    private static OptionMeaning securedPut(String symbol, BigDecimal shares, BigDecimal limit, OptionTerms terms) {
        BigDecimal premium = cents(limit.multiply(shares));
        BigDecimal obligation = cents(terms.strike().multiply(shares));
        BigDecimal breakEven = terms.strike().subtract(limit);
        BigDecimal lost = cents(breakEven.multiply(shares));
        return new OptionMeaning(shares, premium, obligation, breakEven, premium, lost, List.of(
            takenIn(premium, limit, shares),
            "If " + symbol + " is below " + dollars(terms.strike()) + " on " + Dates.date(terms.expiresOn())
                + ", you buy " + count(shares) + " shares at " + dollars(terms.strike()) + " each, "
                + dollars(obligation) + " in all, whatever the price is then.",
            "The holder can make you buy them at that price on any day before then too.",
            "With the premium, it breaks even at " + dollars(breakEven) + " a share.",
            "The most that can be made is the premium, " + dollars(premium) + ".",
            "The most that can be lost is " + dollars(lost) + ", if " + symbol + " goes to nothing."));
    }

    private static OptionMeaning boughtBack(String symbol, BigDecimal shares, BigDecimal limit, OptionTerms terms) {
        BigDecimal cost = cents(limit.multiply(shares));
        boolean several = shares.compareTo(OptionTerms.SHARES) > 0;
        var says = new ArrayList<String>();
        says.add("You pay at most " + dollars(cost) + ": " + dollars(limit) + " a share for " + count(shares)
            + " shares.");
        BigDecimal kept = null;
        if (terms.basis() != null) {
            BigDecimal taken = cents(terms.basis().multiply(shares));
            kept = taken.subtract(cost);
            says.add((several ? "They" : "It") + " brought in " + dollars(taken) + " when sold, so at this limit "
                + (kept.signum() < 0 ? "the two together lose " + dollars(kept.negate())
                    : "the two together make " + dollars(kept)) + ".");
        }
        says.add("Once " + (several ? "they are" : "it is") + " bought back, nothing more is owed on "
            + (several ? "them" : "it") + ".");
        return new OptionMeaning(shares, cost, null, null, null, null, List.copyOf(says));
    }

    private static String takenIn(BigDecimal premium, BigDecimal limit, BigDecimal shares) {
        return "You take in at least " + dollars(premium) + " if it fills: " + dollars(limit) + " a share for "
            + count(shares) + " shares.";
    }

    private static String count(BigDecimal shares) {
        return String.format(java.util.Locale.US, "%,d", shares.longValueExact());
    }

    private static BigDecimal cents(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_UP);
    }
}

package llc.feelingfroggy.finances.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Set;

/**
 * What an option order is about (M13f): one of two contracts that are sold with something behind them, or
 * one of those bought back. Nothing else can be written down.
 *
 * @param intent {@link #COVERED_CALL}, {@link #CASH_SECURED_PUT} or {@link #BUY_TO_CLOSE}
 * @param contract the contract's name at the broker, which must say the same as the three after it
 * @param basis for one share: what the shares behind a call cost in the paper account, or what was taken in
 *     for a contract being bought back; null when nobody said
 */
public record OptionTerms(String intent, String contract, LocalDate expiresOn, BigDecimal strike, String kind,
                          BigDecimal basis) {

    public static final String COVERED_CALL = "covered_call";
    public static final String CASH_SECURED_PUT = "cash_secured_put";
    public static final String BUY_TO_CLOSE = "buy_to_close";

    /** Shares in a contract. One changed by a merger or a split is refused before it gets here. */
    public static final BigDecimal SHARES = new BigDecimal(100);

    private static final DateTimeFormatter IN_A_NAME = DateTimeFormatter.ofPattern("uuMMdd", Locale.US);

    public static String sideOf(String intent) {
        return BUY_TO_CLOSE.equals(intent) ? "buy" : "sell";
    }

    /** Refuses anything that is not wholly one of the three. Everything but the contract's name. */
    public static void mustBeOneThing(String intent, LocalDate expiresOn, BigDecimal strike, String kind,
                                      String venue, String side, BigDecimal contracts, String orderType,
                                      BigDecimal limitPrice, String timeInForce) {
        if (intent == null || !Set.of(COVERED_CALL, CASH_SECURED_PUT, BUY_TO_CLOSE).contains(intent)) {
            throw new DomainRuleViolation("An option order here sells a covered call, sells a cash-secured put, "
                + "or buys back one that was sold. Nothing else can be written down.");
        }
        if (kind == null || !Set.of("call", "put").contains(kind)) {
            throw new DomainRuleViolation("An option is a call or a put");
        }
        if (COVERED_CALL.equals(intent) && !"call".equals(kind)) {
            throw new DomainRuleViolation("A covered call is a call. This says put.");
        }
        if (CASH_SECURED_PUT.equals(intent) && !"put".equals(kind)) {
            throw new DomainRuleViolation("A cash-secured put is a put. This says call.");
        }
        if (!sideOf(intent).equals(side)) {
            throw new DomainRuleViolation(BUY_TO_CLOSE.equals(intent)
                ? "Buying back is a buy. This says sell."
                : "A covered call and a cash-secured put are sold. This says buy.");
        }
        if (!"paper".equals(venue)) {
            throw new DomainRuleViolation("An option order goes to the paper broker only. A ticket carried by "
                + "hand is for shares.");
        }
        if (expiresOn == null) {
            throw new DomainRuleViolation("An option order needs the day the contract expires");
        }
        if (strike == null || strike.signum() <= 0) {
            throw new DomainRuleViolation("An option order needs a strike above zero");
        }
        if (contracts == null || contracts.signum() <= 0 || contracts.stripTrailingZeros().scale() > 0) {
            throw new DomainRuleViolation("Contracts are whole numbers, 1 or more. Each one is 100 shares.");
        }
        if (!"limit".equals(orderType)) {
            throw new DomainRuleViolation("An option order needs a limit price. The bid and ask here are "
                + "estimates and can be far apart, so a market order could fill a long way from them.");
        }
        if (limitPrice == null || limitPrice.signum() <= 0) {
            throw new DomainRuleViolation("An option order needs a limit price above zero: the premium for one "
                + "share.");
        }
        if (limitPrice.stripTrailingZeros().scale() > 2) {
            throw new DomainRuleViolation("The premium is in dollars and whole cents");
        }
        if (CASH_SECURED_PUT.equals(intent) && limitPrice.compareTo(strike) >= 0) {
            throw new DomainRuleViolation("The limit is the premium for one share, and a put is never worth as "
                + "much as its strike. " + dollars(limitPrice) + " is not below " + dollars(strike) + ".");
        }
        if (!"day".equals(timeInForce)) {
            throw new DomainRuleViolation("An option order is good for the day only");
        }
    }

    /** The name is what is sent and the rest is what a person restates, so the two must be one contract. */
    void mustNameItsContract(String symbol) {
        String expected = symbol.replaceAll("[.-]", "") + expiresOn.format(IN_A_NAME)
            + ("call".equals(kind) ? "C" : "P")
            + String.format(Locale.US, "%08d", strike.movePointRight(3).setScale(0, RoundingMode.DOWN).longValue());
        if (!expected.equals(contract) || strike.stripTrailingZeros().scale() > 3) {
            throw new DomainRuleViolation("The contract " + contract + " is not the " + named(symbol, false) + ".");
        }
    }

    public boolean opens() {
        return !BUY_TO_CLOSE.equals(intent);
    }

    /** "AAPL $350.00 call", or calls. */
    public static String named(String symbol, BigDecimal strike, String kind, boolean several) {
        return symbol + " " + dollars(strike) + " " + kind + (several ? "s" : "");
    }

    String named(String symbol, boolean several) {
        return named(symbol, strike, kind, several) + " that expire" + (several ? "" : "s") + " on "
            + Dates.date(expiresOn);
    }

    /** "$350.00", and "$2.125" when there are thousandths to say. */
    public static String dollars(BigDecimal amount) {
        BigDecimal size = amount.abs().stripTrailingZeros();
        int places = Math.max(2, Math.min(size.scale(), 4));
        return (amount.signum() < 0 ? "-$" : "$") + String.format(Locale.US, "%,." + places + "f", size);
    }
}

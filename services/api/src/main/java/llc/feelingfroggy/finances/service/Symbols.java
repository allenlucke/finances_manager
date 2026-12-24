package llc.feelingfroggy.finances.service;

import java.util.Locale;
import java.util.regex.Pattern;

/** What the text where a symbol should be is: a ticker, a crypto pair, a CUSIP, or a name. */
final class Symbols {

    private static final Pattern TICKER = Pattern.compile("^[A-Z0-9][A-Z0-9.\\-]{0,15}$");
    private static final Pattern CRYPTO = Pattern.compile("^[A-Z0-9]{2,10}/[A-Z]{3,4}$");
    private static final Pattern MONEY_FUND = Pattern.compile("^[A-Z]{3}XX$");
    private static final Pattern IN_BRACKETS = Pattern.compile("\\(([0-9A-Z]{9})\\)");

    private Symbols() {
    }

    /** What the closes endpoint takes. A holding in a positions file can be called anything. */
    static boolean askable(String symbol) {
        return TICKER.matcher(symbol).matches() || crypto(symbol);
    }

    static boolean crypto(String symbol) {
        return CRYPTO.matcher(symbol).matches();
    }

    /** A dollar a share, always. */
    static boolean moneyFund(String symbol) {
        return MONEY_FUND.matcher(symbol).matches();
    }

    /** Nine characters whose last is the check digit of the rest, so a word of nine letters is not one. */
    static boolean cusip(String text) {
        if (text == null || !text.matches("[0-9A-Z]{8}[0-9]")) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < 8; i++) {
            char c = text.charAt(i);
            int value = Character.isDigit(c) ? c - '0' : c - 'A' + 10;
            value *= i % 2 == 0 ? 1 : 2;
            sum += value / 10 + value % 10;
        }
        return (10 - sum % 10) % 10 == text.charAt(8) - '0';
    }

    /** The CUSIP a text has in brackets, or null. */
    static String cusipIn(String text) {
        if (text == null) {
            return null;
        }
        return IN_BRACKETS.matcher(text).results().map(m -> m.group(1)).filter(Symbols::cusip).findFirst().orElse(null);
    }

    /** As names are compared: upper case, single spaces. Null when there is nothing in it. */
    static String name(String text) {
        String name = text == null ? "" : text.strip().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        return name.isEmpty() ? null : name;
    }
}

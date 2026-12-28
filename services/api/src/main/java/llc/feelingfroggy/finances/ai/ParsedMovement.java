package llc.feelingfroggy.finances.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * What one row of a brokerage history did to the shares and the cash in its account. Mirrors
 * {@code finances_ai.models.ParsedMovement} field for field.
 *
 * @param quantity signed shares, in is positive; zero when none moved
 * @param cash signed; zero when shares moved in kind, whatever value the file put on them
 * @param statedValue the dollar figure beside shares that moved in kind; null when there is none
 * @param kind {@code trade}, {@code split}, {@code in_kind} or {@code cash}
 * @param readable false when the row moved something and its figures made no sense
 * @param accountKey null when the file names no account, and the row is the chosen account's
 * @param price what a share changed hands at; only from a history that lists it, and null otherwise
 * @param payDate the day the pay was, when shares were bought with it some days later
 * @param flow {@code put_in}, {@code income} or {@code fee}; null for a trade, or when the file does not say
 */
public record ParsedMovement(
    @JsonProperty("trade_date") LocalDate tradeDate,
    String description,
    String symbol,
    @JsonProperty("security_name") String securityName,
    BigDecimal quantity,
    BigDecimal cash,
    String kind,
    boolean readable,
    @JsonProperty("account_mask") String accountMask,
    @JsonProperty("account_key") String accountKey,
    @JsonProperty("legacy_account_key") String legacyAccountKey,
    @JsonProperty("account_name") String accountName,
    @JsonProperty("stated_value") BigDecimal statedValue,
    BigDecimal price,
    @JsonProperty("pay_date") LocalDate payDate,
    String flow) {

    public ParsedMovement(LocalDate tradeDate, String description, String symbol, String securityName,
                          BigDecimal quantity, BigDecimal cash, String kind, boolean readable, String accountMask,
                          String accountKey, String legacyAccountKey, String accountName, BigDecimal statedValue) {
        this(tradeDate, description, symbol, securityName, quantity, cash, kind, readable, accountMask, accountKey,
            legacyAccountKey, accountName, statedValue, null, null, null);
    }

    public ParsedMovement(LocalDate tradeDate, String description, String symbol, String securityName,
                          BigDecimal quantity, BigDecimal cash, String kind, boolean readable, String accountMask,
                          String accountKey, String legacyAccountKey, String accountName) {
        this(tradeDate, description, symbol, securityName, quantity, cash, kind, readable, accountMask, accountKey,
            legacyAccountKey, accountName, null);
    }

    public boolean carriesAccount() {
        return accountKey != null && !accountKey.isBlank();
    }

    /** What the row's dollars did to the account, with their sign: cash, or what shares in kind were worth. */
    public BigDecimal dollars() {
        return cash.signum() != 0 || statedValue == null ? cash
            : statedValue.multiply(BigDecimal.valueOf(quantity.signum()));
    }
}

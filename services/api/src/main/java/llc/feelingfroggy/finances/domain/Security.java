package llc.feelingfroggy.finances.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * An instrument — a stock, fund, money-market sweep or cash line.
 *
 * <p>Shared across accounts: the same index fund held in three accounts is one row here and three
 * {@link Holding}s. That is what makes "how much of this do I own in total" answerable.
 *
 * <p>Named {@code Security} after the financial instrument, which unavoidably collides with the
 * everyday sense of the word in a codebase that also has a {@code security} package. The package
 * qualifies it wherever both are in scope.
 */
@Entity
@Table(name = "security")
public class Security extends UserOwned {

    /** A pair as the price source and a broker both write one: BTC/USD. The coin's letters alone can
     * be a fund's ticker, so without the slash it is a share. */
    private static final Pattern CRYPTO = Pattern.compile("^[A-Z0-9]{2,10}/[A-Z]{3,4}$");

    private static final Set<String> SAYABLE = Set.of("equity", "etf", "mutual_fund", "bond", "crypto", "unknown");

    /** Ticker, with footnote markers already stripped — Fidelity writes {@code SPAXX**}. */
    @Column(name = "symbol", nullable = false, length = 32)
    private String symbol;

    @Column(name = "name", length = 255)
    private String name;

    @Column(name = "security_type", nullable = false, length = 20)
    private String securityType = "unknown";

    /**
     * Whether this is cash rather than an investment.
     *
     * <p>Decided by symbol, never by a positions export's {@code Type} column: that column carries
     * the account's registration (Cash or Margin), and reading it as "is this row cash" classified
     * AAPL as a cash holding. A bug invisible without a real file.
     */
    @Column(name = "is_cash", nullable = false)
    private boolean cash;

    /** Who said what {@link #securityType} is, {@code person} or {@code assistant}; null when nobody has (V46). */
    @Column(name = "type_said_by", length = 10)
    private String typeSaidBy;

    @Column(name = "type_said_at")
    private Instant typeSaidAt;

    protected Security() {
    }

    public Security(Long userId, String symbol, String name, String securityType, boolean cash) {
        super(userId);
        this.symbol = symbol;
        this.name = name;
        this.securityType = securityType == null ? "unknown" : securityType;
        this.cash = cash;
    }

    public static boolean isCrypto(String symbol) {
        return CRYPTO.matcher(symbol).matches();
    }

    public boolean isCrypto() {
        return isCrypto(symbol);
    }

    public String getSymbol() {
        return symbol;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getSecurityType() {
        return securityType;
    }

    /**
     * What somebody says it is, or {@code unknown} to take back what was said. Cash is not a matter of
     * opinion: the positions file decides it.
     */
    public void sayType(String type, String by, Instant at) {
        if (cash) {
            throw new DomainRuleViolation(symbol + " is cash, by its positions file. That is not something to say.");
        }
        if (type == null || !SAYABLE.contains(type)) {
            throw new DomainRuleViolation(
                "Say it is a company, an ETF, a mutual fund, a bond or crypto, or that it is not known.");
        }
        boolean takenBack = "unknown".equals(type);
        this.securityType = type;
        this.typeSaidBy = takenBack ? null : by;
        this.typeSaidAt = takenBack ? null : at;
    }

    public boolean isCash() {
        return cash;
    }

    public void setCash(boolean cash) {
        this.cash = cash;
    }
}

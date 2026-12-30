package llc.feelingfroggy.finances.service;

import static llc.feelingfroggy.finances.domain.OptionTerms.dollars;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException;
import llc.feelingfroggy.finances.ai.BrokerClient;
import llc.feelingfroggy.finances.ai.BrokerClient.BrokerOff;
import llc.feelingfroggy.finances.ai.BrokerClient.OptionContract;
import llc.feelingfroggy.finances.ai.BrokerClient.PaperAccount;
import llc.feelingfroggy.finances.ai.BrokerClient.PaperPosition;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.domain.Dates;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.OptionTerms;
import llc.feelingfroggy.finances.domain.Quote;
import llc.feelingfroggy.finances.domain.TradeOrder;
import llc.feelingfroggy.finances.repo.QuoteRepository;
import llc.feelingfroggy.finances.repo.SecurityRepository;
import llc.feelingfroggy.finances.repo.TradeOrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Options on paper (M13f): which contracts there are, whether the paper account can stand behind one, and
 * what became of those sold. {@link OrderService} has the order itself and every gate.
 *
 * <p>What stands behind a contract is only ever what the broker says the paper account has. The shares in
 * the person's positions files are at another broker, and nothing here reads them. These checks are a
 * courtesy, so a person hears a no before confirming; the broker's own checks are the control.
 *
 * <p>Nothing here has a transaction of its own. It runs in the order's, and a refusal must not undo that.
 */
@Service
public class OptionOrderService {

    private static final Logger log = LoggerFactory.getLogger(OptionOrderService.class);

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    /** The broker's level for selling a covered call or a cash-secured put. */
    private static final int LEVEL_NEEDED = 1;
    /** A fill this fresh may not be in the broker's positions yet, so nothing is said to be gone. */
    static final Duration SETTLES = Duration.ofMinutes(2);
    /** How long what became of a contract stays on the screen. */
    private static final int OUTCOME_DAYS = 30;

    /** The check could not be made. Nothing is known against the order. */
    public static class CouldNotCheck extends DomainRuleViolation {
        CouldNotCheck(String message) {
            super(message);
        }
    }

    private final TradeOrderRepository orders;
    private final SecurityRepository securities;
    private final QuoteRepository quotes;
    private final BrokerClient broker;
    private final MarketDataClient marketData;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public OptionOrderService(TradeOrderRepository orders, SecurityRepository securities, QuoteRepository quotes,
                              BrokerClient broker, MarketDataClient marketData, JdbcTemplate jdbc, Clock clock) {
        this.orders = orders;
        this.securities = securities;
        this.quotes = quotes;
        this.broker = broker;
        this.marketData = marketData;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    // ---------- before an order is written down, and again before it is sent ----------

    /**
     * Asks the broker about the contract and the account, and refuses with the figures.
     *
     * @param self the order being confirmed, which is not counted against itself; null for a new one
     * @return the terms with the contract's name and what the other side of the arithmetic cost a share
     */
    public OptionTerms check(Long userId, String symbol, String intent, LocalDate expiresOn, BigDecimal strike,
                             String kind, BigDecimal contracts, Long self) {
        boolean opens = !OptionTerms.BUY_TO_CLOSE.equals(intent);
        LocalDate today = LocalDate.now(clock.withZone(NEW_YORK));
        String one = OptionTerms.named(symbol, strike, kind, false) + " that expires on " + Dates.date(expiresOn);
        if (expiresOn.isBefore(today) || opens && expiresOn.equals(today)) {
            throw new DomainRuleViolation("The contract must expire on a day after today, and this one "
                + (expiresOn.equals(today) ? "expires today." : "expired on " + Dates.date(expiresOn) + "."));
        }
        OptionContract contract = ask(() -> broker.optionContract(symbol, kind, expiresOn, strike)).contract();
        if (contract == null) {
            throw new DomainRuleViolation("The broker has no " + one + ". Pick one from its list.");
        }
        if (!"active".equals(contract.status()) || !contract.tradable()) {
            throw new DomainRuleViolation("The " + one + " cannot be traded now. The broker lists it as "
                + ("active".equals(contract.status()) ? "not tradable." : contract.status() + "."));
        }
        if (contract.shares() != OptionTerms.SHARES.intValue()) {
            throw new DomainRuleViolation("One " + one + " is for " + contract.shares() + " shares, changed by a "
                + "merger or a split. Only contracts for 100 shares are handled here.");
        }
        PaperAccount account = ask(broker::paperAccount);
        List<TradeOrder> others = orders.findNotOver(userId).stream()
            .filter(o -> !o.getId().equals(self))
            .filter(o -> o.getOption() == null || !o.getOption().expiresOn().isBefore(today))
            .toList();
        BigDecimal basis = switch (intent) {
            case OptionTerms.COVERED_CALL -> {
                mayTradeOptions(account);
                yield covered(symbol, contracts, account, others);
            }
            case OptionTerms.CASH_SECURED_PUT -> {
                mayTradeOptions(account);
                secured(strike, contracts, account, others);
                yield null;
            }
            default -> soldHere(userId, contract.symbol(), one, contracts, account, others);
        };
        return new OptionTerms(intent, contract.symbol(), expiresOn, strike, kind, basis);
    }

    private static void mayTradeOptions(PaperAccount account) {
        if (account.optionsLevel() == null) {
            throw new CouldNotCheck("The broker did not say which options level the paper account has.");
        }
        if (account.optionsLevel() < LEVEL_NEEDED) {
            throw new DomainRuleViolation("The paper account's options level is " + account.optionsLevel()
                + ". Selling a covered call or a cash-secured put needs level " + LEVEL_NEEDED + ".");
        }
    }

    /**
     * Shares in the paper account that nothing else has a claim on.
     *
     * <p>What the broker calls available may or may not already leave out the shares behind calls that were
     * sold, and orders at work. So those are taken off what the account holds, never off what is available,
     * and the smaller of the two counts. Drafts and unsent orders are known only here and come off last.
     */
    private static BigDecimal covered(String symbol, BigDecimal contracts, PaperAccount account,
                                      List<TradeOrder> others) {
        PaperPosition shares = account.positions().stream()
            .filter(p -> p.root() == null && root(p.symbol()).equals(root(symbol)))
            .findFirst().orElse(null);
        BigDecimal held = shares == null ? BigDecimal.ZERO : shares.quantity().max(BigDecimal.ZERO);
        BigDecimal available = shares == null || shares.quantityAvailable() == null ? held
            : shares.quantityAvailable();
        BigDecimal atWork = BigDecimal.ZERO;
        BigDecimal unsent = BigDecimal.ZERO;
        for (PaperPosition p : account.positions()) {
            if (root(symbol).equals(p.root()) && "call".equals(p.kind()) && p.quantity().signum() < 0) {
                atWork = atWork.add(p.quantity().negate().multiply(OptionTerms.SHARES));
            }
        }
        for (TradeOrder other : others) {
            BigDecimal promised = sharesPromised(other, symbol);
            if (other.isOpen()) {
                atWork = atWork.add(promised);
            } else {
                unsent = unsent.add(promised);
            }
        }
        BigDecimal free = available.min(held.subtract(atWork)).subtract(unsent).max(BigDecimal.ZERO);
        BigDecimal needed = contracts.multiply(OptionTerms.SHARES);
        if (needed.compareTo(free) > 0) {
            throw new DomainRuleViolation(contracts(contracts) + (single(contracts) ? " needs " : " need ")
                + plain(needed) + " shares of " + symbol + " in the paper account, and it has " + plain(free)
                + " that are free." + (held.compareTo(free) > 0 ? " It holds " + plain(held)
                    + ", and the rest are promised to calls already sold or to other orders." : ""));
        }
        return shares.averageEntryPrice();
    }

    private static BigDecimal sharesPromised(TradeOrder order, String symbol) {
        if (!order.getSecurity().getSymbol().equals(symbol)) {
            return BigDecimal.ZERO;
        }
        if (order.getOption() == null) {
            return "sell".equals(order.getSide()) ? order.unfilled() : BigDecimal.ZERO;
        }
        return OptionTerms.COVERED_CALL.equals(order.getOption().intent())
            ? order.unfilled().multiply(OptionTerms.SHARES) : BigDecimal.ZERO;
    }

    private static void secured(BigDecimal strike, BigDecimal contracts, PaperAccount account,
                                List<TradeOrder> others) {
        if (account.optionsBuyingPower() == null) {
            throw new CouldNotCheck("The broker did not say how much options buying power the paper account has.");
        }
        BigDecimal setAside = others.stream()
            .filter(o -> o.getOption() != null && OptionTerms.CASH_SECURED_PUT.equals(o.getOption().intent()))
            .map(o -> o.getOption().strike().multiply(OptionTerms.SHARES).multiply(o.unfilled()))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal free = account.optionsBuyingPower().subtract(setAside).max(BigDecimal.ZERO);
        BigDecimal needed = strike.multiply(OptionTerms.SHARES).multiply(contracts);
        if (needed.compareTo(free) > 0) {
            throw new DomainRuleViolation(contracts(contracts) + (single(contracts) ? " needs " : " need ")
                + dollars(needed) + " set aside in the paper account, and it has "
                // Never rounded up to what was needed.
                + dollars(free.setScale(2, RoundingMode.DOWN)) + " free for options."
                + (setAside.signum() > 0 ? " Its options buying power is "
                    + dollars(account.optionsBuyingPower().setScale(2, RoundingMode.DOWN)) + ", and other puts "
                    + "written down here take " + dollars(setAside) + " of it." : ""));
        }
    }

    /** Never more than this app sold, never more than is still short, and not twice. */
    private BigDecimal soldHere(Long userId, String contract, String one, BigDecimal contracts,
                                PaperAccount account, List<TradeOrder> others) {
        Sold sold = sold(userId).stream().filter(s -> s.contract().equals(contract)).findFirst().orElse(null);
        if (sold == null) {
            throw new DomainRuleViolation("This app did not sell the " + one + ", so it does not buy it back.");
        }
        BigDecimal left = closable(sold, account, others);
        if (contracts.compareTo(left) > 0) {
            throw new DomainRuleViolation("There " + (single(left) ? "is " : "are ") + plain(left) + " of the "
                + one + " left to buy back, and this order is for " + plain(contracts)
                + ". Buying more than was sold would be a new purchase.");
        }
        return sold.takenInAShare();
    }

    private static BigDecimal closable(Sold sold, PaperAccount account, List<TradeOrder> others) {
        BigDecimal pending = others.stream()
            .filter(o -> o.getOption() != null && !o.getOption().opens()
                && o.getOption().contract().equals(sold.contract()))
            .map(TradeOrder::unfilled).reduce(BigDecimal.ZERO, BigDecimal::add);
        return sold.contracts().min(shortOf(sold.contract(), account)).subtract(pending).max(BigDecimal.ZERO);
    }

    private static BigDecimal shortOf(String contract, PaperAccount account) {
        return account.positions().stream()
            .filter(p -> p.symbol().equals(contract) && p.quantity().signum() < 0)
            .map(p -> p.quantity().negate()).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * One contract this app sold.
     *
     * @param contracts sold less bought back, by the fills
     * @param takenInAShare the average premium the sales filled at
     * @param unsettled an order for it is at the broker, or was filled a moment ago
     */
    private record Sold(String contract, String symbol, OptionTerms terms, BigDecimal contracts,
                        BigDecimal takenInAShare, boolean unsettled) {
    }

    private List<Sold> sold(Long userId) {
        Instant settled = Instant.now(clock).minus(SETTLES);
        var filled = orders.findFilledOptions(userId);
        var working = orders.findNotOver(userId).stream().filter(TradeOrder::isOpen).map(TradeOrder::brokerSymbol)
            .toList();
        var found = new ArrayList<Sold>();
        for (String contract : filled.stream().filter(o -> o.getOption().opens()).map(TradeOrder::brokerSymbol)
                .distinct().toList()) {
            BigDecimal net = BigDecimal.ZERO;
            BigDecimal opened = BigDecimal.ZERO;
            BigDecimal taken = BigDecimal.ZERO;
            boolean unsettled = working.contains(contract);
            TradeOrder first = null;
            for (TradeOrder o : filled) {
                if (!o.brokerSymbol().equals(contract)) {
                    continue;
                }
                unsettled |= o.getClosedAt() == null || o.getClosedAt().isAfter(settled);
                if (!o.getOption().opens()) {
                    net = net.subtract(o.getFilledQuantity());
                    continue;
                }
                first = first == null ? o : first;
                net = net.add(o.getFilledQuantity());
                if (o.getFilledAvgPrice() != null) {
                    opened = opened.add(o.getFilledQuantity());
                    taken = taken.add(o.getFilledQuantity().multiply(o.getFilledAvgPrice()));
                }
            }
            found.add(new Sold(contract, first.getSecurity().getSymbol(), first.getOption(), net,
                opened.signum() == 0 ? null : taken.divide(opened, 6, RoundingMode.HALF_UP), unsettled));
        }
        return found;
    }

    /** The broker's own words when it could not be asked, and never "it has none". */
    private static <T> T ask(Supplier<T> question) {
        try {
            return question.get();
        } catch (BrokerOff off) {
            throw new CouldNotCheck(off.getMessage());
        } catch (AiServiceException e) {
            String why = e.getMessage().strip();
            throw new CouldNotCheck("The paper broker could not be asked: " + why + (why.endsWith(".") ? "" : "."));
        }
    }

    // ---------- what became of the ones that were sold ----------

    /**
     * Holds what this app sold against what the broker says the paper account has, and writes down once
     * what is no longer there. It reports; it never says beforehand what will happen.
     */
    void notice(Long userId) {
        List<Sold> outstanding = sold(userId).stream().filter(s -> !s.unsettled())
            .filter(s -> expected(userId, s).signum() > 0).toList();
        if (outstanding.isEmpty()) {
            return;
        }
        PaperAccount account;
        try {
            account = broker.paperAccount();
        } catch (BrokerOff | AiServiceException e) {
            log.warn("asking for the paper positions failed: {}", e.getMessage());
            return;
        }
        for (Sold sold : outstanding) {
            BigDecimal gone = expected(userId, sold).subtract(shortOf(sold.contract(), account));
            if (gone.signum() > 0) {
                jdbc.update("""
                    INSERT INTO option_outcome (user_id, option_contract, contracts, noticed_at, note)
                    VALUES (?, ?, ?, ?, ?)
                    """, userId, sold.contract(), gone, Timestamp.from(Instant.now(clock)), became(sold, gone, account));
            }
        }
    }

    /** Sold, less bought back, less what is already written down as gone. */
    private BigDecimal expected(Long userId, Sold sold) {
        return sold.contracts().subtract(jdbc.queryForObject("""
            SELECT coalesce(sum(contracts), 0) FROM option_outcome WHERE user_id = ? AND option_contract = ?
            """, BigDecimal.class, userId, sold.contract()));
    }

    private String became(Sold sold, BigDecimal gone, PaperAccount account) {
        OptionTerms terms = sold.terms();
        boolean several = !single(gone);
        boolean call = "call".equals(terms.kind());
        boolean early = LocalDate.now(clock.withZone(NEW_YORK)).isBefore(terms.expiresOn());
        BigDecimal shares = account.positions().stream()
            .filter(p -> p.root() == null && root(p.symbol()).equals(root(sold.symbol())))
            .map(PaperPosition::quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
        String assigned = plain(gone.multiply(OptionTerms.SHARES)) + " shares were " + (call ? "sold" : "bought")
            + " at " + dollars(terms.strike()) + " each";
        return "The paper account no longer has " + plain(gone) + " "
            + OptionTerms.named(sold.symbol(), terms.strike(), terms.kind(), several) + " sold here. "
            + (several ? "Their" : "Its") + " last day " + (early ? "is " : "was ") + Dates.date(terms.expiresOn())
            + (early
                ? ", so " + (several ? "they were" : "it was") + " assigned early or closed outside this app. "
                    + "If assigned, " + assigned + "."
                : ". If assigned, " + assigned + ". If not, " + (several ? "they" : "it")
                    + " expired and no shares changed hands.")
            + " The account now holds " + plain(shares) + " shares of " + sold.symbol() + ".";
    }

    // ---------- for the screen ----------

    /** @param failure why the broker could not be asked, in its words; null when it was */
    public record Expirations(String symbol, String kind, List<LocalDate> expirations, boolean whole,
                              String failure) {
    }

    public record Strike(BigDecimal strike, BigDecimal closePrice, LocalDate closeDate, Long openInterest) {
    }

    /**
     * @param sharePrice the share's latest quote here, which the strikes are put in order by, nearest first;
     *     null when there is none, and then they begin with the lowest
     */
    public record Strikes(String symbol, String kind, LocalDate expiresOn, BigDecimal sharePrice,
                          Instant sharePriceAt, List<Strike> strikes, boolean whole, String failure) {
    }

    /** A bid and an ask that are only thought to be so. {@code failure} says why there are none. */
    public record Estimate(BigDecimal bid, BigDecimal ask, Instant asOf, String failure) {
    }

    /**
     * An option the paper account has sold and not bought back.
     *
     * @param takenIn what the broker says it brought in, for all of the contracts
     * @param closable how many this app sold and could still buy back; nothing for one sold elsewhere
     */
    public record OpenOption(String contract, String symbol, String kind, BigDecimal strike, LocalDate expiresOn,
                             BigDecimal contracts, BigDecimal takenIn, BigDecimal closable, String description) {
    }

    public record Outcome(Long id, Instant noticedAt, String note) {
    }

    public record OpenOptions(List<OpenOption> open, List<Outcome> outcomes, String failure) {
    }

    public Expirations expirations(String rawSymbol, String rawKind) {
        String symbol = MarketService.normalizeSymbol(rawSymbol);
        String kind = kind(rawKind);
        try {
            var found = ask(() -> broker.optionExpirations(symbol, kind));
            return new Expirations(symbol, kind, found.expirations(), found.whole(), null);
        } catch (CouldNotCheck e) {
            return new Expirations(symbol, kind, List.of(), false, e.getMessage());
        }
    }

    public Strikes strikes(Long userId, String rawSymbol, String rawKind, LocalDate expiresOn) {
        String symbol = MarketService.normalizeSymbol(rawSymbol);
        String kind = kind(rawKind);
        Quote quote = securities.findByUserIdAndSymbol(userId, symbol)
            .flatMap(s -> quotes.findTopBySecurityIdOrderByAsOfDescIdDesc(s.getId())).orElse(null);
        BigDecimal price = quote == null ? null : quote.getPrice();
        Instant at = quote == null ? null : quote.getAsOf();
        try {
            var found = ask(() -> broker.optionContracts(symbol, kind, expiresOn));
            Comparator<Strike> order = Comparator.comparing(Strike::strike);
            if (price != null) {
                order = Comparator.<Strike, BigDecimal>comparing(s -> s.strike().subtract(price).abs())
                    .thenComparing(order);
            }
            return new Strikes(symbol, kind, expiresOn, price, at, found.contracts().stream()
                .map(c -> new Strike(c.strike(), c.closePrice(), c.closeDate(), c.openInterest()))
                .sorted(order).toList(), found.whole(), null);
        } catch (CouldNotCheck e) {
            return new Strikes(symbol, kind, expiresOn, price, at, List.of(), false, e.getMessage());
        }
    }

    public Estimate estimate(String rawSymbol, String rawKind, LocalDate expiresOn, BigDecimal strike) {
        String symbol = MarketService.normalizeSymbol(rawSymbol);
        String kind = kind(rawKind);
        try {
            var quote = marketData.optionQuote(symbol, kind, expiresOn, strike);
            return switch (quote.outcome()) {
                case "found" -> new Estimate(quote.bid(), quote.ask(), quote.asOf(), null);
                case "no_quote" -> new Estimate(null, null, null, "Nobody is quoting this contract.");
                default -> new Estimate(null, null, null, quote.detail());
            };
        } catch (MarketDataClient.MarketDataOff | AiServiceException e) {
            return new Estimate(null, null, null, e.getMessage());
        }
    }

    public OpenOptions open(Long userId) {
        List<Outcome> outcomes = jdbc.query("""
            SELECT id, noticed_at, note FROM option_outcome WHERE user_id = ? AND noticed_at > ?
            ORDER BY noticed_at DESC, id DESC
            """, (rs, i) -> new Outcome(rs.getLong("id"), rs.getObject("noticed_at", OffsetDateTime.class).toInstant(),
                rs.getString("note")),
            userId, Timestamp.from(Instant.now(clock).minus(Duration.ofDays(OUTCOME_DAYS))));
        PaperAccount account;
        try {
            account = ask(broker::paperAccount);
        } catch (CouldNotCheck e) {
            return new OpenOptions(List.of(), outcomes, e.getMessage());
        }
        var sold = sold(userId);
        var others = orders.findNotOver(userId);
        var open = account.positions().stream().filter(p -> p.root() != null && p.quantity().signum() < 0)
            .map(p -> {
                Sold here = sold.stream().filter(s -> s.contract().equals(p.symbol())).findFirst().orElse(null);
                String symbol = here == null ? p.root() : here.symbol();
                BigDecimal contracts = p.quantity().negate();
                return new OpenOption(p.symbol(), symbol, p.kind(), p.strike(), p.expiresOn(), contracts,
                    p.averageEntryPrice() == null ? null : p.averageEntryPrice().multiply(OptionTerms.SHARES)
                        .multiply(contracts).setScale(2, RoundingMode.HALF_UP),
                    here == null ? BigDecimal.ZERO : closable(here, account, others),
                    plain(contracts) + " " + OptionTerms.named(symbol, p.strike(), p.kind(), !single(contracts)));
            })
            .sorted(Comparator.comparing(OpenOption::expiresOn).thenComparing(OpenOption::contract)).toList();
        return new OpenOptions(open, outcomes, null);
    }

    // ---------- words ----------

    private static String kind(String raw) {
        if (!"call".equals(raw) && !"put".equals(raw)) {
            throw new DomainRuleViolation("An option is a call or a put");
        }
        return raw;
    }

    /** A share class loses its dot in a contract's name: BRK.B is BRKB. */
    private static String root(String symbol) {
        return Objects.requireNonNullElse(symbol, "").replaceAll("[.-]", "");
    }

    private static boolean single(BigDecimal n) {
        return n.compareTo(BigDecimal.ONE) == 0;
    }

    private static String contracts(BigDecimal n) {
        return plain(n) + (single(n) ? " contract" : " contracts");
    }

    private static String plain(BigDecimal n) {
        return n.stripTrailingZeros().toPlainString();
    }
}

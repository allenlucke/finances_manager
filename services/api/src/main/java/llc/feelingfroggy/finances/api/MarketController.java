package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.config.MarketProperties;
import llc.feelingfroggy.finances.domain.AlertEvent;
import llc.feelingfroggy.finances.domain.PriceAlert;
import llc.feelingfroggy.finances.domain.Security;
import llc.feelingfroggy.finances.domain.WatchlistEntry;
import llc.feelingfroggy.finances.repo.AlertEventRepository;
import llc.feelingfroggy.finances.repo.PriceAlertRepository;
import llc.feelingfroggy.finances.repo.WatchlistRepository;
import llc.feelingfroggy.finances.service.CloseHistoryService;
import llc.feelingfroggy.finances.service.IndexDividendService;
import llc.feelingfroggy.finances.service.MarketService;
import llc.feelingfroggy.finances.service.NotebookService;
import llc.feelingfroggy.finances.service.Notifier;
import llc.feelingfroggy.finances.service.SymbolNames;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Watching the market (M7a): the watchlist, quotes, alerts and their history.
 *
 * <p>Everything here is a price or a rule about a price. None of it is money, none of it moves a
 * balance, and the holdings figure it offers is labelled "at last quote" beside the snapshot value
 * rather than replacing it.
 */
@RestController
@RequestMapping("/api/v1/market")
public class MarketController {

    private final MarketService market;
    private final CloseHistoryService closeHistory;
    private final IndexDividendService indexDividends;
    private final NotebookService notebook;
    private final MarketDataClient marketData;
    private final MarketProperties properties;
    private final Notifier notifier;
    private final WatchlistRepository watchlist;
    private final PriceAlertRepository alerts;
    private final AlertEventRepository events;
    private final JdbcTemplate jdbc;
    private final CurrentUser currentUser;
    private final SymbolNames names;

    public MarketController(MarketService market, CloseHistoryService closeHistory,
                            IndexDividendService indexDividends, NotebookService notebook,
                            MarketDataClient marketData,
                            MarketProperties properties, Notifier notifier,
                            WatchlistRepository watchlist, PriceAlertRepository alerts,
                            AlertEventRepository events, JdbcTemplate jdbc, CurrentUser currentUser,
                            SymbolNames names) {
        this.names = names;
        this.market = market;
        this.closeHistory = closeHistory;
        this.indexDividends = indexDividends;
        this.notebook = notebook;
        this.marketData = marketData;
        this.properties = properties;
        this.notifier = notifier;
        this.watchlist = watchlist;
        this.alerts = alerts;
        this.events = events;
        this.jdbc = jdbc;
        this.currentUser = currentUser;
    }

    // ---------- status ----------

    /** Whether quotes can be had at all, and when they were last fetched. */
    @GetMapping("/status")
    public StatusView status() {
        var upstream = marketData.status();
        return new StatusView(upstream.provider(), upstream.available(), upstream.detail(),
            properties.scheduled(), properties.refreshEvery().toString(), notifier.configured(),
            market.lastRefreshAt(), market.lastRefreshOutcome(), upstream.fundSource(),
            upstream.fundSourceDetail());
    }

    // ---------- watchlist ----------

    @GetMapping("/watchlist")
    public List<WatchlistView> watchlist() {
        var known = names.known(currentUser.id());
        return watchlist.findAllForUser(currentUser.id()).stream().map(w -> WatchlistView.of(w, known)).toList();
    }

    @PostMapping("/watchlist")
    @ResponseStatus(HttpStatus.CREATED)
    public WatchlistView watch(@Valid @RequestBody Watch request) {
        return WatchlistView.of(market.watch(currentUser.id(), request.symbol(), request.note()),
            names.known(currentUser.id()));
    }

    @DeleteMapping("/watchlist/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void unwatch(@PathVariable Long id) {
        var entry = watchlist.findByIdAndUserId(id, currentUser.id())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        watchlist.delete(entry);
    }

    // ---------- quotes ----------

    /** The latest quote for every watched or held symbol, with today's move. */
    @GetMapping("/quotes")
    public List<QuoteView> quotes() {
        var known = names.known(currentUser.id());
        return jdbc.query("""
            SELECT s.id AS security_id, s.symbol,
                   q.price, q.previous_close, q.change_pct, q.as_of, q.source,
                   q.previous_close_at, q.close_date, (q.price IS NULL AND p.outcome = 'none')          AS not_carried,
                   EXISTS (SELECT 1 FROM watchlist w WHERE w.security_id = s.id) AS watched,
                   EXISTS (SELECT 1 FROM v_holding_live_value h
                           WHERE h.security_id = s.id AND NOT h.is_cash)         AS held
            FROM security s
            LEFT JOIN v_latest_quote q ON q.security_id = s.id
            LEFT JOIN price_lookup p ON p.security_id = s.id
            WHERE s.user_id = ?
              AND (EXISTS (SELECT 1 FROM watchlist w WHERE w.security_id = s.id)
                   OR EXISTS (SELECT 1 FROM v_holding_live_value h
                              WHERE h.security_id = s.id AND NOT h.is_cash))
            ORDER BY s.symbol
            """,
            (rs, row) -> new QuoteView(rs.getLong("security_id"), rs.getString("symbol"),
                known.of(rs.getString("symbol")), rs.getBigDecimal("price"), rs.getBigDecimal("previous_close"),
                instant(rs.getObject("previous_close_at", OffsetDateTime.class)),
                rs.getBigDecimal("change_pct"), instant(rs.getObject("as_of", OffsetDateTime.class)),
                rs.getObject("close_date", LocalDate.class), rs.getString("source"),
                whyNoPrice(rs.getBoolean("not_carried"), rs.getBoolean("held")),
                rs.getBoolean("watched"), rs.getBoolean("held"), Security.isCrypto(rs.getString("symbol"))),
            currentUser.id());
    }

    /**
     * Fetch now rather than waiting for the timer. With no provider configured this is a 503
     * carrying the service's own sentence — {@code ApiExceptionHandler} maps
     * {@link MarketDataClient.MarketDataOff} to it, because a 5xx reason is otherwise treated as a
     * fault's explanation and hidden.
     */
    @PostMapping("/quotes/refresh")
    public MarketService.RefreshResult refresh() {
        var refreshed = market.refresh(currentUser.id());
        // A few past closing prices on the same beat, after the quotes so they cannot cost one.
        var warnings = new ArrayList<>(refreshed.warnings());
        warnings.addAll(indexDividends.fill(currentUser.id()));
        warnings.addAll(closeHistory.fill(currentUser.id()).warnings());
        notebook.track(currentUser.id());
        return new MarketService.RefreshResult(refreshed.provider(), refreshed.fetched(), refreshed.stored(),
            warnings, refreshed.alertsFired());
    }

    /**
     * Every position in the latest snapshots valued two ways: as the file said, and at the latest
     * quote. The second never replaces the first anywhere else — a quote is a moment.
     */
    @GetMapping("/holdings")
    public List<HoldingAtMarketView> holdingsAtMarket() {
        return jdbc.query("""
            SELECT account_id, account_name, security_id, symbol, security_name, is_cash,
                   snapshot_as_of, quantity, snapshot_price, snapshot_value,
                   live_price, quote_as_of, quote_close_date, quote_source, live_value,
                   not_carried
            FROM v_holding_live_value WHERE user_id = ?
            ORDER BY account_name, snapshot_value DESC
            """,
            (rs, row) -> new HoldingAtMarketView(rs.getLong("account_id"), rs.getString("account_name"),
                rs.getLong("security_id"), rs.getString("symbol"), rs.getString("security_name"),
                rs.getBoolean("is_cash"), rs.getObject("snapshot_as_of", LocalDate.class),
                rs.getBigDecimal("quantity"), rs.getBigDecimal("snapshot_price"),
                rs.getBigDecimal("snapshot_value"), rs.getBigDecimal("live_price"),
                instant(rs.getObject("quote_as_of", OffsetDateTime.class)),
                rs.getObject("quote_close_date", LocalDate.class), rs.getString("quote_source"),
                rs.getBigDecimal("live_value"), whyNoPrice(rs.getBoolean("not_carried"), true),
                Security.isCrypto(rs.getString("symbol"))),
            currentUser.id());
    }

    /** What to say where a price would be, once every source has said no. Not an error: a plan's
     * own trust fund and private shares have no public price. */
    private static String whyNoPrice(boolean notCarried, boolean held) {
        if (!notCarried) {
            return null;
        }
        return held ? "No price source carries this. Its value comes from the last positions file."
            : "No price source carries this.";
    }

    // ---------- alerts ----------

    @GetMapping("/alerts")
    public List<AlertView> alerts() {
        var known = names.known(currentUser.id());
        return alerts.findAllForUser(currentUser.id()).stream().map(a -> AlertView.of(a, known)).toList();
    }

    @PostMapping("/alerts")
    @ResponseStatus(HttpStatus.CREATED)
    public AlertView addAlert(@Valid @RequestBody NewAlert request) {
        return AlertView.of(market.addAlert(currentUser.id(), request.symbol(), request.rule(),
            request.threshold(), request.note()), names.known(currentUser.id()));
    }

    @PutMapping("/alerts/{id}/active")
    @Transactional
    public AlertView setActive(@PathVariable Long id, @Valid @RequestBody SetActive request) {
        var alert = alerts.findByIdAndUserId(id, currentUser.id())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        alert.setActive(request.active());
        return AlertView.of(alerts.save(alert), names.known(currentUser.id()));
    }

    @DeleteMapping("/alerts/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void deleteAlert(@PathVariable Long id) {
        var alert = alerts.findByIdAndUserId(id, currentUser.id())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        alerts.delete(alert);
    }

    /** Recent firings, newest first, with whether each was delivered. */
    @GetMapping("/alerts/events")
    public List<AlertEventView> alertEvents(@RequestParam(defaultValue = "50") int size) {
        var known = names.known(currentUser.id());
        return events.findRecentForUser(currentUser.id(), PageRequest.of(0, Math.min(size, 200)))
            .stream().map(e -> AlertEventView.of(e, known)).toList();
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    // ---------- shapes ----------

    public record Watch(@NotBlank @Size(max = 16) String symbol, @Size(max = 500) String note) {
    }

    public record NewAlert(@NotBlank @Size(max = 16) String symbol, @NotBlank String rule,
                           @NotNull BigDecimal threshold, @Size(max = 500) String note) {
    }

    public record SetActive(@NotNull Boolean active) {
    }

    public record StatusView(String provider, boolean available, String detail, boolean scheduled,
                             String refreshEvery, boolean notifierConfigured, Instant lastRefreshAt,
                             String lastRefreshOutcome, String fundSource,
                             String fundSourceDetail) {
    }

    public record WatchlistView(Long id, Long securityId, String symbol, String name, String note,
                                Instant createdAt, boolean crypto) {
        static WatchlistView of(WatchlistEntry w, SymbolNames.Known known) {
            return new WatchlistView(w.getId(), w.getSecurity().getId(), w.getSecurity().getSymbol(),
                known.of(w.getSecurity().getSymbol()), w.getNote(), w.getCreatedAt(), w.getSecurity().isCrypto());
        }
    }

    /**
     * @param previousCloseAt when the previous close was, for a crypto pair; null for the rest
     * @param changePct the move against the previous close, in percent; null when unknown
     * @param closeDate the day this is the closing price of; null when it is a trade
     * @param noPriceNote why there is no price, once no source carries the symbol; otherwise null
     */
    public record QuoteView(Long securityId, String symbol, String name, BigDecimal price,
                            BigDecimal previousClose, Instant previousCloseAt, BigDecimal changePct,
                            Instant asOf, LocalDate closeDate, String source, String noPriceNote,
                            boolean watched, boolean held, boolean crypto) {
    }

    /**
     * @param snapshotValue what the positions file said the position was worth on snapshotAsOf
     * @param liveValue quantity × latest quote; null when there is no quote or no quantity. Cash
     *     keeps its snapshot value: a dollar is worth a dollar.
     * @param quoteCloseDate the day the quote is the closing price of; null when it is a trade
     * @param noPriceNote why there is no quote, once no source carries the symbol; otherwise null
     */
    public record HoldingAtMarketView(Long accountId, String accountName, Long securityId,
                                      String symbol, String securityName, boolean cash,
                                      LocalDate snapshotAsOf, BigDecimal quantity,
                                      BigDecimal snapshotPrice, BigDecimal snapshotValue,
                                      BigDecimal livePrice, Instant quoteAsOf,
                                      LocalDate quoteCloseDate, String quoteSource,
                                      BigDecimal liveValue, String noPriceNote, boolean crypto) {
    }

    /** @param name what the symbol is called, or null when no name is on record */
    public record AlertView(Long id, Long securityId, String symbol, String name, String rule,
                            BigDecimal threshold, boolean active, boolean armed,
                            Instant lastFiredAt, String note, boolean crypto) {
        static AlertView of(PriceAlert a, SymbolNames.Known known) {
            return new AlertView(a.getId(), a.getSecurity().getId(), a.getSecurity().getSymbol(),
                known.of(a.getSecurity().getSymbol()),
                a.getRule(), a.getThreshold(), a.isActive(), a.isArmed(), a.getLastFiredAt(),
                a.getNote(), a.getSecurity().isCrypto());
        }
    }

    /**
     * @param held past the day's cap, so it waits for the next brief instead of being sent on its own
     * @param briefedAt when a brief named it, or null when none has
     * @param noChannel none was set up, so it is kept in the app and nothing failed
     */
    public record AlertEventView(Long id, Long alertId, String symbol, String name, String rule,
                                 BigDecimal threshold, BigDecimal price, Instant firedAt,
                                 String message, boolean delivered, String deliveryError,
                                 boolean held, Instant briefedAt, boolean noChannel) {
        static AlertEventView of(AlertEvent e, SymbolNames.Known known) {
            var alert = e.getAlert();
            return new AlertEventView(e.getId(), alert.getId(), alert.getSecurity().getSymbol(),
                known.of(alert.getSecurity().getSymbol()),
                alert.getRule(), alert.getThreshold(),
                e.getQuote() == null ? null : e.getQuote().getPrice(), e.getFiredAt(),
                e.getMessage(), e.isDelivered(), e.getDeliveryError(), e.isHeld(),
                e.getBriefedAt(), e.isNoChannel());
        }
    }
}

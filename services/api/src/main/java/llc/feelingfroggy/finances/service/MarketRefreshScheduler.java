package llc.feelingfroggy.finances.service;

import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.repo.AppUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Polls for quotes on a timer (M7a).
 *
 * <p>Exists only when {@code finances.market.scheduled} is true — compose sets it, tests do not —
 * so no test ever races a background refresh. With no provider configured every tick is a quiet
 * no-op: {@link MarketDataClient.MarketDataOff} is logged once at debug, not every five minutes
 * at warn.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "finances.market.scheduled", havingValue = "true")
public class MarketRefreshScheduler {

    private static final Logger log = LoggerFactory.getLogger(MarketRefreshScheduler.class);

    private final MarketService market;
    private final CloseHistoryService closeHistory;
    private final SymbolProfileService profiles;
    private final OrderService orders;
    private final FilingService filings;
    private final ResultsHistoryService resultsHistory;
    private final UnusualMoveNotices unusualMoves;
    private final OptionWatchService options;
    private final NotebookService notebook;
    private final PerformanceService performance;
    private final IndexDividendService indexDividends;
    private final InsiderWatchService insiderWatch;
    private final AppUserRepository users;
    private boolean saidOff;

    public MarketRefreshScheduler(MarketService market, CloseHistoryService closeHistory,
                                  SymbolProfileService profiles, OrderService orders, AppUserRepository users,
                                  FilingService filings, UnusualMoveNotices unusualMoves,
                                  OptionWatchService options, NotebookService notebook,
                                  ResultsHistoryService resultsHistory, PerformanceService performance,
                                  IndexDividendService indexDividends, InsiderWatchService insiderWatch) {
        this.insiderWatch = insiderWatch;
        this.performance = performance;
        this.indexDividends = indexDividends;
        this.resultsHistory = resultsHistory;
        this.notebook = notebook;
        this.options = options;
        this.filings = filings;
        this.unusualMoves = unusualMoves;
        this.market = market;
        this.closeHistory = closeHistory;
        this.profiles = profiles;
        this.orders = orders;
        this.users = users;
    }

    @Scheduled(fixedDelayString = "${finances.market.refresh-every:PT5M}", initialDelayString = "PT30S")
    public void tick() {
        for (var user : users.findAll()) {
            try {
                market.refresh(user.getId());
                saidOff = false;
                // Only when prices did come in just now.
                unusualMoves.send(user.getId());
            } catch (MarketDataClient.MarketDataOff off) {
                if (!saidOff) {
                    log.info("market refresh skipped: {}", off.getMessage());
                    saidOff = true;
                }
            } catch (RuntimeException e) {
                log.warn("market refresh failed: {}", e.getMessage());
            }
            // What holding the investments beside the index needs. This only leaves the requests.
            try {
                performance.prepare(user.getId());
                indexDividends.fill(user.getId());
            } catch (RuntimeException e) {
                log.warn("asking for the index's dividends failed: {}", e.getMessage());
            }
            // A few past closing prices a tick, until the accounts' histories have them all.
            try {
                closeHistory.fill(user.getId());
            } catch (RuntimeException e) {
                log.warn("filling in closing prices failed: {}", e.getMessage());
            }
            // How the ideas in the notebook did, from the closes that are in by now.
            try {
                notebook.track(user.getId());
            } catch (RuntimeException e) {
                log.warn("following the notebook's ideas failed: {}", e.getMessage());
            }
            // What a few of the holdings are, for the investments as a whole.
            try {
                profiles.fillNames(user.getId());
            } catch (RuntimeException e) {
                log.warn("asking what a holding is failed: {}", e.getMessage());
            }
            // Dividends coming up for what is held.
            try {
                profiles.fillActions(user.getId());
            } catch (RuntimeException e) {
                log.warn("asking for coming dividends failed: {}", e.getMessage());
            }
            // What a few of the companies filed. The SEC is a source of its own, on or off by itself.
            try {
                filings.fill(user.getId());
            } catch (RuntimeException e) {
                log.warn("asking for company filings failed: {}", e.getMessage());
            }
            // After it, and never instead of it: the older results days a study asked for.
            try {
                resultsHistory.fill(user.getId());
            } catch (RuntimeException e) {
                log.warn("asking for older results days failed: {}", e.getMessage());
            }
            // What the shares in the record of insider filings closed at, once that is out.
            try {
                insiderWatch.fillCloses(user.getId());
            } catch (RuntimeException e) {
                log.warn("asking for the insider record's closes failed: {}", e.getMessage());
            }
            // Once a session is over, what a few of the shares' options did in it.
            try {
                options.fill(user.getId());
            } catch (RuntimeException e) {
                log.warn("asking for options failed: {}", e.getMessage());
            }
            // Open orders learn their fate on the same beat. With no broker this is a no-op.
            try {
                orders.sync(user.getId());
            } catch (RuntimeException e) {
                log.warn("order sync failed: {}", e.getMessage());
            }
        }
    }
}

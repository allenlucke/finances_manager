package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolAbout;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolActions;
import llc.feelingfroggy.finances.ai.MarketDataClient.SymbolNews;
import llc.feelingfroggy.finances.repo.PriceAlertRepository;
import llc.feelingfroggy.finances.service.BacktestQuestionService;
import llc.feelingfroggy.finances.service.FilingService;
import llc.feelingfroggy.finances.service.OptionWatchService;
import llc.feelingfroggy.finances.service.SymbolNames;
import llc.feelingfroggy.finances.service.SymbolProfileService;
import llc.feelingfroggy.finances.service.SymbolProfileService.Told;
import llc.feelingfroggy.finances.service.SymbolService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * One symbol (V33), an address for each part of its page, so that a source that is slow or refuses
 * costs the rest of the page nothing.
 *
 * <p>The symbol is a query parameter and never part of the path: a crypto pair has a slash in it, and
 * an encoded slash in a path is refused before any controller sees it.
 */
@RestController
@RequestMapping("/api/v1/market/symbols")
public class SymbolController {

    private final SymbolService symbols;
    private final SymbolProfileService profiles;
    private final BacktestQuestionService tests;
    private final PriceAlertRepository alerts;
    private final CurrentUser currentUser;
    private final FilingService filings;
    private final OptionWatchService options;
    private final SymbolNames names;

    public SymbolController(SymbolService symbols, SymbolProfileService profiles, BacktestQuestionService tests,
                            PriceAlertRepository alerts, CurrentUser currentUser, FilingService filings,
                            OptionWatchService options, SymbolNames names) {
        this.names = names;
        this.options = options;
        this.filings = filings;
        this.symbols = symbols;
        this.profiles = profiles;
        this.tests = tests;
        this.alerts = alerts;
        this.currentUser = currentUser;
    }

    /** The daily closes kept, the latest quote beside them, and how far back they go. */
    @GetMapping("/prices")
    public SymbolService.Prices prices(@RequestParam String symbol) {
        return symbols.prices(currentUser.id(), symbol);
    }

    /** Asks for closes further back. Nothing is fetched here: the price refreshes work through it. */
    @PostMapping("/closes")
    public SymbolService.Prices askForMore(@Valid @RequestBody WhichSymbol request) {
        return symbols.askForMore(currentUser.id(), request.symbol());
    }

    @GetMapping("/owned")
    public SymbolService.Owned owned(@RequestParam String symbol) {
        return symbols.owned(currentUser.id(), symbol);
    }

    /** What has been tested on it, each return beside the return of holding it. */
    @GetMapping("/tested")
    public List<BacktestQuestionService.Answer> tested(@RequestParam String symbol) {
        return symbols.find(currentUser.id(), symbol)
            .map(security -> tests.on(currentUser.id(), security.getId())).orElse(List.of());
    }

    @GetMapping("/about")
    public Told<SymbolAbout> about(@RequestParam String symbol) {
        return profiles.about(currentUser.id(), symbol);
    }

    @GetMapping("/actions")
    public Told<SymbolActions> actions(@RequestParam String symbol) {
        return profiles.actions(currentUser.id(), symbol);
    }

    @GetMapping("/news")
    public Told<SymbolNews> news(@RequestParam String symbol) {
        return profiles.news(currentUser.id(), symbol);
    }

    /** What the company filed with the SEC, as it is kept. Opening a page asks nobody. */
    @GetMapping("/filings")
    public FilingService.Filings filings(@RequestParam String symbol) {
        return filings.of(currentUser.id(), symbol);
    }

    /** What its options did in each session kept (M13e). Opening a page asks nobody. */
    @GetMapping("/options")
    public OptionWatchService.Watch options(@RequestParam String symbol) {
        return options.of(currentUser.id(), symbol);
    }

    /** All of it at once, for the MCP server. The line is its last month only; the ranges have the rest. */
    @GetMapping("/detail")
    public Detail detail(@RequestParam String symbol) {
        Long user = currentUser.id();
        var security = symbols.find(user, symbol);
        var known = names.known(user);
        return new Detail(symbols.prices(user, symbol).lastMonthOnly(), symbols.owned(user, symbol),
            security.map(s -> alerts.findAllForUser(user).stream()
                .filter(a -> a.getSecurity().getId().equals(s.getId()))
                .map(a -> MarketController.AlertView.of(a, known)).toList()).orElse(List.of()),
            tested(symbol), about(symbol), actions(symbol), news(symbol));
    }

    public record WhichSymbol(@NotBlank @Size(max = 32) String symbol) {
    }

    public record Detail(SymbolService.Prices prices, SymbolService.Owned owned,
                         List<MarketController.AlertView> alerts, List<BacktestQuestionService.Answer> tested,
                         Told<SymbolAbout> about, Told<SymbolActions> actions, Told<SymbolNews> news) {
    }
}

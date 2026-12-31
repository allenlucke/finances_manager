package llc.feelingfroggy.finances.service;

import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import llc.feelingfroggy.finances.ai.AiServiceClient;
import llc.feelingfroggy.finances.ai.BacktestClient;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.domain.BacktestRun;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.repo.BacktestRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs a day study over many symbols, one at a time, off the request (D-19).
 *
 * <p>One symbol can be years of extended-hours bars and take minutes, and fifty of them can take
 * an hour, so no request waits for one. Starting a study answers at once; a single background
 * thread asks the Python service for one symbol after another and keeps each result as an ordinary
 * {@link BacktestRun} the moment it arrives. A study therefore needs no table of its own: it is
 * the runs that asked the same question of different symbols.
 *
 * <p>A portfolio rule chooses among the whole list, so it is one request and one run. That run is kept
 * under SPY, the market it is shown beside, and which symbols it held is in its result.
 *
 * <p>A list is asked for by name. One that is not the default is part of the question, so its name is
 * kept with the rule's settings ({@link #UNIVERSE}); the default is left out of them, because the runs
 * kept from before there were two lists have to stay the same question.
 *
 * <p>Only the progress lives in memory. A restart loses that and nothing else, and starting the
 * same study again asks only for the symbols it does not have yet.
 */
@Service
public class StudyService {

    private static final Logger log = LoggerFactory.getLogger(StudyService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TIMEFRAMES = Set.of("1Min", "5Min", "15Min");
    static final int MOST_SYMBOLS = 60;
    /** What a portfolio's one run is kept under. */
    static final String MARKET = "SPY";
    /** The setting that names the list a study ran on, when that is not the default. */
    static final String UNIVERSE = "universe";
    /** This many symbols failing in a row is the source or the settings, not the symbols. */
    static final int FAILURES_IN_A_ROW = 3;

    private final BacktestClient client;
    private final BacktestRunRepository runs;
    private final MarketService market;
    private final Clock clock;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "study");
        thread.setDaemon(true);
        return thread;
    });

    private Job job;

    public StudyService(BacktestClient client, BacktestRunRepository runs, MarketService market, Clock clock) {
        this.client = client;
        this.runs = runs;
        this.market = market;
        this.clock = clock;
    }

    /**
     * {@code symbols} null or empty means the whole of a fixed list: the one {@code universe} names, or
     * the default when that is null. Once checked, the list is in {@code params}. {@code again} asks
     * even for what is kept.
     */
    public record StartRequest(String kind, Map<String, String> params, List<String> symbols, String universe,
                               String timeframe, LocalDate start, LocalDate end, BigDecimal initialCash,
                               BigDecimal slippageBps, BigDecimal commission, BigDecimal outOfSampleFraction,
                               boolean again) {
    }

    /** {@code kept}: this symbol had already been answered, so it was not asked for again. */
    public record Done(String symbol, Long runId, boolean kept) {
    }

    public record Failed(String symbol, String reason) {
    }

    /**
     * {@code state}: running, finished, stopped (it gave up, see {@code note}) or cancelled.
     * {@code portfolio}: the whole list is one request, so there is one thing to finish and not fifty.
     */
    public record Progress(String state, String kind, Map<String, String> params, String timeframe,
                           LocalDate start, LocalDate end, int total, String current, List<Done> done,
                           List<Failed> failed, String note, Instant startedAt, Instant finishedAt,
                           boolean portfolio) {
    }

    private static final class Job {
        private final Long userId;
        private final StartRequest request;
        private final boolean portfolio;
        private final Instant startedAt;
        private final List<Done> done = new ArrayList<>();
        private final List<Failed> failed = new ArrayList<>();
        private String state = "running";
        private String current;
        private String note;
        private boolean cancelled;
        private Instant finishedAt;

        private Job(Long userId, StartRequest request, boolean portfolio, Instant startedAt) {
            this.userId = userId;
            this.request = request;
            this.portfolio = portfolio;
            this.startedAt = startedAt;
        }
    }

    /** The first is the default. */
    public List<BacktestClient.WireUniverse> universes() {
        try {
            return client.universes();
        } catch (AiServiceClient.AiServiceException e) {
            throw new DomainRuleViolation(e.getMessage());
        }
    }

    public Progress start(Long userId, StartRequest asked) {
        var info = ruleOf(asked.kind());
        StartRequest request = checked(asked, info);
        synchronized (this) {
            if (job != null && "running".equals(job.state)) {
                throw new DomainRuleViolation("A study is already running. Wait for it, or stop it first.");
            }
            job = new Job(userId, request, info.portfolio(), Instant.now(clock));
            var mine = job;
            worker.submit(() -> run(mine));
            return progress(mine);
        }
    }

    /** The study under way or the last one since the app started, or null. */
    public synchronized Progress current(Long userId) {
        return job == null || !job.userId.equals(userId) ? null : progress(job);
    }

    /** Stops after the symbol being read. What was already kept stays. */
    public synchronized Progress cancel(Long userId) {
        if (job == null || !job.userId.equals(userId) || !"running".equals(job.state)) {
            throw new DomainRuleViolation("No study is running.");
        }
        job.cancelled = true;
        job.note = "Stopping after the symbol being read.";
        return progress(job);
    }

    /** Everything kept for the question this run answered: the newest run of each symbol. */
    public StudySummary summary(Long userId, Long runId) {
        BacktestRun like = runs.findForUser(runId, userId)
            .orElseThrow(() -> new DomainRuleViolation("No such backtest"));
        return StudySummary.of(runs.findSameQuestion(userId, like));
    }

    /**
     * Removes every kept run of one study, earlier runs of the same symbol included. The rule and
     * the number of symbols are said back by the caller and have to be right: this is hours of
     * asking, and it cannot be undone.
     */
    public synchronized void delete(Long userId, Long runId, String kind, int symbols) {
        BacktestRun like = runs.findForUser(runId, userId)
            .orElseThrow(() -> new DomainRuleViolation("No such backtest"));
        var same = runs.findSameQuestion(userId, like);
        // Refuses an ordinary backtest, in words.
        int kept = StudySummary.of(same).symbols().size();
        if (job != null && "running".equals(job.state) && job.userId.equals(userId) && asks(job.request, like)) {
            throw new DomainRuleViolation("That study is still running. Stop it first.");
        }
        if (!like.getKind().equals(kind) || kept != symbols) {
            throw new DomainRuleViolation("That study is " + like.getKind() + " on " + kept
                + (kept == 1 ? " symbol" : " symbols") + ", which is not what was confirmed. Nothing was removed.");
        }
        runs.deleteAllByIdInBatch(same.stream().map(BacktestRun::getId).toList());
        log.info("study removed kind={} symbols={} runs={}", kind, kept, same.size());
    }

    private static boolean asks(StartRequest r, BacktestRun like) {
        return r.kind().equals(like.getKind()) && JSON.writeValueAsString(r.params()).equals(like.getParams())
            && r.timeframe().equals(like.getTimeframe()) && r.start().equals(like.getStartDate())
            && r.end().equals(like.getEndDate());
    }

    @PreDestroy
    void shutDown() {
        worker.shutdownNow();
    }

    /** Defaults filled in and written one way, so the same question is always the same text. */
    private StartRequest checked(StartRequest r, BacktestClient.WireStrategyInfo info) {
        String only = info.timeframe();
        String timeframe = r.timeframe() != null ? r.timeframe() : only != null ? only : "15Min";
        if (only != null && !only.equals(timeframe)) {
            throw new DomainRuleViolation(info.label() + " reads " + only + " bars.");
        }
        if (only == null && !TIMEFRAMES.contains(timeframe)) {
            throw new DomainRuleViolation("A study reads 1Min, 5Min or 15Min bars. 15Min gives the same "
                + "prices as 1Min with far fewer requests.");
        }
        if (r.start() == null || r.end() == null || r.end().isBefore(r.start())) {
            throw new DomainRuleViolation("The end date is before the start date");
        }
        var params = new TreeMap<String, String>();
        info.params().forEach(p -> params.put(p.name(), plain(p.name(), p.defaultValue())));
        if (r.params() != null) {
            r.params().forEach((name, value) -> {
                if (!params.containsKey(name)) {
                    throw new DomainRuleViolation(r.kind() + " has no parameter '" + name + "'");
                }
                params.put(name, plain(name, value));
            });
        }
        boolean named = r.symbols() != null && !r.symbols().isEmpty();
        boolean list = r.universe() != null && !r.universe().isBlank();
        if (!info.funds().isEmpty() && (named || list)) {
            throw new DomainRuleViolation(info.label() + " always trades its own funds, " + String.join(", ", info.funds())
                + ", so it takes no symbols and no list.");
        }
        if (info.portfolio() && named) {
            throw new DomainRuleViolation(info.label() + " chooses among the whole of a fixed list, so it takes no "
                + "symbols. Choosing the list would be choosing the result.");
        }
        if (list && named) {
            throw new DomainRuleViolation("Name a list or name symbols, not both. A list is always run whole.");
        }
        List<String> asked = named ? r.symbols() : List.of(MARKET);
        if (list || !named && !info.portfolio()) {
            var universes = universes();
            var universe = list ? listCalled(r.universe().strip(), universes) : universes.getFirst();
            if (!universe.equals(universes.getFirst())) {
                params.put(UNIVERSE, universe.key());
            }
            asked = info.portfolio() ? asked : universe.symbols();
        }
        var symbols = new LinkedHashSet<String>();
        asked.forEach(symbol -> symbols.add(MarketService.normalizeSymbol(symbol)));
        if (symbols.size() > MOST_SYMBOLS) {
            throw new DomainRuleViolation("A study takes at most " + MOST_SYMBOLS + " symbols.");
        }
        BigDecimal cash = info.initialCash() == null ? new BigDecimal("10000") : info.initialCash();
        return new StartRequest(r.kind(), params, List.copyOf(symbols), params.get(UNIVERSE), timeframe,
            r.start(), r.end(), r.initialCash() == null ? cash : r.initialCash(),
            r.slippageBps() == null ? new BigDecimal("5") : r.slippageBps(),
            r.commission() == null ? BigDecimal.ZERO : r.commission(),
            r.outOfSampleFraction() == null ? new BigDecimal("0.30") : r.outOfSampleFraction(), r.again());
    }

    private static BacktestClient.WireUniverse listCalled(String key, List<BacktestClient.WireUniverse> lists) {
        return lists.stream().filter(u -> key.equals(u.key())).findFirst()
            .orElseThrow(() -> new DomainRuleViolation("There is no list called '" + key + "'. The lists are "
                + String.join(", ", lists.stream().map(BacktestClient.WireUniverse::key).toList()) + "."));
    }

    private BacktestClient.WireStrategyInfo ruleOf(String kind) {
        var info = catalog().stream().filter(c -> c.kind().equals(kind)).findFirst()
            .orElseThrow(() -> new DomainRuleViolation("No strategy called '" + kind + "'"));
        if (!info.study()) {
            throw new DomainRuleViolation(info.label() + " runs as a backtest, not a study.");
        }
        return info;
    }

    private List<BacktestClient.WireStrategyInfo> catalog() {
        try {
            return client.catalog();
        } catch (AiServiceClient.AiServiceException e) {
            throw new DomainRuleViolation(e.getMessage());
        }
    }

    private static String plain(String name, String value) {
        try {
            return new BigDecimal(value.strip()).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException | NullPointerException e) {
            throw new DomainRuleViolation(name + " must be a number");
        }
    }

    private void run(Job mine) {
        int inARow = 0;
        try {
            for (String symbol : mine.request.symbols()) {
                synchronized (this) {
                    if (mine.cancelled) {
                        finish(mine, "cancelled", "Stopped by you. What was finished is kept.");
                        return;
                    }
                    mine.current = symbol;
                }
                String reason;
                try {
                    Done done = one(mine, symbol);
                    synchronized (this) {
                        mine.done.add(done);
                    }
                    inARow = 0;
                    continue;
                } catch (MarketDataClient.MarketDataOff off) {
                    finish(mine, "stopped", off.getMessage());
                    return;
                } catch (AiServiceClient.AiServiceException | DomainRuleViolation refused) {
                    reason = refused.getMessage();
                } catch (RuntimeException broken) {
                    log.error("study: a symbol could not be finished", broken);
                    reason = "The result could not be kept.";
                }
                synchronized (this) {
                    mine.failed.add(new Failed(symbol, reason));
                }
                if (++inARow == FAILURES_IN_A_ROW) {
                    finish(mine, "stopped", "Stopped because " + FAILURES_IN_A_ROW + " symbols in a row "
                        + "failed. Start the same study again to carry on from here.");
                    return;
                }
            }
            finish(mine, "finished", null);
        } catch (RuntimeException | Error broken) {
            // A study left saying "running" would refuse every study after it.
            finish(mine, "stopped", "The study broke off. Start it again to carry on from here.");
            throw broken;
        }
    }

    private Done one(Job mine, String symbol) {
        var r = mine.request;
        String params = JSON.writeValueAsString(r.params());
        if (!r.again()) {
            var like = new BacktestRun(mine.userId, null, r.kind(), params, null, r.timeframe(), r.start(),
                r.end(), r.initialCash(), r.slippageBps(), r.commission(), r.outOfSampleFraction());
            var kept = runs.findAnswer(mine.userId, symbol, like, PageRequest.of(0, 1));
            if (!kept.isEmpty()) {
                return new Done(symbol, kept.getFirst(), true);
            }
        }
        // The list has a field of its own there: a rule's settings are numbers.
        var settings = new TreeMap<>(r.params());
        settings.remove(UNIVERSE);
        var result = client.study(new BacktestClient.WireBacktestRequest(r.kind(), settings, symbol,
            r.timeframe(), r.start(), r.end(), r.initialCash().toPlainString(), r.slippageBps().toPlainString(),
            r.commission().toPlainString(), r.outOfSampleFraction().toPlainString(), r.universe()));
        var run = new BacktestRun(mine.userId, null, r.kind(), params, market.securityFor(mine.userId, symbol),
            r.timeframe(), r.start(), r.end(), r.initialCash(), r.slippageBps(), r.commission(),
            r.outOfSampleFraction());
        run.recordResult(result.provider(), result.bars(), result.trades(), result.dayTrades(),
            result.totalReturnPct(), result.benchmarkReturnPct(), result.maxDrawdownPct(), result.sharpe(),
            result.finalEquity(), result.inSampleReturnPct(), result.outOfSampleReturnPct(),
            String.join("\n", result.warnings()), result.raw());
        return new Done(symbol, runs.save(run).getId(), false);
    }

    private synchronized void finish(Job mine, String state, String note) {
        mine.state = state;
        mine.note = note;
        mine.current = null;
        mine.finishedAt = Instant.now(clock);
        log.info("study {} kind={} done={} failed={}", state, mine.request.kind(), mine.done.size(),
            mine.failed.size());
    }

    private static Progress progress(Job j) {
        var r = j.request;
        return new Progress(j.state, r.kind(), r.params(), r.timeframe(), r.start(), r.end(),
            r.symbols().size(), j.current, List.copyOf(j.done), List.copyOf(j.failed), j.note, j.startedAt,
            j.finishedAt, j.portfolio);
    }
}

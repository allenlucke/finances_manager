package llc.feelingfroggy.finances.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;
import llc.feelingfroggy.finances.domain.BacktestRun;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * One study across its symbols, read from the kept results (D-19).
 *
 * <p>Nothing is worked out again: an average here is the symbols' own averages weighted by how
 * many trades each made, and a share of days or a largest drop is the middle symbol's.
 * {@code warnings} come first for a person, as everywhere. {@code portfolio} is there only for a rule
 * that held many symbols at once, which has one run and no symbols to put side by side.
 * {@code universe} names the list it ran on, and is null for the default one.
 */
public record StudySummary(String kind, String rule, String provider, List<String> warnings, Pooled whole,
                           Pooled inSample, Pooled outOfSample, List<Pooled> years, List<Pooled> readings,
                           List<Row> symbols, Portfolio portfolio, String universe) {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PLACES = 3;
    /** In on fewer days than this, a rule is not carrying what buy and hold carries. */
    private static final BigDecimal ALWAYS_IN = new BigDecimal(95);

    /** Per-trade averages in percent. {@code everyDay…} is null for a rule with no such baseline. */
    public record Pooled(String label, int symbols, int trades, BigDecimal avgGrossPct, BigDecimal avgCostPct,
                         BigDecimal avgNetPct, BigDecimal everyDayAvgNetPct, int madeMoney, int beatHold,
                         Integer beatEveryDay, Integer madeMoneyBeforeCosts, BigDecimal exposurePct,
                         BigDecimal maxDrawdownPct, BigDecimal holdMaxDrawdownPct) {
    }

    /**
     * One portfolio beside the whole list held equally, and beside SPY. Drops are positive. {@code held}
     * and {@code against} are as in {@link BacktestQuestionService.Portfolio}: where {@code against} is SPY
     * alone, the figures of the whole list are SPY's and the market's are null.
     */
    public record Portfolio(int size, int top, String holds, String held, String against, BigDecimal returnPct, BigDecimal returnBeforeCostsPct,
                            BigDecimal wholeListReturnPct, BigDecimal marketReturnPct,
                            BigDecimal maxDrawdownPct, BigDecimal wholeListMaxDrawdownPct,
                            BigDecimal marketMaxDrawdownPct) {
    }

    public record Row(String symbol, Long runId, int trades, BigDecimal avgGrossPct, BigDecimal avgCostPct,
                      BigDecimal avgNetPct, BigDecimal everyDayAvgNetPct, BigDecimal heldOutAvgNetPct,
                      BigDecimal totalReturnPct, BigDecimal benchmarkReturnPct, BigDecimal exposurePct,
                      BigDecimal maxDrawdownPct, BigDecimal holdMaxDrawdownPct) {
    }

    /** {@code newestFirst}: every run of one question. The newest of each symbol counts. */
    static StudySummary of(List<BacktestRun> newestFirst) {
        var bySymbol = new TreeMap<String, BacktestRun>();
        newestFirst.forEach(run -> bySymbol.putIfAbsent(run.getSecurity().getSymbol(), run));
        var studies = new ArrayList<JsonNode>();
        var rows = new ArrayList<Row>();
        for (var run : bySymbol.values()) {
            JsonNode study = JSON.readTree(run.getResult()).path("study");
            if (!study.isObject()) {
                throw new llc.feelingfroggy.finances.domain.DomainRuleViolation(
                    "That backtest is not part of a study.");
            }
            studies.add(study);
            JsonNode whole = study.path("whole");
            rows.add(new Row(run.getSecurity().getSymbol(), run.getId(), whole.path("trades").asInt(),
                number(whole, "avg_gross_pct"), number(whole, "avg_cost_pct"), number(whole, "avg_net_pct"),
                number(whole, "every_day_avg_net_pct"), number(study.path("out_of_sample"), "avg_net_pct"),
                number(whole, "total_return_pct"), number(whole, "benchmark_return_pct"),
                number(whole, "exposure_pct"), number(whole, "max_drawdown_pct"),
                number(whole, "benchmark_max_drawdown_pct")));
        }
        Pooled whole = one("Whole period", studies, s -> s.path("whole"));
        var first = bySymbol.values().iterator().next();
        Portfolio portfolio = portfolio(studies.getFirst());
        // A portfolio is one run, so what that run said of itself is all there is to say.
        var warnings = portfolio == null ? warnings(first.getProvider(), whole, studies.getFirst())
            : first.getWarnings() == null ? List.<String>of() : List.of(first.getWarnings().split("\n"));
        return new StudySummary(first.getKind(), studies.getFirst().path("rule").asString(), first.getProvider(),
            warnings, whole,
            one("In sample", studies, s -> s.path("in_sample")),
            one("Out of sample", studies, s -> s.path("out_of_sample")), many(studies, "years"),
            many(studies, "readings"), rows, portfolio,
            text(studies.getFirst(), "universe"));
    }

    private static Portfolio portfolio(JsonNode study) {
        JsonNode held = study.path("portfolio");
        JsonNode whole = study.path("whole");
        return !held.isObject() ? null : new Portfolio(held.path("size").asInt(), held.path("top").asInt(),
            text(held, "holds"), text(held, "held"), text(held, "against"),
            number(whole, "total_return_pct"), number(whole, "total_gross_return_pct"),
            number(whole, "benchmark_return_pct"), number(whole, "spy_return_pct"),
            number(whole, "max_drawdown_pct"), number(whole, "benchmark_max_drawdown_pct"),
            number(whole, "spy_max_drawdown_pct"));
    }

    private static List<String> warnings(String provider, Pooled whole, JsonNode study) {
        var out = new ArrayList<String>();
        if ("fake".equals(provider)) {
            out.add("These bars are fake. The result says nothing about any market.");
        }
        if (whole.trades() == 0) {
            out.add("The rule never bought anything.");
            return out;
        }
        if (whole.everyDayAvgNetPct() != null && whole.avgNetPct().compareTo(whole.everyDayAvgNetPct()) <= 0) {
            out.add("The signal adds nothing: its trades averaged " + whole.avgNetPct() + "% after costs, and "
                + "buying every morning with no signal averaged " + whole.everyDayAvgNetPct() + "%.");
        }
        if (whole.avgGrossPct().compareTo(whole.avgCostPct()) <= 0) {
            out.add("The move does not cover its cost: the average trade moved " + whole.avgGrossPct()
                + "% before costs, and costs took " + whole.avgCostPct() + "%.");
        }
        if (whole.madeMoneyBeforeCosts() != null && whole.madeMoneyBeforeCosts() > whole.madeMoney()) {
            out.add("Before costs it made money on " + whole.madeMoneyBeforeCosts() + " of " + whole.symbols()
                + (whole.symbols() == 1 ? " symbol" : " symbols") + ", and after costs on " + whole.madeMoney() + ".");
        }
        String middle = whole.symbols() > 1 ? " on the middle symbol" : "";
        if (whole.exposurePct() != null && whole.exposurePct().compareTo(ALWAYS_IN) < 0) {
            out.add("It held shares on " + whole.exposurePct() + "% of the days" + middle + " and was in cash on "
                + "the rest, which earns nothing here. Buy and hold is always in, so the two did not carry the "
                + "same risk.");
        }
        if (whole.maxDrawdownPct() != null) {
            out.add("The largest drop from a high was " + whole.maxDrawdownPct() + "%" + middle + ", against "
                + whole.holdMaxDrawdownPct() + "% for buy and hold.");
        }
        study.path("cautions").forEach(caution -> out.add(caution.asString()));
        out.add("Each fill is assumed to be " + number(study, "slippage_bps").toPlainString()
            + " bps worse than the price that printed.");
        if (whole.symbols() > 1) {
            out.add("Stocks rise and fall together, so " + whole.trades() + " trades over " + whole.symbols()
                + " symbols are worth far fewer than " + whole.trades() + " separate tries.");
            out.add("The best symbol in a list looks better than it is. Do not pick one from this table.");
            // Another list has said how it was chosen, in its cautions.
            if (text(study, "universe") == null) {
                out.add("These symbols were picked knowing they lasted until now. That helps any rule that only "
                    + "buys, and buy and hold too.");
            }
        }
        return out;
    }

    private static Pooled one(String label, List<JsonNode> studies, Function<JsonNode, JsonNode> part) {
        var slices = studies.stream().map(part).filter(JsonNode::isObject).toList();
        return slices.isEmpty() ? null : pool(label, slices);
    }

    /** The slices with the same label, pooled, in the order the labels first appear or by name for years. */
    private static List<Pooled> many(List<JsonNode> studies, String list) {
        Map<String, List<JsonNode>> byLabel = "years".equals(list) ? new TreeMap<>() : new LinkedHashMap<>();
        for (var study : studies) {
            for (var slice : study.path(list)) {
                byLabel.computeIfAbsent(slice.path("label").asString(), k -> new ArrayList<>()).add(slice);
            }
        }
        return byLabel.entrySet().stream().map(e -> pool(e.getKey(), e.getValue())).toList();
    }

    private static Pooled pool(String label, List<JsonNode> slices) {
        BigDecimal everyDay = average(slices, "every_day_avg_net_pct", "every_day_trades");
        return new Pooled(label, slices.size(), slices.stream().mapToInt(s -> s.path("trades").asInt()).sum(),
            average(slices, "avg_gross_pct", "trades"), average(slices, "avg_cost_pct", "trades"),
            average(slices, "avg_net_pct", "trades"), everyDay,
            count(slices, s -> number(s, "total_return_pct").signum() > 0),
            count(slices, s -> number(s, "total_return_pct").compareTo(number(s, "benchmark_return_pct")) > 0),
            everyDay == null ? null : count(slices, s -> number(s, "avg_net_pct") != null
                && number(s, "avg_net_pct").compareTo(number(s, "every_day_avg_net_pct")) > 0),
            // Results kept from before these were measured do not have them, and that is not a zero.
            slices.stream().anyMatch(s -> number(s, "total_gross_return_pct") == null) ? null
                : count(slices, s -> number(s, "total_gross_return_pct").signum() > 0),
            median(slices, "exposure_pct"), median(slices, "max_drawdown_pct"),
            median(slices, "benchmark_max_drawdown_pct"));
    }

    /** The middle symbol's, or halfway between the middle two. Null when any symbol does not have it. */
    private static BigDecimal median(List<JsonNode> slices, String figure) {
        var values = new ArrayList<BigDecimal>();
        for (var slice : slices) {
            BigDecimal value = number(slice, figure);
            if (value == null) {
                return null;
            }
            values.add(value);
        }
        values.sort(null);
        int n = values.size();
        return values.get((n - 1) / 2).add(values.get(n / 2)).divide(BigDecimal.TWO, 2, RoundingMode.HALF_UP);
    }

    private static int count(List<JsonNode> slices, Predicate<JsonNode> test) {
        return (int) slices.stream().filter(test).count();
    }

    private static BigDecimal average(List<JsonNode> slices, String figure, String weight) {
        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal weights = BigDecimal.ZERO;
        for (var slice : slices) {
            BigDecimal value = number(slice, figure);
            BigDecimal n = number(slice, weight);
            if (value != null && n != null) {
                sum = sum.add(value.multiply(n));
                weights = weights.add(n);
            }
        }
        return weights.signum() == 0 ? null : sum.divide(weights, PLACES, RoundingMode.HALF_UP);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asString();
    }

    private static BigDecimal number(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : new BigDecimal(value.asString());
    }
}

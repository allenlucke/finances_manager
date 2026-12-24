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
 * many trades each made. {@code warnings} come first for a person, as everywhere.
 */
public record StudySummary(String kind, String rule, String provider, List<String> warnings, Pooled whole,
                           Pooled inSample, Pooled outOfSample, List<Pooled> years, List<Pooled> readings,
                           List<Row> symbols) {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PLACES = 3;

    /** Per-trade averages in percent. {@code everyDay…} is null for a rule with no such baseline. */
    public record Pooled(String label, int symbols, int trades, BigDecimal avgGrossPct, BigDecimal avgCostPct,
                         BigDecimal avgNetPct, BigDecimal everyDayAvgNetPct, int madeMoney, int beatHold,
                         Integer beatEveryDay) {
    }

    public record Row(String symbol, Long runId, int trades, BigDecimal avgGrossPct, BigDecimal avgCostPct,
                      BigDecimal avgNetPct, BigDecimal everyDayAvgNetPct, BigDecimal heldOutAvgNetPct,
                      BigDecimal totalReturnPct, BigDecimal benchmarkReturnPct) {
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
                number(whole, "total_return_pct"), number(whole, "benchmark_return_pct")));
        }
        Pooled whole = one("Whole period", studies, s -> s.path("whole"));
        var first = bySymbol.values().iterator().next();
        return new StudySummary(first.getKind(), studies.getFirst().path("rule").asString(), first.getProvider(),
            warnings(first.getProvider(), whole, studies.getFirst()), whole,
            one("In sample", studies, s -> s.path("in_sample")),
            one("Out of sample", studies, s -> s.path("out_of_sample")), many(studies, "years"),
            many(studies, "readings"), rows);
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
        out.add("Each fill is assumed to be " + number(study, "slippage_bps").toPlainString()
            + " bps worse than the price that printed.");
        if (whole.symbols() > 1) {
            out.add("Stocks rise and fall together, so " + whole.trades() + " trades over " + whole.symbols()
                + " symbols are worth far fewer than " + whole.trades() + " separate tries.");
            out.add("The best symbol in a list looks better than it is. Do not pick one from this table.");
            out.add("These symbols were picked knowing they lasted until now. That helps any rule that only "
                + "buys, and buy and hold too.");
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
                && number(s, "avg_net_pct").compareTo(number(s, "every_day_avg_net_pct")) > 0));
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

    private static BigDecimal number(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : new BigDecimal(value.asString());
    }
}

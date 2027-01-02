package llc.feelingfroggy.finances.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import llc.feelingfroggy.finances.ai.MarketDataClient.InsiderFiling;
import llc.feelingfroggy.finances.ai.MarketDataClient.InsiderOwner;
import llc.feelingfroggy.finances.ai.MarketDataClient.InsiderTrade;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

@DisplayName("Which insider filing is a purchase worth recording")
class InsiderPurchaseRulesTest {

    private static final InsiderOwner DIRECTOR = new InsiderOwner(false, true, false);
    private static final InsiderOwner OFFICER = new InsiderOwner(true, false, false);
    private static final InsiderOwner TEN_PERCENT = new InsiderOwner(false, false, true);

    private static InsiderTrade bought(String shares, String price) {
        return new InsiderTrade("P", true, new BigDecimal(shares), price == null ? null : new BigDecimal(price));
    }

    private static InsiderTrade sold(String shares, String price) {
        return new InsiderTrade("S", false, new BigDecimal(shares), new BigDecimal(price));
    }

    private static InsiderFiling filing(String form, List<InsiderOwner> owners, InsiderTrade... trades) {
        return new InsiderFiling("0009900001-26-000001", "found", null, null, form, null, 9900001L, "Example Corp",
            "ZZEX", owners, Arrays.asList(trades));
    }

    static Stream<Arguments> table() {
        var one = List.of(DIRECTOR);
        var enough = bought("10000", "25.00");
        return Stream.of(
            Arguments.of("exactly $250,000", filing("4", one, enough), false, "recorded"),
            Arguments.of("$249,999", filing("4", one, bought("10000", "24.9999")), false, "too_small"),
            Arguments.of("two lots that come to it", filing("4", one, bought("6000", "25.00"), bought("4000", "25.10")),
                false, "recorded"),
            Arguments.of("an amendment", filing("4/A", one, enough), false, "amendment"),
            Arguments.of("another form", filing("5", one, enough), false, "unreadable"),
            Arguments.of("two owners", filing("4", List.of(DIRECTOR, OFFICER), enough), false, "owners"),
            Arguments.of("no owner", filing("4", List.of(), enough), false, "owners"),
            Arguments.of("ten percent and nothing else", filing("4", List.of(TEN_PERCENT), enough), false, "not_an_insider"),
            Arguments.of("a sale", filing("4", one, sold("10000", "25.00")), false, "no_purchase"),
            Arguments.of("a sale does not add to a purchase", filing("4", one, bought("5000", "25.00"),
                sold("5000", "25.00")), false, "too_small"),
            Arguments.of("an award", filing("4", one, new InsiderTrade("A", true, new BigDecimal("10000"),
                new BigDecimal("25"))), false, "no_purchase"),
            Arguments.of("a purchase said to be disposed of", filing("4", one, new InsiderTrade("P", false,
                new BigDecimal("10000"), new BigDecimal("25"))), false, "no_purchase"),
            Arguments.of("a price only in a footnote", filing("4", one, enough, bought("10", null)), false, "not_priced"),
            Arguments.of("exactly $5.00", filing("4", one, bought("50000", "5.00")), false, "recorded"),
            Arguments.of("$4.99", filing("4", one, bought("60000", "4.99")), false, "low_price"),
            Arguments.of("one lot of two at $4.99", filing("4", one, enough, bought("10", "4.99")), false, "low_price"),
            Arguments.of("the company again", filing("4", one, enough), true, "company_repeated"));
    }

    @ParameterizedTest(name = "{0}: {3}")
    @MethodSource("table")
    void judged(String what, InsiderFiling filing, boolean recordedBefore, String verdict) {
        assertThat(InsiderPurchaseRules.judge(filing, recordedBefore).verdict()).as(what).isEqualTo(verdict);
    }

    @Test
    @DisplayName("what is kept is the dollars, the lowest price and what the owner is")
    void kept() {
        var two = filing("4", List.of(new InsiderOwner(true, true, true)), bought("6000", "25.00"), bought("4000", "25.10"));
        var judged = InsiderPurchaseRules.judge(two, false);
        assertThat(judged.dollars()).isEqualByComparingTo("250400");
        assertThat(judged.lowestPrice()).isEqualByComparingTo("25");
        assertThat(judged.relationship()).isEqualTo("officer and director");
        assertThat(InsiderPurchaseRules.judge(filing("4", List.of(OFFICER), bought("10000", "25")), false).relationship())
            .isEqualTo("officer");
    }

    @ParameterizedTest(name = "\"{0}\" is {1}")
    @CsvSource(nullValues = "-", value = {"aapl,AAPL", "' MSFT ',MSFT", "(ZZEX),ZZEX", "NYSE: ZZEX,ZZEX", "ZZEX-B,ZZEX.B",
        "ZZEX.B,ZZEX.B", "NONE,-", "N/A,-", "'',-", "'ZZEX, ZZEXW',-", "-,-", "not listed,-"})
    void tickers(String written, String ticker) {
        assertThat(InsiderPurchaseRules.ticker(written)).isEqualTo(ticker);
    }
}

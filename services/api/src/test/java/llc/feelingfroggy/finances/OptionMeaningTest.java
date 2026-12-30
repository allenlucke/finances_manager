package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import llc.feelingfroggy.finances.domain.OptionMeaning;
import llc.feelingfroggy.finances.domain.OptionTerms;
import llc.feelingfroggy.finances.domain.Security;
import llc.feelingfroggy.finances.domain.TradeOrder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** What an option order means, against figures worked out by hand (M13f). */
@DisplayName("What an option order means")
class OptionMeaningTest {

    private static final LocalDate JANUARY = LocalDate.of(2027, 1, 15);

    private static TradeOrder order(String intent, String side, String contract, String strike, String kind,
                                    String basis, int contracts, String limit) {
        return new TradeOrder(1L, new Security(1L, "AAPL", null, "unknown", false), "paper", side,
            new BigDecimal(contracts), "limit", new BigDecimal(limit), "day", "person", null,
            new OptionTerms(intent, contract, JANUARY, new BigDecimal(strike), kind,
                basis == null ? null : new BigDecimal(basis)));
    }

    private static TradeOrder call(String basis) {
        return order("covered_call", "sell", "AAPL270115C00350000", "350", "call", basis, 2, "3.10");
    }

    @Test
    @DisplayName("a covered call: 2 at 350 for 3.10, on shares that cost 300")
    void coveredCall() {
        var order = call("300");
        var meaning = OptionMeaning.of(order);

        // 200 shares. 3.10 x 200 = 620. 350 x 200 = 70,000. 300 - 3.10 = 296.90. 50 x 200 + 620 = 10,620.
        assertThat(meaning.premium()).isEqualByComparingTo("620");
        assertThat(meaning.obligation()).isEqualByComparingTo("70000");
        assertThat(meaning.breakEven()).isEqualByComparingTo("296.90");
        assertThat(meaning.mostMade()).isEqualByComparingTo("10620");
        assertThat(meaning.mostLost()).isNull();
        assertThat(meaning.says()).containsExactly(
            "You take in at least $620.00 if it fills: $3.10 a share for 200 shares.",
            "If AAPL is above $350.00 on Jan 15, 2027, the 200 shares are sold at $350.00 each, $70,000.00 in all, "
                + "whatever the price is then.",
            "The holder can take the shares at that price on any day before then too.",
            "The shares cost $300.00 each in the paper account. With the premium, the two together break even at "
                + "$296.90 a share.",
            "The most that can be made on the shares and the premium together is $10,620.00, however high AAPL goes.",
            "If AAPL falls, the loss on the shares is still yours, less the premium.");
        // The cap counts what is promised.
        assertThat(order.getNotionalEstimate()).isEqualByComparingTo("70000");
        assertThat(order.describe()).isEqualTo("sell 2 covered AAPL $350.00 calls that expire on Jan 15, 2027, at a "
            + "limit of $3.10 a share (paper)");
    }

    @Test
    @DisplayName("a call below what the shares cost loses at best, and an unknown cost is said to be unknown")
    void coveredCallAtALoss() {
        // (350 - 360) x 200 + 620 = -1,380.
        assertThat(OptionMeaning.of(call("360")).says()).contains(
            "Sold at that strike, the shares and the premium together lose $1,380.00, and that is the best they can do.");

        var unknown = OptionMeaning.of(call(null));
        assertThat(unknown.breakEven()).isNull();
        assertThat(unknown.mostMade()).isNull();
        assertThat(unknown.says()).contains("The broker did not say what the shares cost, so the break-even and the "
            + "most that can be made are not known.");
    }

    @Test
    @DisplayName("a cash-secured put: 2 at 300 for 4.20")
    void securedPut() {
        var order = order("cash_secured_put", "sell", "AAPL270115P00300000", "300", "put", null, 2, "4.20");
        var meaning = OptionMeaning.of(order);

        // 4.20 x 200 = 840. 300 x 200 = 60,000. 300 - 4.20 = 295.80, and that x 200 = 59,160.
        assertThat(meaning.premium()).isEqualByComparingTo("840");
        assertThat(meaning.obligation()).isEqualByComparingTo("60000");
        assertThat(meaning.breakEven()).isEqualByComparingTo("295.80");
        assertThat(meaning.mostMade()).isEqualByComparingTo("840");
        assertThat(meaning.mostLost()).isEqualByComparingTo("59160");
        assertThat(meaning.says()).containsExactly(
            "You take in at least $840.00 if it fills: $4.20 a share for 200 shares.",
            "If AAPL is below $300.00 on Jan 15, 2027, you buy 200 shares at $300.00 each, $60,000.00 in all, "
                + "whatever the price is then.",
            "The holder can make you buy them at that price on any day before then too.",
            "With the premium, it breaks even at $295.80 a share.",
            "The most that can be made is the premium, $840.00.",
            "The most that can be lost is $59,160.00, if AAPL goes to nothing.");
        assertThat(order.getNotionalEstimate()).isEqualByComparingTo("60000");
    }

    @Test
    @DisplayName("buying back dearer than it was sold is said to lose, and counts at what it can cost")
    void boughtBackAtALoss() {
        // Taken in: 3.10 x 200 = 620. Paid: 5.00 x 200 = 1,000.
        var order = order("buy_to_close", "buy", "AAPL270115C00350000", "350", "call", "3.10", 2, "5.00");
        assertThat(OptionMeaning.of(order).says()).containsExactly(
            "You pay at most $1,000.00: $5.00 a share for 200 shares.",
            "They brought in $620.00 when sold, so at this limit the two together lose $380.00.",
            "Once they are bought back, nothing more is owed on them.");
        assertThat(order.getNotionalEstimate()).isEqualByComparingTo("1000");
    }

    @Test
    @DisplayName("nothing it says calls it safe, likely or income")
    void noPromises() {
        for (var order : java.util.List.of(call("300"),
            order("cash_secured_put", "sell", "AAPL270115P00300000", "300", "put", null, 1, "4.20"))) {
            assertThat(String.join(" ", OptionMeaning.of(order).says()).toLowerCase(java.util.Locale.ROOT))
                .doesNotContain("safe").doesNotContain("income").doesNotContain("likely").doesNotContain("chance")
                .doesNotContain("\u2014");
        }
    }
}

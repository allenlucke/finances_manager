package llc.feelingfroggy.finances.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import llc.feelingfroggy.finances.service.IndexTrack.Flow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The money-weighted rate, against answers that can be checked with a pencil. */
@DisplayName("A rate that takes the timing of the money into account")
class IndexTrackTest {

    private static final LocalDate START = LocalDate.of(2023, 1, 2);
    private static final LocalDate AFTER_ONE = START.plusDays(365);
    private static final LocalDate AFTER_TWO = START.plusDays(730);

    private static Flow flow(LocalDate day, String amount) {
        return new Flow(day, new BigDecimal(amount));
    }

    private static BigDecimal rate(List<Flow> flows, LocalDate end, String left) {
        return IndexTrack.rate(flows, List.of(flow(end, left)));
    }

    @Test
    @DisplayName("1,000 that became 1,210 in two years grew 10.0% a year")
    void oneDeposit() {
        assertThat(rate(List.of(flow(START, "1000")), AFTER_TWO, "1210")).isEqualByComparingTo("10.0");
    }

    @Test
    @DisplayName("1,000 now and 1,000 a year later at 10% are 1,210 and 1,100")
    void twoDeposits() {
        assertThat(rate(List.of(flow(START, "1000"), flow(AFTER_ONE, "1000")), AFTER_TWO, "2310")).isEqualByComparingTo("10.0");
    }

    @Test
    @DisplayName("1,000 at 10% with 500 taken out after a year leaves 660")
    void aWithdrawal() {
        assertThat(rate(List.of(flow(START, "1000"), flow(AFTER_ONE, "-500")), AFTER_TWO, "660")).isEqualByComparingTo("10.0");
    }

    @Test
    @DisplayName("a loss is below zero, and no change is zero")
    void aLoss() {
        assertThat(rate(List.of(flow(START, "1000")), AFTER_TWO, "810")).isEqualByComparingTo("-10.0");
        assertThat(rate(List.of(flow(START, "1000")), AFTER_TWO, "1000")).isEqualByComparingTo("0.0");
    }

    @Test
    @DisplayName("under a year it is over the days themselves, and never stretched to a year")
    void aShortRecord() {
        assertThat(rate(List.of(flow(START, "1000")), START.plusDays(30), "1020")).isEqualByComparingTo("2.0");
    }

    @Test
    @DisplayName("two accounts that end on different days each count from their own end")
    void twoEnds() {
        assertThat(IndexTrack.rate(List.of(flow(START, "1000"), flow(START, "1000")),
            List.of(flow(AFTER_ONE, "1100"), flow(AFTER_TWO, "1210")))).isEqualByComparingTo("10.0");
    }

    @Test
    @DisplayName("nothing put in has no rate")
    void nothing() {
        assertThat(rate(List.of(), AFTER_ONE, "100")).isNull();
    }
}

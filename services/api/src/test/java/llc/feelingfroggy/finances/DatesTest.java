package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import llc.feelingfroggy.finances.domain.Dates;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The one way a date is written in a sentence, matching the web's. */
@DisplayName("Dates in sentences")
class DatesTest {

    @Test
    @DisplayName("a date and a moment, in plain characters")
    void dateAndMoment() {
        assertThat(Dates.date(LocalDate.of(2026, 12, 9))).isEqualTo("Dec 9, 2026");
        // Past midnight in UTC and still the evening before where the person is.
        assertThat(Dates.moment(Instant.parse("2026-12-24T00:19:00Z"), ZoneId.of("America/Chicago")))
            .isEqualTo("Dec 23, 2026, 6:19 PM");
    }
}

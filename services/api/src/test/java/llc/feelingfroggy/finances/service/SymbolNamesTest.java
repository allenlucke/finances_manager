package llc.feelingfroggy.finances.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What a symbol is called, and where in a text that is said. */
@DisplayName("The name beside a ticker")
class SymbolNamesTest {

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(delimiter = '|', value = {
        "Apple Inc. Common Stock | Apple",
        "Microsoft Corporation Common Stock | Microsoft",
        "Alphabet Inc. Class C Capital Stock | Alphabet",
        "Example Platforms, Inc. Class A Common Stock | Example Platforms",
        "Example.com, Inc. Common Stock, $0.01 par value per share | Example.com",
        "Example Motor Company Common Stock (DE) | Example Motor Company",
        "Example Holdings plc Class A Ordinary Shares | Example Holdings",
        "Example Chips Co., Ltd. American Depositary Shares, each representing five ordinary shares | Example Chips Co.",
        "EXAMPLE OIL PLC SPONSORED ADR | EXAMPLE OIL",
        "Example Pipelines L.P. Common Units | Example Pipelines L.P.",
        "'  Example   Bond ETF ' | Example Bond ETF",
        // Near misses: these words are part of the name.
        "Example Common Stock Index Fund | Example Common Stock Index Fund",
        "Example Trust Series 1 | Example Trust Series 1",
        "Example Bond Fund Class K6 | Example Bond Fund Class K6",
        "First Class Holdings | First Class Holdings",
        "Example Incubator | Example Incubator",
        "Income Corp of America | Income Corp of America",
        "Example Bank Depositary Shares Series A Preferred | Example Bank Depositary Shares Series A Preferred",
        "The Corporation | The Corporation",
        "Common Stock | Common Stock",
    })
    void shown(String raw, String name) {
        assertThat(SymbolNames.shown("XYZ", raw)).isEqualTo(name);
    }

    @Test
    @DisplayName("no name, an empty one, and the ticker again are no name")
    void nothingToSay() {
        assertThat(SymbolNames.shown("XYZ", null)).isNull();
        assertThat(SymbolNames.shown("XYZ", "  ")).isNull();
        assertThat(SymbolNames.shown("XYZ", "xyz Common Stock")).isNull();
        // Characters that do not show, or turn the text around, do not get through.
        assertThat(SymbolNames.shown("XYZ", "Example\u202E\nBond ETF")).isEqualTo("Example Bond ETF");
    }

    private final SymbolNames.Known known = new SymbolNames.Known(Map.of("XYZ", "Example QQQ Bond ETF", "QQQ",
        "Example Trust", "K", "Example Cereal", "PM", "Example Tobacco", "BRK.B", "Example $1 Holdings", "BTC/USD", "Bitcoin"));

    @Test
    @DisplayName("each share is in full the first time and a ticker after that, over all the lines")
    void onlyTheFirst() {
        var said = new HashSet<String>();
        assertThat(known.firstInFull("• XYZ +3% and XYZ again, with QQQ.", said))
            .isEqualTo("• XYZ (Example QQQ Bond ETF) +3% and XYZ again, with QQQ (Example Trust).");
        assertThat(known.firstInFull("• XYZ (Example QQQ Bond ETF) is above 10: 11", said)).isEqualTo("• XYZ is above 10: 11");
        assertThat(known.firstInFull("BRK.B, BTC/USD and ABC", said))
            .isEqualTo("BRK.B (Example $1 Holdings), BTC/USD (Bitcoin) and ABC");
    }

    @Test
    @DisplayName("a part of a word, a form and the time of day are not a share")
    void notAShare() {
        for (String text : List.of("XYZZ filed an 8-K (Jun 2, 2026, 4:30 PM)", "BRK.A and K.B, AXYZ, Xyz", "AT&K")) {
            assertThat(known.firstInFull(text, new HashSet<>())).isEqualTo(text);
            assertThat(known.leftOut(text)).isEmpty();
        }
        assertThat(known.leftOut("PM filed its results.")).extracting(SymbolNames.Name::name).containsExactly("Example Tobacco");
    }

    @Test
    @DisplayName("what is left out is what the text has by ticker only, in its order, and a name from before counts as one")
    void leftOut() {
        assertThat(known.leftOut("QQQ moved.\n• XYZ moved. QQQ again. ABC too."))
            .containsExactly(new SymbolNames.Name("QQQ", "Example Trust"), new SymbolNames.Name("XYZ", "Example QQQ Bond ETF"));
        // The QQQ inside the other one's name is no mention of it.
        assertThat(known.leftOut("XYZ (Example QQQ Bond ETF) moved. XYZ again.")).isEmpty();
        assertThat(known.leftOut("QQQ (What it was called) moved.")).isEmpty();
        assertThat(new SymbolNames.Known(Map.of()).leftOut("QQQ moved.")).isEmpty();
    }
}

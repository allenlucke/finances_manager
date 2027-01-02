package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import llc.feelingfroggy.finances.ai.MarketDataClient;
import llc.feelingfroggy.finances.config.AiServiceProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

@DisplayName("The market-data client")
class MarketDataClientTest {

    private static MarketDataClient clientFor(int status, String body) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
            server.stop(0);
        });
        server.start();
        return new MarketDataClient(new AiServiceProperties(
            "http://localhost:" + server.getAddress().getPort(), Duration.ofSeconds(5)), RestClient.builder());
    }

    @Test
    @DisplayName("quotes arrive as decimals with the vendor's own timestamp")
    void parsesQuotes() throws IOException {
        var client = clientFor(200, """
            {"provider":"alpaca","quotes":[{"symbol":"AAPL","price":"189.30","previous_close":"187.10",
             "as_of":"2026-09-25T19:59:58Z","source":"alpaca"}],"warnings":["NOPE: no quote from Alpaca"]}
            """);

        var response = client.quotes(List.of("AAPL", "NOPE"), List.of());

        assertThat(response.provider()).isEqualTo("alpaca");
        assertThat(response.quotes()).hasSize(1);
        assertThat(response.quotes().getFirst().price()).isEqualByComparingTo(new BigDecimal("189.30"));
        assertThat(response.quotes().getFirst().asOf()).isEqualTo(Instant.parse("2026-09-25T19:59:58Z"));
        assertThat(response.safeWarnings()).containsExactly("NOPE: no quote from Alpaca");
    }

    @Test
    @DisplayName("a 503 is 'market data is off', carrying the service's sentence")
    void offIsAState() throws IOException {
        var client = clientFor(503, "{\"detail\":\"MARKET_DATA_PROVIDER is 'none'. Set it to 'alpaca' …\"}");

        assertThatThrownBy(() -> client.quotes(List.of("AAPL"), List.of()))
            .isInstanceOf(MarketDataClient.MarketDataOff.class)
            .hasMessageContaining("MARKET_DATA_PROVIDER");
    }

    @Test
    @DisplayName("a vendor refusal relayed as 502 is a fault with the service's sentence")
    void refusalIsAFault() throws IOException {
        var client = clientFor(502, "{\"detail\":\"Alpaca refused the API key\"}");

        assertThatThrownBy(() -> client.quotes(List.of("AAPL"), List.of()))
            .isInstanceOf(llc.feelingfroggy.finances.ai.AiServiceClient.AiServiceException.class)
            .hasMessage("Alpaca refused the API key");
    }

    @Test
    @DisplayName("a closing price, what nobody carries, and the fund source all cross the wire")
    void parsesTheSecondSource() throws IOException {
        var response = clientFor(200, """
            {"provider":"alpaca","quotes":[{"symbol":"VFINX","price":"141.92","previous_close":"141.07",
             "as_of":"2026-12-23T21:00:00Z","close_date":"2026-12-23","source":"tiingo"}],"warnings":[],
             "second_source":"tiingo","not_carried":["PLANTRUST"]}
            """).quotes(List.of("VFINX", "PLANTRUST"), List.of("VFINX", "PLANTRUST"));

        assertThat(response.quotes().getFirst().closeDate()).isEqualTo("2026-12-23");
        assertThat(response.quotes().getFirst().source()).isEqualTo("tiingo");
        assertThat(response.secondSource()).isEqualTo("tiingo");
        assertThat(response.safeNotCarried()).containsExactly("PLANTRUST");

        var status = clientFor(200, """
            {"provider":"alpaca","available":true,"detail":null,"fund_source":"tiingo",
             "fund_source_detail":"Mutual funds are priced by Tiingo, once a day at the close."}
            """).status();
        assertThat(status.fundSource()).isEqualTo("tiingo");
        assertThat(status.fundSourceDetail()).startsWith("Mutual funds are priced by Tiingo");
    }

    @Test
    @DisplayName("daily closes cross the wire with the split, the gaps and why nobody could be asked")
    void parsesCloses() throws IOException {
        var answer = clientFor(200, """
            {"symbol":"ZZTEST","source":"alpaca","closes":[{"date":"2025-06-10","close":"9.90",
             "split_factor":"10","source":"alpaca","closes_at":"2025-06-11T05:00:00Z"}],"outcome":"could_not_ask","missing":["2025-06-11"],
             "second_asked":true,"detail":"Tiingo's request limit is used up for now"}
            """).closes("ZZTEST", LocalDate.of(2025, 6, 10), LocalDate.of(2025, 6, 11), true);

        assertThat(answer.outcome()).isEqualTo("could_not_ask");
        assertThat(answer.secondAsked()).isTrue();
        assertThat(answer.missing()).containsExactly(LocalDate.of(2025, 6, 11));
        assertThat(answer.detail()).startsWith("Tiingo");
        var close = answer.closes().getFirst();
        assertThat(close.date()).isEqualTo("2025-06-10");
        assertThat(close.close()).isEqualByComparingTo("9.90");
        assertThat(close.splitFactor()).isEqualByComparingTo("10");
        assertThat(close.source()).isEqualTo("alpaca");
        assertThat(close.closesAt().toInstant()).isEqualTo("2025-06-11T05:00:00Z");
    }

    @Test
    @DisplayName("new insider filings, one filing, the day's hours and live quotes cross the wire, and a null stays one")
    void parsesTheInsiderRecord() throws IOException {
        var list = clientFor(200, """
            {"outcome":"found","detail":null,"quiet_seconds":null,"full":true,"unreadable":1,
             "answered_at":"2026-06-02T14:15:30Z","filings":[{"accession_number":"0009900001-26-000001","form":"4",
             "cik":9900077,"issuer_cik":9900001,"accepted_at":"2026-06-02T10:15:07-04:00"}]}
            """).insiderNewest();
        assertThat(list.full()).isTrue();
        assertThat(list.answeredAt()).isEqualTo("2026-06-02T14:15:30Z");
        assertThat(list.safeFilings().getFirst().issuerCik()).isEqualTo(9900001L);
        assertThat(list.safeFilings().getFirst().acceptedAt()).isEqualTo("2026-06-02T14:15:07Z");
        assertThat(clientFor(200, """
            {"outcome":"could_not_ask","detail":"The SEC refused the request (429)","quiet_seconds":3600,"filings":[],
             "full":false,"unreadable":0,"answered_at":null}
            """).insiderNewest().quietSeconds()).isEqualTo(3600);

        var filing = clientFor(200, """
            {"accession_number":"0009900001-26-000001","outcome":"found","form":"4",
             "accepted_at":"2026-06-02T10:15:07-04:00","issuer_cik":9900001,"issuer_name":"Example Corp","symbol":"ZZEX",
             "owners":[{"officer":false,"director":true,"ten_percent":false}],
             "trades":[{"code":"P","acquired":true,"shares":"10000","price":"30.50"},
                       {"code":"P","acquired":true,"shares":"5","price":null}]}
            """).insiderFiling(9900077L, "0009900001-26-000001");
        assertThat(filing.acceptedAt()).isEqualTo("2026-06-02T14:15:07Z");
        assertThat(filing.safeOwners().getFirst().director()).isTrue();
        assertThat(filing.safeTrades().getFirst().price()).isEqualByComparingTo("30.50");
        assertThat(filing.safeTrades().getLast().price()).isNull();

        var day = clientFor(200, """
            {"day":"2026-06-02","opens_at":"2026-06-02T09:30:00-04:00","closes_at":"2026-06-02T16:00:00-04:00"}
            """).session(LocalDate.of(2026, 6, 2));
        assertThat(day.opensAt()).isEqualTo("2026-06-02T13:30:00Z");
        assertThat(day.closesAt()).isEqualTo("2026-06-02T20:00:00Z");

        var quote = clientFor(200, """
            {"quotes":[{"symbol":"AAPL","bid":null,"ask":"189.4","quoted_at":"2026-06-02T14:15:09.5Z","price":null,
             "traded_at":null,"source":"alpaca","feed":"iex"}]}
            """).liveQuotes(List.of("AAPL", "SPY")).quotes().getFirst();
        assertThat(quote.ask()).isEqualByComparingTo("189.4");
        assertThat(quote.bid()).isNull();
        assertThat(quote.feed()).isEqualTo("iex");
    }

    @Test
    @DisplayName("filings cross the wire with their items and words, and no contact is 'off' with the setting named")
    void parsesFilings() throws IOException {
        var answer = clientFor(200, """
            {"symbol":"AAPL","outcome":"found","source":"sec","second_asked":false,"detail":null,
             "since":"2025-12-30","cik":320193,"filings":[{"accession_number":"0000320193-26-000024","form":"8-K",
             "filed_on":"2026-11-02","accepted_at":"2026-11-02T21:30:23Z","items":["2.02","9.01"],"kind":"results",
             "words":["results"],"primary_document":"aapl-20261102.htm","url":"https://www.sec.gov/x"}]}
            """).filings("AAPL", LocalDate.of(2025, 12, 30));
        assertThat(answer.cik()).isEqualTo(320193L);
        var filing = answer.safeFilings().getFirst();
        assertThat(filing.accessionNumber()).isEqualTo("0000320193-26-000024");
        assertThat(filing.filedOn()).isEqualTo("2026-11-02");
        assertThat(filing.acceptedAt()).isEqualTo("2026-11-02T21:30:23Z");
        assertThat(filing.items()).containsExactly("2.02", "9.01");
        assertThat(filing.words()).containsExactly("results");
        assertThat(filing.primaryDocument()).isEqualTo("aapl-20261102.htm");

        var years = clientFor(200, """
            {"symbol":"AAPL","outcome":"found","source":"sec","since":"2018-06-02","cik":320193,"filings":[
             {"accession_number":"0000320193-20-000002","form":"8-K","filed_on":"2020-01-28",
              "accepted_at":"2020-01-28T21:30:00Z","items":["2.02"],"kind":"results","words":["results"]}]}
            """).resultsFilings("AAPL", LocalDate.of(2016, 1, 1), LocalDate.of(2026, 12, 30));
        assertThat(years.since()).as("how far back it got").isEqualTo("2018-06-02");
        assertThat(years.safeFilings()).extracting(MarketDataClient.WireFiling::filedOn)
            .containsExactly(LocalDate.of(2020, 1, 28));

        var off = clientFor(503, "{\"detail\":\"Set SEC_CONTACT_EMAIL.\"}");
        assertThatThrownBy(() -> off.filings("AAPL", LocalDate.of(2025, 12, 30)))
            .isInstanceOf(MarketDataClient.MarketDataOff.class).hasMessage("Set SEC_CONTACT_EMAIL.");
        assertThat(clientFor(200, "{\"provider\":\"none\",\"available\":false,\"filings_off\":\"Off.\"}")
            .status().filingsOff()).isEqualTo("Off.");
    }

    @Test
    @DisplayName("options cross the wire with what was not given left unsaid, and no source is 'off' in its words")
    void parsesOptions() throws IOException {
        var answer = clientFor(200, """
            {"symbol":"AAPL","outcome":"found","source":"alpaca","detail":null,"day":"2026-12-29",
             "until":"2027-02-12","price":"271","contracts":6,"whole":true,
             "expirations":[{"expires_on":"2027-01-15","strike":"270","straddle":"12.90","move_pct":"4.76"}],
             "skipped":[{"expires_on":"2027-01-02","why":"the 270 put is not listed"}],
             "call_volume":5700,"put_volume":1000,"put_call_ratio":"0.1754","call_open_interest":null,
             "put_open_interest":4010,"open_interest_date":"2026-12-28",
             "large":[{"kind":"call","strike":"270","expires_on":"2027-01-15","volume":5200,"open_interest":310}],
             "implied_volatility":null,"implied_volatility_expires_on":null,"notes":["A note."]}
            """).options("AAPL", LocalDate.of(2026, 12, 29), new BigDecimal("271"));
        assertThat(answer.safeExpirations().getFirst().movePct()).isEqualByComparingTo("4.76");
        assertThat(answer.safeExpirations().getFirst().expiresOn()).isEqualTo("2027-01-15");
        assertThat(answer.safeSkipped().getFirst().why()).isEqualTo("the 270 put is not listed");
        assertThat(answer.callVolume()).isEqualTo(5700);
        assertThat(answer.putCallRatio()).isEqualByComparingTo("0.1754");
        assertThat(answer.callOpenInterest()).isNull();
        assertThat(answer.putOpenInterest()).isEqualTo(4010);
        assertThat(answer.safeLarge().getFirst().openInterest()).isEqualTo(310);
        assertThat(answer.impliedVolatility()).isNull();

        var off = clientFor(503, "{\"detail\":\"The options watch is off.\"}");
        assertThatThrownBy(() -> off.options("AAPL", LocalDate.of(2026, 12, 29), BigDecimal.TEN))
            .isInstanceOf(MarketDataClient.MarketDataOff.class).hasMessage("The options watch is off.");
        assertThat(clientFor(200, "{\"provider\":\"none\",\"available\":false,\"options_off\":\"Off.\"}")
            .status().optionsOff()).isEqualTo("Off.");
    }

    @Test
    @DisplayName("what a symbol is, its payouts and its news cross the wire, and what was not said stays unsaid")
    void parsesASymbol() throws IOException {
        var about = clientFor(200, """
            {"symbol":"AAPL","outcome":"found","source":"alpaca","second_asked":false,"detail":null,
             "name":"Apple Inc.","exchange":"NASDAQ","asset_class":"us_equity","status":"active","tradable":true,
             "fractionable":null,"description":null,"priced_from":null,"priced_to":null}
            """).about("AAPL", true);
        assertThat(about.assetClass()).isEqualTo("us_equity");
        assertThat(about.tradable()).isTrue();
        assertThat(about.fractionable()).isNull();

        var actions = clientFor(200, """
            {"symbol":"AAPL","outcome":"found","source":"alpaca","second_asked":true,"detail":null,
             "since":"2021-12-26","dividends":[{"ex_date":"2026-11-09","amount":"0.26",
             "payable_date":"2026-11-13","special":false}],
             "splits":[{"ex_date":"2020-08-31","old_shares":"1","new_shares":"4"}]}
            """).actions("AAPL", true);
        assertThat(actions.secondAsked()).isTrue();
        assertThat(actions.dividends().getFirst().amount()).isEqualByComparingTo("0.26");
        assertThat(actions.dividends().getFirst().payableDate()).isEqualTo("2026-11-13");
        assertThat(actions.splits().getFirst().newShares()).isEqualByComparingTo("4");

        var paid = clientFor(200, """
            {"symbol":"SPY","outcome":"found","source":"alpaca","second_asked":false,"detail":null,
             "since":"2025-06-02","dividends":[{"ex_date":"2025-06-20","amount":"1.761117",
             "payable_date":null,"special":false}],"splits":[]}
            """).dividends("SPY", LocalDate.of(2025, 6, 2), false);
        assertThat(paid.dividends().getFirst().amount()).isEqualByComparingTo("1.761117");
        assertThat(paid.dividends().getFirst().exDate()).isEqualTo("2025-06-20");

        var news = clientFor(200, """
            {"symbol":"BTC/USD","outcome":"found","source":"alpaca","second_asked":false,"detail":null,
             "since":"2026-11-25","articles":[{"headline":"Words","source":"example wire",
             "at":"2026-12-23T15:02:10Z","url":null}]}
            """).news("BTC/USD");
        assertThat(news.articles().getFirst().at()).isEqualTo(Instant.parse("2026-12-23T15:02:10Z"));

        var off = clientFor(503, "{\"detail\":\"MARKET_DATA_PROVIDER is 'none'.\"}");
        assertThatThrownBy(() -> off.news("AAPL")).isInstanceOf(MarketDataClient.MarketDataOff.class);
    }
}

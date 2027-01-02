package llc.feelingfroggy.finances.ai;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import llc.feelingfroggy.finances.config.AiServiceProperties;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriBuilder;

/**
 * Quotes from the Python service's market-data provider (M7a).
 *
 * <p>The vendor key lives in the Python service, like the inference key will; this side holds no
 * market credentials and asks over the compose network. HTTP/1.1 is pinned for the same reason
 * {@link AiServiceClient} pins it.
 *
 * <p>A 503 from the service means no provider is configured. That is a state, not a fault: it is
 * reported as {@link MarketDataOff} so the scheduler can skip quietly and the screen can say
 * "market data is off" instead of "something went wrong".
 */
@Component
public class MarketDataClient {

    private final RestClient restClient;

    public MarketDataClient(AiServiceProperties properties, RestClient.Builder builder) {
        var httpClient = java.net.http.HttpClient.newBuilder()
            .version(java.net.http.HttpClient.Version.HTTP_1_1)
            .connectTimeout(properties.timeout())
            .build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.timeout());
        this.restClient = builder.baseUrl(properties.baseUrl()).requestFactory(requestFactory).build();
    }

    /**
     * @param second those of the symbols the second price source may be asked for when the first
     *     has nothing. Decided here, because the service remembers nothing between requests.
     */
    public QuotesResponse quotes(List<String> symbols, List<String> second) {
        try {
            var response = restClient.get()
                .uri(uriBuilder -> uriBuilder.path("/market/quotes")
                    .queryParam("symbols", String.join(",", symbols))
                    .queryParam("second", String.join(",", second))
                    .build())
                .retrieve()
                .body(QuotesResponse.class);
            if (response == null) {
                throw new AiServiceClient.AiServiceException("The market-data service returned nothing.");
            }
            return response;
        } catch (RestClientResponseException e) {
            String detail = AiServiceClient.detailOf(e.getResponseBodyAsString());
            if (e.getStatusCode().value() == 503) {
                throw new MarketDataOff(detail == null ? "Market data is not configured." : detail);
            }
            throw new AiServiceClient.AiServiceException(
                detail == null ? "The market-data service refused the request." : detail, e);
        } catch (AiServiceClient.AiServiceException | MarketDataOff e) {
            throw e;
        } catch (Exception e) {
            throw new AiServiceClient.AiServiceException("The market-data service could not be reached.", e);
        }
    }

    /**
     * Daily closes for one symbol, unadjusted. A source that could not be asked is an outcome of the
     * answer, not an exception, because it may still carry the days another source had.
     *
     * @param second whether one of the second source's requests may be spent on it
     */
    public ClosesResponse closes(String symbol, LocalDate start, LocalDate end, boolean second) {
        try {
            var response = restClient.get()
                .uri(uriBuilder -> uriBuilder.path("/market/closes")
                    .queryParam("symbol", symbol)
                    .queryParam("start", start)
                    .queryParam("end", end)
                    .queryParam("second", second)
                    .build())
                .retrieve()
                .body(ClosesResponse.class);
            if (response == null) {
                throw new AiServiceClient.AiServiceException("The market-data service returned nothing.");
            }
            return response;
        } catch (RestClientResponseException e) {
            String detail = AiServiceClient.detailOf(e.getResponseBodyAsString());
            if (e.getStatusCode().value() == 503) {
                throw new MarketDataOff(detail == null ? "Market data is not configured." : detail);
            }
            throw new AiServiceClient.AiServiceException(
                detail == null ? "The market-data service refused the request." : detail, e);
        } catch (AiServiceClient.AiServiceException | MarketDataOff e) {
            throw e;
        } catch (Exception e) {
            throw new AiServiceClient.AiServiceException("The market-data service could not be reached.", e);
        }
    }

    /**
     * What each share closed at on the last finished trading day. Shares only: a fund's quote is its
     * close already, and a coin has no closing bell. A source that could not be asked is an exception
     * here, and says nothing about any symbol.
     */
    public OfficialCloses officialCloses(List<String> symbols) {
        return get("/market/official-closes", uri -> uri.queryParam("symbols", String.join(",", symbols)),
            OfficialCloses.class);
    }

    /** What a symbol is. A source that could not be asked is an outcome of the answer, as for closes. */
    public SymbolAbout about(String symbol, boolean second) {
        return part("about", symbol, second, SymbolAbout.class);
    }

    /** Dividends and splits. {@code second} for what the second source prices: a mutual fund. */
    public SymbolActions actions(String symbol, boolean second) {
        return part("actions", symbol, second, SymbolActions.class);
    }

    /**
     * What a symbol paid out since a day, however long ago, from one source. {@code second} asks the second
     * one instead of the first.
     */
    public SymbolActions dividends(String symbol, LocalDate since, boolean second) {
        return get("/market/symbols/dividends", uri -> uri.queryParam("symbol", symbol)
            .queryParam("since", since).queryParam("second", second), SymbolActions.class);
    }

    /** Headlines, newest first. Only the first source has any. */
    public SymbolNews news(String symbol) {
        return part("news", symbol, false, SymbolNews.class);
    }

    /** What a company filed with the SEC since a day. {@link MarketDataOff} when no contact is set for it. */
    public SymbolFilings filings(String symbol, LocalDate since) {
        return get("/market/symbols/filings", uri -> uri.queryParam("symbol", symbol).queryParam("since", since),
            SymbolFilings.class);
    }

    /** The days a company reported results, years back. {@link MarketDataOff} when no contact is set for it. */
    public ResultsFilings resultsFilings(String symbol, LocalDate since, LocalDate until) {
        return get("/market/symbols/filings/results", uri -> uri.queryParam("symbol", symbol)
            .queryParam("since", since).queryParam("until", until), ResultsFilings.class);
    }

    /** The Form 4 filings on the SEC's list of new ones (M13l). {@link MarketDataOff} when no contact is set. */
    public ListedFilings insiderNewest() {
        return get("/market/insider/newest", uri -> uri, ListedFilings.class);
    }

    /** What one of them says. {@link MarketDataOff} when no contact is set. */
    public InsiderFiling insiderFiling(long cik, String accession) {
        return get("/market/insider/filing", uri -> uri.queryParam("cik", cik).queryParam("accession", accession),
            InsiderFiling.class);
    }

    /** When the regular session of a day begins and ends. Worked out on this machine: nobody is asked. */
    public MarketSession session(LocalDate day) {
        return get("/market/session", uri -> uri.queryParam("day", day), MarketSession.class);
    }

    /** The latest bid, ask and trade of each share, with their times. One with none is not in the list. */
    public LiveQuotes liveQuotes(List<String> symbols) {
        return get("/market/live-quotes", uri -> uri.queryParam("symbols", String.join(",", symbols)),
            LiveQuotes.class);
    }

    /**
     * What a share's options did on the session just over. {@link MarketDataOff} when no source is set up.
     *
     * @param close what the share closed at that day, which stays on this machine: it only picks the strikes
     */
    public SymbolOptions options(String symbol, LocalDate day, BigDecimal close) {
        return get("/market/symbols/options", uri -> uri.queryParam("symbol", symbol).queryParam("day", day)
            .queryParam("price", close.toPlainString()), SymbolOptions.class);
    }

    /** What one contract's bid and ask are thought to be now (M13f). Always an estimate. */
    public OptionQuote optionQuote(String symbol, String kind, LocalDate expiresOn, BigDecimal strike) {
        return get("/market/symbols/options/quote", uri -> uri.queryParam("symbol", symbol).queryParam("kind", kind)
            .queryParam("expires_on", expiresOn).queryParam("strike", strike.toPlainString()), OptionQuote.class);
    }

    /** @param outcome found, no_quote or could_not_ask */
    public record OptionQuote(String symbol, String outcome, BigDecimal bid, BigDecimal ask,
                              @JsonProperty("as_of") Instant asOf, String detail) {
    }

    private <T> T part(String part, String symbol, boolean second, Class<T> type) {
        return get("/market/symbols/" + part,
            uri -> uri.queryParam("symbol", symbol).queryParam("second", second), type);
    }

    private <T> T get(String path, java.util.function.UnaryOperator<UriBuilder> query, Class<T> type) {
        try {
            T response = restClient.get()
                .uri(uriBuilder -> query.apply(uriBuilder.path(path)).build())
                .retrieve()
                .body(type);
            if (response == null) {
                throw new AiServiceClient.AiServiceException("The market-data service returned nothing.");
            }
            return response;
        } catch (RestClientResponseException e) {
            String detail = AiServiceClient.detailOf(e.getResponseBodyAsString());
            if (e.getStatusCode().value() == 503) {
                throw new MarketDataOff(detail == null ? "Market data is not configured." : detail);
            }
            throw new AiServiceClient.AiServiceException(
                detail == null ? "The market-data service refused the request." : detail, e);
        } catch (AiServiceClient.AiServiceException | MarketDataOff e) {
            throw e;
        } catch (Exception e) {
            throw new AiServiceClient.AiServiceException("The market-data service could not be reached.", e);
        }
    }

    public MarketStatus status() {
        try {
            var status = restClient.get().uri("/market/status").retrieve().body(MarketStatus.class);
            return status == null ? new MarketStatus("unknown", false, "No answer from the service.") : status;
        } catch (Exception e) {
            return new MarketStatus("unreachable", false, "The market-data service could not be reached.");
        }
    }

    /** No provider configured. A state the screen names, not a fault the log shouts about. */
    public static class MarketDataOff extends RuntimeException {
        public MarketDataOff(String message) {
            super(message);
        }
    }

    /**
     * @param secondSource who is asked for what the provider lacks; null when nobody is
     * @param notCarried symbols every source there is answered about and none has
     * @param closedDay the newest trading day whose official close can be asked for; null when the
     *     service does not say
     */
    public record QuotesResponse(String provider, List<WireQuote> quotes, List<String> warnings,
                                 @JsonProperty("second_source") String secondSource,
                                 @JsonProperty("not_carried") List<String> notCarried,
                                 @JsonProperty("closed_day") LocalDate closedDay) {

        public QuotesResponse(String provider, List<WireQuote> quotes, List<String> warnings,
                              String secondSource, List<String> notCarried) {
            this(provider, quotes, warnings, secondSource, notCarried, null);
        }

        public List<String> safeNotCarried() {
            return notCarried == null ? List.of() : notCarried;
        }

        public List<String> safeWarnings() {
            return warnings == null ? List.of() : warnings;
        }
    }

    /**
     * Mirrors {@code finances_ai.models.Quote} field for field.
     *
     * @param previousCloseAt when that close was, for what trades around the clock; null for the rest
     * @param closeDate the trading day this is the closing price of; null for a trade
     */
    public record WireQuote(String symbol, BigDecimal price,
                            @JsonProperty("previous_close") BigDecimal previousClose,
                            @JsonProperty("previous_close_at") Instant previousCloseAt,
                            @JsonProperty("as_of") Instant asOf,
                            @JsonProperty("close_date") LocalDate closeDate, String source) {

        public WireQuote(String symbol, BigDecimal price, BigDecimal previousClose, Instant asOf,
                         LocalDate closeDate, String source) {
            this(symbol, price, previousClose, null, asOf, closeDate, source);
        }
    }

    /**
     * Mirrors {@code finances_ai.models.OfficialClosesResponse}.
     *
     * @param asOf when the exchange closed that day
     */
    public record OfficialCloses(LocalDate day, @JsonProperty("as_of") Instant asOf, List<OfficialClose> closes,
                                 List<String> warnings) {
    }

    /** @param previousClose the close before it; null across a split */
    public record OfficialClose(String symbol, BigDecimal close,
                                @JsonProperty("previous_close") BigDecimal previousClose, String source) {
    }

    /**
     * Mirrors {@code finances_ai.models.ClosesResponse}.
     *
     * @param outcome {@code found}, {@code nothing_in_range}, {@code not_carried} or
     *     {@code could_not_ask}. Only {@code not_carried} says anything about the symbol.
     * @param missing days the market was open and nobody had a price
     * @param secondAsked whether it cost one of the second source's requests
     * @param detail why it could not be asked
     */
    public record ClosesResponse(String symbol, List<WireClose> closes, String outcome,
                                 List<LocalDate> missing,
                                 @JsonProperty("second_asked") boolean secondAsked, String detail) {
    }

    /**
     * @param splitFactor shares after for each before, on a split's first day; 1 otherwise
     * @param closesAt when the day ended, for what trades around the clock; null for the rest
     */
    public record WireClose(LocalDate date, BigDecimal close,
                            @JsonProperty("split_factor") BigDecimal splitFactor, String source,
                            @JsonProperty("closes_at") OffsetDateTime closesAt) {

        public WireClose(LocalDate date, BigDecimal close, BigDecimal splitFactor, String source) {
            this(date, close, splitFactor, source, null);
        }
    }

    /**
     * What one source said about a symbol. The outcomes are {@code found}, {@code nothing_in_range},
     * {@code not_carried}, {@code not_in_plan} and {@code could_not_ask}; see
     * {@code finances_ai.symbol_models}. The names are read as the service writes them and written as
     * this API does.
     */
    public interface SymbolAnswer {
        String outcome();

        String source();

        boolean secondAsked();

        String detail();
    }

    /** Null is what the source did not say, never a no. */
    public record SymbolAbout(String outcome, String source, @JsonAlias("second_asked") boolean secondAsked,
                              String detail, String name, String exchange,
                              @JsonAlias("asset_class") String assetClass, String status, Boolean tradable,
                              Boolean fractionable, String description,
                              @JsonAlias("priced_from") LocalDate pricedFrom,
                              @JsonAlias("priced_to") LocalDate pricedTo) implements SymbolAnswer {
    }

    public record SymbolActions(String outcome, String source, @JsonAlias("second_asked") boolean secondAsked,
                                String detail, LocalDate since, List<Dividend> dividends,
                                List<ShareSplit> splits) implements SymbolAnswer {
    }

    /** @param amount dollars for each share as it was that day, not adjusted for a later split */
    public record Dividend(@JsonAlias("ex_date") LocalDate exDate, BigDecimal amount,
                           @JsonAlias("payable_date") LocalDate payableDate, boolean special) {
    }

    /** {@code newShares} for every {@code oldShares} held. */
    public record ShareSplit(@JsonAlias("ex_date") LocalDate exDate,
                             @JsonAlias("old_shares") BigDecimal oldShares,
                             @JsonAlias("new_shares") BigDecimal newShares) {
    }

    public record SymbolNews(String outcome, String source, @JsonAlias("second_asked") boolean secondAsked,
                             String detail, LocalDate since, List<Headline> articles) implements SymbolAnswer {
    }

    /** @param url a web address, or null when the source gave none that is one */
    public record Headline(String headline, String source, Instant at, String url) {
    }

    /** @param cik the SEC's number for the company; null when it does not list the ticker */
    public record SymbolFilings(String outcome, String detail, Long cik, List<WireFiling> filings) {

        public List<WireFiling> safeFilings() {
            return filings == null ? List.of() : filings;
        }
    }

    /**
     * Only 8-K filings with item 2.02.
     *
     * @param since how far back it got. Later than was asked for means there is more to ask for
     */
    public record ResultsFilings(String outcome, String detail, LocalDate since, List<WireFiling> filings) {

        public List<WireFiling> safeFilings() {
            return filings == null ? List.of() : filings;
        }
    }

    /**
     * Mirrors {@code finances_ai.symbol_models.Filing}, less its link: this side makes that from what it keeps.
     *
     * @param items the numbers of an 8-K's items
     * @param words what it is, in plain words; empty when only its form is known
     */
    public record WireFiling(@JsonProperty("accession_number") String accessionNumber, String form,
                             @JsonProperty("filed_on") LocalDate filedOn,
                             @JsonProperty("accepted_at") Instant acceptedAt, List<String> items, String kind,
                             List<String> words, @JsonProperty("primary_document") String primaryDocument) {
    }

    /**
     * Mirrors {@code finances_ai.insider_models.ListedFilings}.
     *
     * @param outcome {@code found} or {@code could_not_ask}
     * @param quietSeconds how long the SEC is to be left alone; null when it did not ask for that
     * @param full whether the list was as long as it can be, so that there may be more
     * @param answeredAt what the SEC's own clock said
     */
    public record ListedFilings(String outcome, String detail, @JsonProperty("quiet_seconds") Integer quietSeconds,
                                List<ListedFiling> filings, boolean full, int unreadable,
                                @JsonProperty("answered_at") Instant answeredAt) {

        public List<ListedFiling> safeFilings() {
            return filings == null ? List.of() : filings;
        }
    }

    /** @param cik the number its documents are kept under, which can be the person's */
    public record ListedFiling(@JsonProperty("accession_number") String accessionNumber, String form, long cik,
                               @JsonProperty("issuer_cik") Long issuerCik,
                               @JsonProperty("accepted_at") Instant acceptedAt) {
    }

    /**
     * Mirrors {@code finances_ai.insider_models.InsiderFiling}. Nobody's name is in it.
     *
     * @param outcome {@code found}, {@code could_not_ask} or {@code unreadable}
     */
    public record InsiderFiling(@JsonProperty("accession_number") String accessionNumber, String outcome,
                                String detail, @JsonProperty("quiet_seconds") Integer quietSeconds, String form,
                                @JsonProperty("accepted_at") Instant acceptedAt,
                                @JsonProperty("issuer_cik") Long issuerCik,
                                @JsonProperty("issuer_name") String issuerName, String symbol,
                                List<InsiderOwner> owners, List<InsiderTrade> trades) {

        public List<InsiderOwner> safeOwners() {
            return owners == null ? List.of() : owners;
        }

        public List<InsiderTrade> safeTrades() {
            return trades == null ? List.of() : trades;
        }
    }

    public record InsiderOwner(boolean officer, boolean director, @JsonProperty("ten_percent") boolean tenPercent) {
    }

    /** One row of the table of shares. Null is what it does not say. */
    public record InsiderTrade(String code, Boolean acquired, BigDecimal shares, BigDecimal price) {
    }

    /** Both are null on a day the market is shut. */
    public record MarketSession(LocalDate day, @JsonProperty("opens_at") Instant opensAt,
                                @JsonProperty("closes_at") Instant closesAt) {
    }

    public record LiveQuotes(List<LiveQuote> quotes) {
    }

    /** @param feed whose quotes: {@code iex} is one exchange */
    public record LiveQuote(String symbol, BigDecimal bid, BigDecimal ask, @JsonProperty("quoted_at") Instant quotedAt,
                            BigDecimal price, @JsonProperty("traded_at") Instant tradedAt, String source,
                            String feed) {

        public boolean any() {
            return bid != null || ask != null || price != null;
        }
    }

    /**
     * Mirrors {@code finances_ai.symbol_models.SymbolOptions}. The names are read as the service writes them
     * and kept as this API does.
     *
     * @param outcome {@code found}, {@code nothing_listed} or {@code could_not_ask}
     * @param until the last day an option counted here expires
     * @param whole false when there were more contracts than are read
     * @param putCallRatio puts for each call; null when no call traded
     * @param openInterestDate the newest day any of the open interest is as of
     * @param impliedVolatility the source's own, 0.31 for 31%; null when it gave none
     */
    public record SymbolOptions(String outcome, String source, String detail, LocalDate day, LocalDate until,
                                BigDecimal price, boolean whole, List<OptionExpiration> expirations,
                                List<SkippedExpiration> skipped, @JsonAlias("call_volume") long callVolume,
                                @JsonAlias("put_volume") long putVolume,
                                @JsonAlias("put_call_ratio") BigDecimal putCallRatio,
                                @JsonAlias("call_open_interest") Long callOpenInterest,
                                @JsonAlias("put_open_interest") Long putOpenInterest,
                                @JsonAlias("open_interest_date") LocalDate openInterestDate,
                                List<LargeContract> large,
                                @JsonAlias("implied_volatility") BigDecimal impliedVolatility,
                                @JsonAlias("implied_volatility_expires_on") LocalDate impliedVolatilityExpiresOn,
                                List<String> notes) {

        public List<OptionExpiration> safeExpirations() {
            return expirations == null ? List.of() : expirations;
        }

        public List<SkippedExpiration> safeSkipped() {
            return skipped == null ? List.of() : skipped;
        }

        public List<LargeContract> safeLarge() {
            return large == null ? List.of() : large;
        }

        public List<String> safeNotes() {
            return notes == null ? List.of() : notes;
        }
    }

    /**
     * @param straddle what a call and a put at the strike nearest the share's price cost together
     * @param movePct that as a percent of the share's price
     */
    public record OptionExpiration(@JsonAlias("expires_on") LocalDate expiresOn, BigDecimal strike,
                                   BigDecimal straddle, @JsonAlias("move_pct") BigDecimal movePct) {
    }

    public record SkippedExpiration(@JsonAlias("expires_on") LocalDate expiresOn, String why) {
    }

    /** @param kind {@code call} or {@code put} */
    public record LargeContract(String kind, BigDecimal strike, @JsonAlias("expires_on") LocalDate expiresOn,
                                long volume, @JsonAlias("open_interest") long openInterest) {
    }

    /**
     * Mirrors {@code finances_ai.models.MarketStatus}.
     *
     * @param fundSource who prices mutual funds; null when nobody does
     * @param fundSourceDetail that in a sentence, or the setting that would change it
     * @param filingsOff why company filings cannot be asked for; null when they can, or nobody could say
     * @param optionsOff the same of the options watch
     */
    public record MarketStatus(String provider, boolean available, String detail,
                               @JsonProperty("fund_source") String fundSource,
                               @JsonProperty("fund_source_detail") String fundSourceDetail,
                               @JsonProperty("filings_off") String filingsOff,
                               @JsonProperty("options_off") String optionsOff) {

        public MarketStatus(String provider, boolean available, String detail, String fundSource,
                            String fundSourceDetail, String filingsOff) {
            this(provider, available, detail, fundSource, fundSourceDetail, filingsOff, null);
        }

        public MarketStatus(String provider, boolean available, String detail, String fundSource,
                            String fundSourceDetail) {
            this(provider, available, detail, fundSource, fundSourceDetail, null);
        }

        public MarketStatus(String provider, boolean available, String detail) {
            this(provider, available, detail, null, null);
        }
    }
}

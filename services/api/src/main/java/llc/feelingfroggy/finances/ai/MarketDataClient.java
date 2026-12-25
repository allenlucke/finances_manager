package llc.feelingfroggy.finances.ai;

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
     */
    public record QuotesResponse(String provider, List<WireQuote> quotes, List<String> warnings,
                                 @JsonProperty("second_source") String secondSource,
                                 @JsonProperty("not_carried") List<String> notCarried) {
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
     * Mirrors {@code finances_ai.models.MarketStatus}.
     *
     * @param fundSource who prices mutual funds; null when nobody does
     * @param fundSourceDetail that in a sentence, or the setting that would change it
     */
    public record MarketStatus(String provider, boolean available, String detail,
                               @JsonProperty("fund_source") String fundSource,
                               @JsonProperty("fund_source_detail") String fundSourceDetail) {

        public MarketStatus(String provider, boolean available, String detail) {
            this(provider, available, detail, null, null);
        }
    }
}

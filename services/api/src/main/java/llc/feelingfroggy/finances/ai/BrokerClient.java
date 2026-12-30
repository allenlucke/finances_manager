package llc.feelingfroggy.finances.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import llc.feelingfroggy.finances.config.AiServiceProperties;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * The wire to the broker, through the Python service (M7b).
 *
 * <p>This side never decides whether an order should go: the confirmation, the daily cap and the
 * kill switch are {@code OrderService}'s, checked against the database before this is called.
 * The broker's keys live in the Python container; the API holds none.
 */
@Component
public class BrokerClient {

    private final RestClient restClient;

    public BrokerClient(AiServiceProperties properties, RestClient.Builder builder) {
        var httpClient = java.net.http.HttpClient.newBuilder()
            .version(java.net.http.HttpClient.Version.HTTP_1_1)
            .connectTimeout(properties.timeout())
            .build();
        var requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.timeout());
        this.restClient = builder.baseUrl(properties.baseUrl()).requestFactory(requestFactory).build();
    }

    public WireBrokerStatus status() {
        try {
            var status = restClient.get().uri("/broker/status").retrieve().body(WireBrokerStatus.class);
            return status == null
                ? new WireBrokerStatus("unknown", false, true, null, null, null, "No answer from the service.")
                : status;
        } catch (Exception e) {
            return new WireBrokerStatus("unreachable", false, true, null, null, null,
                "The broker service could not be reached.");
        }
    }

    public WireOrder submit(OrderRequest order) {
        return call(() -> restClient.post().uri("/broker/orders").body(order).retrieve().body(WireOrder.class));
    }

    public WireOrder lookup(String brokerOrderId) {
        return call(() -> restClient.get().uri("/broker/orders/{id}", brokerOrderId).retrieve().body(WireOrder.class));
    }

    public WireOrder cancel(String brokerOrderId) {
        return call(() -> restClient.delete().uri("/broker/orders/{id}", brokerOrderId).retrieve().body(WireOrder.class));
    }

    /** The days a share's calls, or its puts, expire on in the year ahead (M13f). */
    public OptionExpirations optionExpirations(String underlying, String kind) {
        return call(() -> restClient.get().uri("/broker/options/expirations?underlying={u}&kind={k}", underlying, kind)
            .retrieve().body(OptionExpirations.class));
    }

    /** The strikes that can be traded for one expiration, lowest first. */
    public OptionContracts optionContracts(String underlying, String kind, LocalDate expiresOn) {
        return call(() -> restClient.get().uri("/broker/options/contracts?underlying={u}&kind={k}&expires_on={e}",
            underlying, kind, expiresOn).retrieve().body(OptionContracts.class));
    }

    /** One contract, in whatever state it is in. Its {@code contract} is null when the broker has none. */
    public OptionContractAnswer optionContract(String underlying, String kind, LocalDate expiresOn,
                                               BigDecimal strike) {
        return call(() -> restClient.get()
            .uri("/broker/options/contract?underlying={u}&kind={k}&expires_on={e}&strike={s}", underlying, kind,
                expiresOn, strike.toPlainString())
            .retrieve().body(OptionContractAnswer.class));
    }

    /** What the paper account holds and may do with options. Never the person's own holdings. */
    public PaperAccount paperAccount() {
        return call(() -> restClient.get().uri("/broker/paper-account").retrieve().body(PaperAccount.class));
    }

    private <T> T call(java.util.function.Supplier<T> request) {
        try {
            var result = request.get();
            if (result == null) {
                throw new AiServiceClient.AiServiceException("The broker service returned nothing.");
            }
            return result;
        } catch (RestClientResponseException e) {
            String detail = AiServiceClient.detailOf(e.getResponseBodyAsString());
            if (e.getStatusCode().value() == 503) {
                throw new BrokerOff(detail == null ? "No broker is configured." : detail);
            }
            throw new AiServiceClient.AiServiceException(
                detail == null ? "The broker refused the request." : detail, e);
        } catch (AiServiceClient.AiServiceException | BrokerOff e) {
            throw e;
        } catch (Exception e) {
            throw new AiServiceClient.AiServiceException("The broker service could not be reached.", e);
        }
    }

    /** No broker configured: trading is off at the wire. A state, not a fault. */
    public static class BrokerOff extends RuntimeException {
        public BrokerOff(String message) {
            super(message);
        }
    }

    /** Mirrors {@code finances_ai.models.OrderRequest}. Decimals go as strings. */
    public record OrderRequest(@JsonProperty("client_order_id") String clientOrderId, String symbol,
                               String side, String quantity, @JsonProperty("order_type") String orderType,
                               @JsonProperty("limit_price") String limitPrice,
                               @JsonProperty("time_in_force") String timeInForce) {
    }

    /** Mirrors {@code finances_ai.models.BrokerOrder}. */
    public record WireOrder(String broker, @JsonProperty("broker_order_id") String brokerOrderId,
                            String status, @JsonProperty("broker_status") String brokerStatus,
                            @JsonProperty("submitted_at") Instant submittedAt,
                            @JsonProperty("filled_at") Instant filledAt,
                            @JsonProperty("filled_quantity") BigDecimal filledQuantity,
                            @JsonProperty("filled_avg_price") BigDecimal filledAvgPrice) {
    }

    /** Mirrors {@code finances_ai.models.BrokerStatus}. */
    public record WireBrokerStatus(String broker, boolean available, boolean paper,
                                   @JsonProperty("market_open") Boolean marketOpen,
                                   @JsonProperty("buying_power") BigDecimal buyingPower,
                                   @JsonProperty("portfolio_value") BigDecimal portfolioValue,
                                   String detail) {
    }

    public record OptionExpirations(List<LocalDate> expirations, boolean whole) {
    }

    public record OptionContracts(List<OptionContract> contracts, boolean whole) {
    }

    public record OptionContractAnswer(OptionContract contract) {
    }

    /**
     * Mirrors {@code finances_ai.option_models.OptionContract}.
     *
     * @param shares what one contract delivers, which is not 100 after a merger or an odd split
     */
    public record OptionContract(String symbol, String underlying, String kind,
                                 @JsonProperty("expires_on") LocalDate expiresOn, BigDecimal strike, String status,
                                 boolean tradable, int shares, @JsonProperty("close_price") BigDecimal closePrice,
                                 @JsonProperty("close_date") LocalDate closeDate,
                                 @JsonProperty("open_interest") Long openInterest) {
    }

    /** Null where the broker did not say, which is not zero. */
    public record PaperAccount(String broker, @JsonProperty("options_level") Integer optionsLevel,
                               @JsonProperty("options_buying_power") BigDecimal optionsBuyingPower, BigDecimal cash,
                               List<PaperPosition> positions) {
    }

    /**
     * @param quantity below zero when it was sold and not owned
     * @param root the letters an option's name begins with; it and what follows are null for shares
     */
    public record PaperPosition(String symbol, @JsonProperty("asset_class") String assetClass, BigDecimal quantity,
                                @JsonProperty("quantity_available") BigDecimal quantityAvailable,
                                @JsonProperty("average_entry_price") BigDecimal averageEntryPrice, String root,
                                String kind, @JsonProperty("expires_on") LocalDate expiresOn, BigDecimal strike) {
    }
}

package com.example.quicksells.domain.payment.toss;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;

@Getter
@JsonIgnoreProperties(ignoreUnknown = true)
public class TossConfirmResponse {
    private final String paymentKey;
    private final String orderId;
    private final Integer totalAmount;
    private final String status;

    @JsonCreator
    public TossConfirmResponse(@JsonProperty("paymentKey") String paymentKey,
                               @JsonProperty("orderId") String orderId,
                               @JsonProperty("totalAmount") Integer totalAmount,
                               @JsonProperty("status") String status) {
        this.paymentKey = paymentKey;
        this.orderId = orderId;
        this.totalAmount = totalAmount;
        this.status = status;
    }
}

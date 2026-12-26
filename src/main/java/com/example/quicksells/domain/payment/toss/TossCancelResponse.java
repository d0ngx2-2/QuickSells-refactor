package com.example.quicksells.domain.payment.toss;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;

@Getter
@JsonIgnoreProperties(ignoreUnknown = true)
public class TossCancelResponse {
    private final String paymentKey;
    private final String status;

    @JsonCreator
    public TossCancelResponse(@JsonProperty("paymentKey") String paymentKey,
                              @JsonProperty("status") String status) {
        this.paymentKey = paymentKey;
        this.status = status;
    }
}

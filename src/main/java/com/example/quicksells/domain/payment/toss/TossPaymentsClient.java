package com.example.quicksells.domain.payment.toss;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

@Component
@RequiredArgsConstructor
public class TossPaymentsClient {
    private final RestClient restClient;

    @Value("${toss.payments.secret-key}")
    private String secretKey;

    // Only a documented definitive rejection is safe to treat as no approval.
    public static class DefiniteRejectionException extends RuntimeException {
        public DefiniteRejectionException(String code) { super(code); }
    }

    public TossConfirmResponse confirm(TossConfirmRequest request) {
        try {
            return restClient.post()
                    .uri("/v1/payments/confirm")
                    .header(HttpHeaders.AUTHORIZATION, basicAuthHeader(secretKey))
                    .header("Idempotency-Key", key("confirm", request.getOrderId() + "|" + request.getPaymentKey() + "|" + request.getAmount()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(TossConfirmResponse.class);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().is4xxClientError() && "REJECT_CARD_COMPANY".equals(errorCode(e))) {
                throw new DefiniteRejectionException("REJECT_CARD_COMPANY");
            }
            throw e;
        }
    }

    private String errorCode(RestClientResponseException e) {
        try { return new ObjectMapper().readTree(e.getResponseBodyAsString()).path("code").asText(); }
        catch (Exception ignored) { return ""; }
    }

    public TossConfirmResponse getPayment(String paymentKey) {
        return restClient.get()
                .uri("/v1/payments/{paymentKey}", paymentKey)
                .header(HttpHeaders.AUTHORIZATION, basicAuthHeader(secretKey))
                .retrieve()
                .body(TossConfirmResponse.class);
    }

    public TossCancelResponse cancel(String paymentKey, String reason) {
        return restClient.post()
                .uri("/v1/payments/{paymentKey}/cancel", paymentKey)
                .header(HttpHeaders.AUTHORIZATION, basicAuthHeader(secretKey))
                .header("Idempotency-Key", key("cancel", paymentKey))
                .contentType(MediaType.APPLICATION_JSON)
                .body(new TossCancelRequest(reason))
                .retrieve()
                .body(TossCancelResponse.class);
    }

    private static String key(String operation, String input) {
        try {
            return "qs-" + operation + "-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private String basicAuthHeader(String secretKey) {
        return "Basic " + Base64.getEncoder().encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
    }
}

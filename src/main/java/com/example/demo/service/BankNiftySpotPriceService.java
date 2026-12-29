package com.example.demo.service;

import com.example.demo.config.AngelOneProperties;
import com.example.demo.config.BankNiftyProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.List;
import java.util.Map;

@Service
public class BankNiftySpotPriceService {

    private final RestClient restClient;
    private final AngelOneAuthService authService;
    private final AngelOneProperties angelOneProperties;
    private final BankNiftyProperties bankNiftyProperties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public BankNiftySpotPriceService(RestClient.Builder restClientBuilder,
                                     AngelOneAuthService authService,
                                     AngelOneProperties angelOneProperties,
                                     BankNiftyProperties bankNiftyProperties) {
        this.authService = authService;
        this.angelOneProperties = angelOneProperties;
        this.bankNiftyProperties = bankNiftyProperties;
        this.restClient = restClientBuilder.baseUrl(angelOneProperties.getBaseUrl()).build();
    }

    public double getBankNiftySpotPrice() {
        Map<String, Object> body = Map.of(
                "mode", "FULL",
                "exchangeTokens", Map.of("NSE", List.of(bankNiftyProperties.getQuoteToken()))
        );
        String rawBody;
        try {
            rawBody = restClient.post()
                    .uri("/rest/secure/angelbroking/market/v1/quote/")
                    .headers(headers -> {
                        authService.applyCommonHeaders(headers);
                        headers.setBearerAuth(authService.getJwtToken());
                    })
                    .body(body)
                    .retrieve()
                    .body(String.class);
        } catch (RestClientException ex) {
            throw new IllegalStateException("Angel One Bank Nifty quote request failed: " + ex.getMessage(), ex);
        }

        JsonNode response;
        try {
            response = objectMapper.readTree(rawBody);
        } catch (Exception ex) {
            throw new IllegalStateException("Angel One Bank Nifty quote returned a non-JSON response", ex);
        }
        if (response == null || !response.path("status").asBoolean(false)) {
            String message = response != null ? response.path("message").asText("unknown error") : "no response";
            String errorCode = response != null ? response.path("errorcode").asText("") : "";
            throw new IllegalStateException("Failed to fetch Bank Nifty spot price: " + message
                    + " (errorcode=" + errorCode + ")");
        }
        JsonNode fetched = response.path("data").path("fetched");
        if (!fetched.isArray() || fetched.isEmpty()) {
            throw new IllegalStateException("Angel One returned no quote data for Bank Nifty");
        }
        return fetched.get(0).path("ltp").asDouble();
    }
}

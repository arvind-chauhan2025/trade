package com.example.demo.service;

import com.example.demo.config.AngelOneProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Calls Angel One's Market Data Quote API ({@code mode=FULL}) to fetch the current Open Interest (OI)
 * for a set of NSE F&amp;O (NFO) contracts, keyed by exchange symbol token. Unlike the Option Greek API
 * (one call per expiry, matched by strike), the Quote API accepts an explicit token list and returns
 * data per-token, so callers pass exactly the tokens they want OI for.
 */
@Service
public class AngelOneOiService {

    private static final Logger log = LoggerFactory.getLogger(AngelOneOiService.class);
    private static final String NFO_EXCHANGE = "NFO";

    private final RestClient restClient;
    private final AngelOneAuthService authService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public AngelOneOiService(RestClient.Builder restClientBuilder, AngelOneAuthService authService,
                              AngelOneProperties properties) {
        this.authService = authService;
        this.restClient = restClientBuilder.baseUrl(properties.getBaseUrl()).build();
    }

    /**
     * Fetches the current Open Interest and LTP for every distinct NFO token in {@code tokens}, returning
     * a map keyed by symbol token. Tokens Angel One could not fetch (e.g. briefly unavailable outside
     * market hours) are simply absent from the result rather than failing the whole call.
     */
    public Map<String, OiQuote> getOi(List<String> tokens) {
        List<String> distinctTokens = tokens.stream().distinct().sorted().toList();
        if (distinctTokens.isEmpty()) {
            return Map.of();
        }

        Map<String, Object> body = Map.of("mode", "FULL", "exchangeTokens", Map.of(NFO_EXCHANGE, distinctTokens));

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
            throw new IllegalStateException("Angel One Quote (OI) request failed: " + ex.getMessage(), ex);
        }

        JsonNode root;
        try {
            root = objectMapper.readTree(rawBody);
        } catch (Exception ex) {
            throw new IllegalStateException("Angel One Quote (OI) returned a non-JSON response: " + rawBody, ex);
        }

        if (root == null || !root.path("status").asBoolean(false)) {
            String message = root != null ? root.path("message").asText("unknown error") : "no response";
            String errorCode = root != null ? root.path("errorcode").asText("") : "";
            throw new IllegalStateException("Angel One Quote (OI) failed: " + message + " (errorcode=" + errorCode + ")");
        }

        JsonNode unfetched = root.path("data").path("unfetched");
        if (unfetched.isArray() && !unfetched.isEmpty()) {
            log.warn("Angel One Quote (OI) could not fetch {} of {} requested tokens: {}",
                    unfetched.size(), distinctTokens.size(), unfetched);
        }

        Map<String, OiQuote> oiByToken = new HashMap<>();
        for (JsonNode node : root.path("data").path("fetched")) {
            String token = node.path("symbolToken").asText("");
            if (token.isBlank()) {
                continue;
            }
            oiByToken.put(token, new OiQuote(node.path("opnInterest").asDouble(0.0), node.path("ltp").asDouble(0.0)));
        }

        log.debug("Fetched OI for {} of {} requested NFO tokens", oiByToken.size(), distinctTokens.size());
        return oiByToken;
    }

    /** Open Interest and last traded price for a single contract, as returned by the Quote API. */
    public record OiQuote(double oi, double ltp) {
    }
}

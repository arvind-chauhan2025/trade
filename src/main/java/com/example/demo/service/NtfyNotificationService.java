package com.example.demo.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Service
public class NtfyNotificationService {

    private static final String NTFY_BASE_URL = "https://ntfy.sh";

    private final RestClient restClient;
    private final String topic;

    public NtfyNotificationService(RestClient.Builder restClientBuilder,
                                  @Value("${ntfy.topic:arvborn198612345}") String topic) {
        this.restClient = restClientBuilder.baseUrl(NTFY_BASE_URL).build();
        this.topic = topic;
    }

    public void send(String message) {
        try {
            restClient.post()
                    .uri("/{topic}", topic)
                    //.header("Priority", "5")
                    .contentType(MediaType.TEXT_PLAIN)
                    .body(message)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RestClientException ex) {
            throw new NotificationDeliveryException("Failed to send ntfy notification: " + ex.getMessage(), ex);
        }
    }

    public String getTopic() {
        return topic;
    }

    public static class NotificationDeliveryException extends RuntimeException {
        public NotificationDeliveryException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}

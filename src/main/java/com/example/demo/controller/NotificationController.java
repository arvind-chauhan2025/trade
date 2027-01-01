package com.example.demo.controller;

import com.example.demo.dto.NotificationRequest;
import com.example.demo.service.NtfyNotificationService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
public class NotificationController {

    private final NtfyNotificationService notificationService;

    public NotificationController(NtfyNotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @PostMapping("/api/notifications/iphone")
    public ResponseEntity<Map<String, Object>> sendIphoneNotification(@RequestBody NotificationRequest request) {
        if (request == null || request.message() == null || request.message().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "sent", false,
                    "message", "Notification message must not be blank."
            ));
        }

        notificationService.send(request.message());
        return ResponseEntity.ok(Map.of(
                "sent", true,
                "topic", notificationService.getTopic()
        ));
    }
}

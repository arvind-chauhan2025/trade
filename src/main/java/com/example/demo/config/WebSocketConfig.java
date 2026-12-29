package com.example.demo.config;

import com.example.demo.service.TickSnapshotWebSocketHandler;
import com.example.demo.service.BankNiftyDivergenceWebSocketHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final TickSnapshotWebSocketHandler tickSnapshotWebSocketHandler;
    private final BankNiftyDivergenceWebSocketHandler bankNiftyDivergenceWebSocketHandler;

    public WebSocketConfig(TickSnapshotWebSocketHandler tickSnapshotWebSocketHandler,
                           BankNiftyDivergenceWebSocketHandler bankNiftyDivergenceWebSocketHandler) {
        this.tickSnapshotWebSocketHandler = tickSnapshotWebSocketHandler;
        this.bankNiftyDivergenceWebSocketHandler = bankNiftyDivergenceWebSocketHandler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(tickSnapshotWebSocketHandler, "/ws/tick-snapshot")
                .setAllowedOrigins("*");
        registry.addHandler(bankNiftyDivergenceWebSocketHandler, "/ws/banknifty-divergence")
                .setAllowedOrigins("*");
    }
}

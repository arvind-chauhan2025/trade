package com.example.demo.service;

import com.example.demo.config.BankNiftyProperties;
import com.example.demo.dto.BankNiftyMarketSnapshot;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class BankNiftyDivergenceBroadcastService {

    private final BankNiftyProperties properties;
    private final BankNiftyTickStore tickStore;
    private final BankNiftyDivergenceService divergenceService;
    private final BankNiftyDivergenceWebSocketHandler webSocketHandler;

    public BankNiftyDivergenceBroadcastService(BankNiftyProperties properties,
                                                BankNiftyTickStore tickStore,
                                                BankNiftyDivergenceService divergenceService,
                                                BankNiftyDivergenceWebSocketHandler webSocketHandler) {
        this.properties = properties;
        this.tickStore = tickStore;
        this.divergenceService = divergenceService;
        this.webSocketHandler = webSocketHandler;
    }

    @Scheduled(fixedRate = 5_000)
    void broadcastLatestSnapshot() {
        if (!properties.isEnabled() || !tickStore.isActive()) {
            return;
        }
        BankNiftyMarketSnapshot snapshot = tickStore.getLatestCompleteSnapshot();
        if (snapshot == null) {
            return;
        }
        webSocketHandler.broadcast(divergenceService.process(snapshot));
    }
}

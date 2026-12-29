package com.example.demo.service;

import com.example.demo.dto.BankNiftyMarketSnapshot;
import com.example.demo.dto.TickRecord;
import org.springframework.stereotype.Service;

@Service
public class BankNiftyTickStore {

    private Double spot;
    private Double cePremium;
    private Double ceStrike;
    private Double pePremium;
    private Double peStrike;
    private java.time.LocalTime tickTime;
    private volatile BankNiftyMarketSnapshot latestCompleteSnapshot;
    private volatile boolean active;

    public synchronized void beginSession() {
        spot = null;
        cePremium = null;
        ceStrike = null;
        pePremium = null;
        peStrike = null;
        tickTime = null;
        latestCompleteSnapshot = null;
        active = true;
    }

    public synchronized void endSession() {
        active = false;
    }

    public synchronized void offer(TickRecord tick) {
        switch (tick.label()) {
            case "BANKNIFTY" -> spot = tick.price();
            case "BANKNIFTY FIXED ITM CE" -> {
                cePremium = tick.price();
                ceStrike = tick.strike();
            }
            case "BANKNIFTY FIXED ITM PE" -> {
                pePremium = tick.price();
                peStrike = tick.strike();
            }
            default -> {
                return;
            }
        }
        tickTime = java.time.LocalTime.parse(tick.tickTime());
        BankNiftyMarketSnapshot snapshot = new BankNiftyMarketSnapshot(
                tickTime, spot, cePremium, ceStrike, pePremium, peStrike);
        if (snapshot.isComplete()) {
            latestCompleteSnapshot = snapshot;
        }
    }

    public BankNiftyMarketSnapshot getLatestCompleteSnapshot() {
        return latestCompleteSnapshot;
    }

    public boolean isActive() {
        return active;
    }
}

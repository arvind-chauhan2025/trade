package com.example.demo.service;

import com.example.demo.config.BankNiftyProperties;
import com.example.demo.dto.OptionContract;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;

@Service
public class BankNiftyFixedItmSelectionService {

    private final BankNiftyProperties properties;

    public BankNiftyFixedItmSelectionService(BankNiftyProperties properties) {
        this.properties = properties;
    }

    public record Selection(OptionContract ce, OptionContract pe) {
        public LocalDate expiry() {
            return ce.expiry();
        }
    }

    public Selection select(List<OptionContract> contracts, double spot, LocalDate today) {
        int step = properties.getStrikeStep();
        int depth = properties.getItmDepth();
        if (!Double.isFinite(spot) || spot <= 0 || step <= 0 || depth < 1) {
            throw new IllegalArgumentException("Spot and strike step must be positive; ITM depth must be >= 1");
        }
        LocalDate expiry = contracts.stream().map(OptionContract::expiry)
                .filter(date -> !date.isBefore(today)).min(LocalDate::compareTo)
                .orElseThrow(() -> new IllegalStateException("No upcoming BANKNIFTY expiry"));
        double anchor = Math.round(spot / step) * (double) step;
        double offset = (double) depth * step;
        Selection selection = new Selection(
                find(contracts, expiry, anchor - offset, "CE"),
                find(contracts, expiry, anchor + offset, "PE"));
        if (selection.ce().strike() >= spot || selection.pe().strike() <= spot) {
            throw new IllegalStateException("Selected BANKNIFTY strikes are not ITM relative to spot");
        }
        return selection;
    }

    private OptionContract find(List<OptionContract> contracts, LocalDate expiry, double strike, String type) {
        return contracts.stream()
                .filter(contract -> expiry.equals(contract.expiry())
                        && type.equals(contract.optionType()) && contract.strike() == strike)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Missing exact BANKNIFTY ITM " + type + " strike " + strike + " for expiry " + expiry));
    }
}

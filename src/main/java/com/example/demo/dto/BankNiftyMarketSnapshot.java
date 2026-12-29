package com.example.demo.dto;

import java.time.LocalTime;

public record BankNiftyMarketSnapshot(
        LocalTime tickTime,
        Double bankNifty,
        Double fixedItmCe,
        Double fixedItmCeStrike,
        Double fixedItmPe,
        Double fixedItmPeStrike
) {
    public boolean isComplete() {
        return bankNifty != null && fixedItmCe != null && fixedItmCeStrike != null
                && fixedItmPe != null && fixedItmPeStrike != null && tickTime != null;
    }
}

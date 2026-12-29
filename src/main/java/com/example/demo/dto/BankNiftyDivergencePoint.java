package com.example.demo.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

public record BankNiftyDivergencePoint(
        LocalDate tickDate,
        LocalTime tickTime,
        LocalDateTime capturedAt,
        LocalTime referenceTime,
        Double bankNifty,
        Double fixedItmCe,
        Double fixedItmCeStrike,
        Double fixedItmCeExpected,
        Double fixedItmCeDivergence,
        double fixedItmCeCumulativeDivergence,
        Double fixedItmPe,
        Double fixedItmPeStrike,
        Double fixedItmPeExpected,
        Double fixedItmPeDivergence,
        double fixedItmPeCumulativeDivergence
) {
}

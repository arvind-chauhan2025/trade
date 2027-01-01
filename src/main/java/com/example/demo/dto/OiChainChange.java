package com.example.demo.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** Latest fixed-chain OI snapshot with changes measured against earlier readings for the same date. */
public record OiChainChange(LocalDate date, LocalDateTime asOf, List<StrikeOiChange> strikes) {

    /** CE and PE change details for one strike. Either side is null if it has no stored reading. */
    public record StrikeOiChange(double strike, SideChange ce, SideChange pe) {
    }

    /**
     * Current OI and OI deltas from the latest stored readings at or before each lookback timestamp.
     * A delta is null when that lookback predates the first stored reading for the contract.
     */
    public record SideChange(
            double currentOi,
            Double change30Seconds,
            Double change5Minutes,
            Double change10Minutes,
            Double change30Minutes,
            Double change1Hour,
            double changeSinceStart
    ) {
    }
}

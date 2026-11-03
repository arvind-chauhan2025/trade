package com.example.demo.dto;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** Intraday OI series for the four option legs saved in a day's premium reference. */
public record TrackedOiHistory(LocalDate date, List<ContractSeries> contracts) {

    public record ContractSeries(String label, double strike, String optionType, List<Point> points) {
    }

    public record Point(LocalDateTime timestamp, double oi, double ltp) {
    }
}

package com.example.demo.controller;

import com.example.demo.dto.BankNiftyDivergencePoint;
import com.example.demo.service.BankNiftyDivergencePersistenceService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** Read-only endpoint for querying persisted Bank Nifty divergence broadcast snapshots. */
@RestController
public class BankNiftySnapshotController {

    private final BankNiftyDivergencePersistenceService persistenceService;

    public BankNiftySnapshotController(BankNiftyDivergencePersistenceService persistenceService) {
        this.persistenceService = persistenceService;
    }

    /**
     * Returns snapshots chronologically, filtered by an inclusive date-time range, number of days,
     * or today by default. When supplied, start/end take precedence over days.
     */
    @GetMapping("/api/banknifty/snapshots")
    public List<BankNiftyDivergencePoint> getSnapshots(
            @RequestParam(name = "days", required = false) Integer days,
            @RequestParam(name = "start", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime start,
            @RequestParam(name = "end", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime end) {

        if (start != null || end != null) {
            if (start == null || end == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Both 'start' and 'end' must be supplied together");
            }
            if (start.isAfter(end)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "'start' must not be after 'end'");
            }
            return persistenceService.getSnapshots(start, end);
        }

        LocalDate today = LocalDate.now();
        if (days == null || days <= 1) {
            return persistenceService.getSnapshots(today, today);
        }
        return persistenceService.getSnapshots(today.minusDays(days - 1L), today);
    }
}

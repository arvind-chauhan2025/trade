package com.example.demo.controller;

import com.example.demo.dto.OiHistoryEntry;
import com.example.demo.dto.OiChainChange;
import com.example.demo.dto.OptionOi;
import com.example.demo.dto.TrackedOiHistory;
import com.example.demo.service.OiCacheService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/** Read-only endpoints for the latest cached and historical Open Interest (OI) of tracked NIFTY options
 * and the fixed daily option chain. */
@RestController
public class OiController {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final OiCacheService oiCacheService;

    public OiController(OiCacheService oiCacheService) {
        this.oiCacheService = oiCacheService;
    }

    /** Returns the latest cached OI for every tracked label. */
    @GetMapping("/api/oi/current")
    public Map<String, OptionOi> getCurrentOi() {
        return oiCacheService.getAllOi();
    }

    /** Returns the latest cached OI for every contract in the fixed daily +/-500-point chain. */
    @GetMapping("/api/oi/chain")
    public List<OptionOi> getChainOi() {
        return oiCacheService.getChainOi();
    }

    /**
     * Returns the persisted OI history for one tracked label (e.g. {@code ATM CE}, {@code ATM PE},
     * {@code FIXED ITM CE}, {@code FIXED ITM PE}), optionally bounded by {@code from}/{@code to} dates
     * (defaults to today only).
     */
    @GetMapping("/api/oi/history/{label}")
    public List<OiHistoryEntry> getOiHistory(
            @PathVariable String label,
            @RequestParam(name = "from", required = false) LocalDate from,
            @RequestParam(name = "to", required = false) LocalDate to) {
        LocalDate today = LocalDate.now();
        LocalDate fromDate = from != null ? from : today;
        LocalDate toDate = to != null ? to : today;
        return oiCacheService.getHistory(label, fromDate, toDate);
    }

    /** Returns persisted OI snapshots for the fixed daily option chain. */
    @GetMapping("/api/oi/chain/history")
    public List<OiHistoryEntry> getChainOiHistory(
            @RequestParam(name = "from", required = false) LocalDate from,
            @RequestParam(name = "to", required = false) LocalDate to) {
        LocalDate today = LocalDate.now();
        LocalDate fromDate = from != null ? from : today;
        LocalDate toDate = to != null ? to : today;
        return oiCacheService.getChainHistory(fromDate, toDate);
    }

    /**
     * Returns the latest per-strike CE/PE OI changes for the requested date. The date defaults to
     * today in India Standard Time.
     */
    @GetMapping("/api/oi/chain/changes")
    public OiChainChange getChainOiChanges(
            @RequestParam(name = "date", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return oiCacheService.getChainChanges(date != null ? date : LocalDate.now(IST));
    }

    /** Returns the intraday OI series for the four strikes saved in the requested day's day reference. */
    @GetMapping("/api/oi/tracked/history")
    public TrackedOiHistory getTrackedOiHistory(
            @RequestParam(name = "date", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return oiCacheService.getTrackedOiHistory(date != null ? date : LocalDate.now(IST));
    }
}

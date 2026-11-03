package com.example.demo.service;

import com.example.demo.dto.OiHistoryEntry;
import com.example.demo.dto.OiChainChange;
import com.example.demo.dto.OptionContract;
import com.example.demo.dto.OptionOi;
import com.example.demo.dto.TrackedOiHistory;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fetches Open Interest (OI) for the tracked contracts (ATM CE, ATM PE, FIXED ITM CE, FIXED ITM PE) via
 * {@link AngelOneOiService} and caches the latest value per label, keyed by the same labels used
 * elsewhere in the pipeline (see {@link GreeksCacheService}, which this mirrors). Every refresh also
 * appends a history row to {@code option_oi} so OI can be inspected over time, not just as a live value.
 */
@Service
public class OiCacheService {

    private static final Logger log = LoggerFactory.getLogger(OiCacheService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final String CHAIN_LABEL = "CHAIN";
    private static final double CHAIN_RANGE_POINTS = 500.0;
    private static final List<Duration> OI_LOOKBACKS = List.of(
            Duration.ofSeconds(30), Duration.ofMinutes(5), Duration.ofMinutes(10),
            Duration.ofMinutes(30), Duration.ofHours(1));

    private final AngelOneOiService oiService;
    private final JdbcTemplate jdbcTemplate;
    private final ConcurrentHashMap<String, OptionOi> oiByLabel = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, OptionOi> oiByChainContract = new ConcurrentHashMap<>();

    public OiCacheService(AngelOneOiService oiService, DataSource dataSource) {
        this.oiService = oiService;
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    /** Creates the {@code option_oi} history table if needed. Every refresh appends a new row per label
     * instead of overwriting the previous one, preserving the full intraday history. */
    @PostConstruct
    void init() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS option_oi (
                    tick_date DATE NOT NULL,
                    tick_time VARCHAR(16) NOT NULL,
                    label VARCHAR(32) NOT NULL,
                    captured_at TIMESTAMP NOT NULL DEFAULT now(),
                    strike DOUBLE PRECISION NOT NULL,
                    option_type VARCHAR(4) NOT NULL,
                    oi DOUBLE PRECISION NOT NULL,
                    ltp DOUBLE PRECISION NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS option_oi_chain_selection (
                    trade_date DATE NOT NULL,
                    token VARCHAR(32) NOT NULL,
                    PRIMARY KEY (trade_date, token)
                )
                """);
    }

    /**
     * Selects all CE/PE contracts within 500 points of {@code referenceSpot} on the selected expiry.
     * The selected token set is persisted by trading date; subsequent starts that day resolve and reuse
     * that same set instead of recentering it on a moved spot price.
     */
    @Transactional
    public List<OptionContract> getOrInitializeChain(LocalDate tradeDate, List<OptionContract> expiryContracts,
                                                      double referenceSpot) {
        List<String> savedTokens = jdbcTemplate.query(
                "SELECT token FROM option_oi_chain_selection WHERE trade_date = ? ORDER BY token",
                (rs, rowNum) -> rs.getString("token"), tradeDate);
        if (!savedTokens.isEmpty()) {
            Map<String, OptionContract> contractsByToken = new HashMap<>();
            expiryContracts.forEach(contract -> contractsByToken.put(contract.token(), contract));
            List<OptionContract> restored = new ArrayList<>(savedTokens.size());
            for (String token : savedTokens) {
                OptionContract contract = contractsByToken.get(token);
                if (contract == null) {
                    throw new IllegalStateException("Persisted OI chain token " + token
                            + " is missing from the current Scrip Master for " + tradeDate);
                }
                restored.add(contract);
            }
            retainChainContracts(restored);
            log.info("Restored {} OI chain contracts selected for {}", restored.size(), tradeDate);
            return sortChain(restored);
        }

        List<OptionContract> selected = expiryContracts.stream()
                .filter(contract -> Math.abs(contract.strike() - referenceSpot) <= CHAIN_RANGE_POINTS)
                .filter(contract -> contract.optionType().equalsIgnoreCase("CE")
                        || contract.optionType().equalsIgnoreCase("PE"))
                .filter(contract -> !contract.token().isBlank())
                .collect(java.util.stream.Collectors.toMap(
                        OptionContract::token, contract -> contract, (first, ignored) -> first))
                .values().stream()
                .toList();
        if (selected.isEmpty()) {
            throw new IllegalStateException("No NIFTY option contracts found within +/-"
                    + CHAIN_RANGE_POINTS + " points of spot " + referenceSpot);
        }

        for (OptionContract contract : selected) {
            jdbcTemplate.update(
                    "INSERT INTO option_oi_chain_selection (trade_date, token) VALUES (?, ?)",
                    tradeDate, contract.token());
        }
        List<OptionContract> chain = sortChain(selected);
        retainChainContracts(chain);
        log.info("Selected and persisted {} OI chain contracts for {} within +/-{} points of spot {}",
                chain.size(), tradeDate, CHAIN_RANGE_POINTS, referenceSpot);
        return chain;
    }

    private void retainChainContracts(List<OptionContract> contracts) {
        List<String> chainKeys = contracts.stream().map(OiCacheService::chainKey).toList();
        oiByChainContract.keySet().removeIf(key -> !chainKeys.contains(key));
    }

    private static List<OptionContract> sortChain(List<OptionContract> contracts) {
        return contracts.stream()
                .sorted(Comparator.comparingDouble(OptionContract::strike)
                        .thenComparing(OptionContract::optionType))
                .toList();
    }

    /**
     * Updates OI for the rolling labeled contracts and the fixed daily chain in one Quote API request,
     * then persists history rows stamped with the shared {@code tickTime}.
     */
    public void refresh(Map<String, OptionContract> trackedContracts, List<OptionContract> chainContracts,
                        String tickTime) {
        if (trackedContracts.isEmpty() && chainContracts.isEmpty()) {
            return;
        }
        List<String> tokens = java.util.stream.Stream.concat(
                        trackedContracts.values().stream(), chainContracts.stream())
                .map(OptionContract::token)
                .distinct()
                .toList();
        Map<String, AngelOneOiService.OiQuote> oiByToken = oiService.getOi(tokens);

        /*trackedContracts.forEach((label, contract) -> {
            AngelOneOiService.OiQuote quote = oiByToken.get(contract.token());
            if (quote == null) {
                log.warn("No OI entry found for {} token={} strike={}", label, contract.token(), contract.strike());
                return;
            }
            OptionOi oi = new OptionOi(contract.strike(), contract.optionType(), quote.oi(), quote.ltp());
            oiByLabel.put(label, oi);
            persistOi(label, oi, tickTime);
            log.info("{} OI={} (strike={}, ltp={})", label, oi.oi(), contract.strike(), oi.ltp());
        });*/

        chainContracts.forEach(contract -> {
            AngelOneOiService.OiQuote quote = oiByToken.get(contract.token());
            if (quote == null) {
                log.warn("No OI entry found for chain contract token={} strike={} type={}",
                        contract.token(), contract.strike(), contract.optionType());
                return;
            }
            OptionOi oi = new OptionOi(contract.strike(), contract.optionType(), quote.oi(), quote.ltp());
            oiByChainContract.put(chainKey(contract), oi);
            persistOi(CHAIN_LABEL, oi, tickTime);
        });
        log.debug("Refreshed OI for {} of {} fixed chain contracts", oiByChainContract.size(), chainContracts.size());
    }

    private static String chainKey(OptionContract contract) {
        return contract.strike() + " " + contract.optionType().toUpperCase(java.util.Locale.ROOT);
    }

    /** Appends one history row for {@code label}'s just-refreshed {@link OptionOi} into the
     * {@code option_oi} table. Persistence failures are logged and swallowed so a DB hiccup never breaks
     * the in-memory cache refresh that callers depend on. */
    private void persistOi(String label, OptionOi oi, String tickTime) {
        try {
            jdbcTemplate.update("""
                    INSERT INTO option_oi (
                        tick_date, tick_time, label, strike, option_type, oi, ltp
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """,
                    LocalDate.now(IST), tickTime, label, oi.strike(), oi.optionType(), oi.oi(), oi.ltp());
        } catch (Exception ex) {
            log.warn("Failed to persist OI history for {}", label, ex);
        }
    }

    private static final RowMapper<OiHistoryEntry> OI_HISTORY_ROW_MAPPER = (rs, rowNum) -> new OiHistoryEntry(
            rs.getObject("tick_date", LocalDate.class),
            rs.getString("tick_time"),
            rs.getString("label"),
            rs.getObject("captured_at", LocalDateTime.class),
            new OptionOi(rs.getDouble("strike"), rs.getString("option_type"), rs.getDouble("oi"), rs.getDouble("ltp"))
    );

    private record ContractKey(double strike, String optionType) {
    }

    private record ChainOiSample(double oi, LocalDateTime capturedAt) {
    }

    private enum OptionSide {
        CE, PE
    }

    private record SelectedLeg(String label, double strike, String optionType) {
    }

    /**
     * Builds the latest per-strike CE/PE OI snapshot for {@code date}, including changes versus the
     * latest readings at or before 30 seconds, 5 minutes, 10 minutes, 30 minutes, and 1 hour ago, plus
     * the first stored reading for each contract on that date.
     */
    public OiChainChange getChainChanges(LocalDate date) {
        List<Map.Entry<ContractKey, ChainOiSample>> rows = jdbcTemplate.query("""
                        SELECT strike, option_type, oi, captured_at
                        FROM option_oi
                        WHERE label = ? AND tick_date = ?
                        ORDER BY captured_at, strike, option_type
                        """,
                (rs, rowNum) -> Map.entry(
                        new ContractKey(rs.getDouble("strike"), rs.getString("option_type").toUpperCase(java.util.Locale.ROOT)),
                        new ChainOiSample(rs.getDouble("oi"), rs.getObject("captured_at", LocalDateTime.class))),
                CHAIN_LABEL, date);

        LocalDateTime asOf = rows.stream()
                .map(row -> row.getValue().capturedAt())
                .max(LocalDateTime::compareTo)
                .orElse(null);
        if (asOf == null) {
            return new OiChainChange(date, null, List.of());
        }

        Map<ContractKey, List<ChainOiSample>> samplesByContract = new HashMap<>();
        for (Map.Entry<ContractKey, ChainOiSample> row : rows) {
            samplesByContract.computeIfAbsent(row.getKey(), ignored -> new ArrayList<>()).add(row.getValue());
        }

        Map<Double, Map<OptionSide, OiChainChange.SideChange>> changesByStrike = new TreeMap<>();
        for (Map.Entry<ContractKey, List<ChainOiSample>> entry : samplesByContract.entrySet()) {
            List<ChainOiSample> samples = entry.getValue();
            ChainOiSample latest = samples.get(samples.size() - 1);
            ChainOiSample first = samples.get(0);
            Map<Duration, Double> changes = new HashMap<>();
            for (Duration lookback : OI_LOOKBACKS) {
                ChainOiSample baseline = latestAtOrBefore(samples, asOf.minus(lookback));
                changes.put(lookback, baseline != null ? latest.oi() - baseline.oi() : null);
            }

            OiChainChange.SideChange sideChange = new OiChainChange.SideChange(
                    latest.oi(),
                    changes.get(Duration.ofSeconds(30)),
                    changes.get(Duration.ofMinutes(5)),
                    changes.get(Duration.ofMinutes(10)),
                    changes.get(Duration.ofMinutes(30)),
                    changes.get(Duration.ofHours(1)),
                    latest.oi() - first.oi());
            OptionSide side = OptionSide.valueOf(entry.getKey().optionType());
            changesByStrike.computeIfAbsent(entry.getKey().strike(), ignored -> new EnumMap<>(OptionSide.class))
                    .put(side, sideChange);
        }

        List<OiChainChange.StrikeOiChange> strikes = changesByStrike.entrySet().stream()
                .map(entry -> new OiChainChange.StrikeOiChange(
                        entry.getKey(),
                        entry.getValue().get(OptionSide.CE),
                        entry.getValue().get(OptionSide.PE)))
                .toList();
        return new OiChainChange(date, asOf, strikes);
    }

    /**
     * Returns the stored intraday OI series for the four option legs from the date's day reference.
     * The strike/type pairing is taken from premium_reference and only CHAIN rows from option_oi are
     * returned, ordered by the exchange tick time.
     */
    public TrackedOiHistory getTrackedOiHistory(LocalDate date) {
        List<SelectedLeg> legs = jdbcTemplate.query("""
                        SELECT atm_ce_strike, atm_pe_strike, fixed_itm_ce_strike, fixed_itm_pe_strike
                        FROM premium_reference
                        WHERE ref_type = 'day' AND tick_date = ?
                        ORDER BY captured_at
                        LIMIT 1
                        """,
                (rs, rowNum) -> {
                    List<SelectedLeg> selected = new ArrayList<>();
                    addLeg(selected, rs, "ATM CE", "atm_ce_strike", "CE");
                    addLeg(selected, rs, "ATM PE", "atm_pe_strike", "PE");
                    addLeg(selected, rs, "FIXED ITM CE", "fixed_itm_ce_strike", "CE");
                    addLeg(selected, rs, "FIXED ITM PE", "fixed_itm_pe_strike", "PE");
                    return selected;
                },
                date).stream().findFirst().orElse(List.of());

        List<TrackedOiHistory.ContractSeries> series = new ArrayList<>(legs.size());
        for (SelectedLeg leg : legs) {
            List<TrackedOiHistory.Point> points = jdbcTemplate.query("""
                            SELECT tick_time, oi, ltp
                            FROM option_oi
                            WHERE label = ? AND tick_date = ? AND strike = ? AND option_type = ?
                            ORDER BY tick_time, captured_at
                            """,
                    (rs, rowNum) -> new TrackedOiHistory.Point(
                            LocalDateTime.of(date, LocalTime.parse(rs.getString("tick_time"))),
                            rs.getDouble("oi"),
                            rs.getDouble("ltp")),
                    CHAIN_LABEL, date, leg.strike(), leg.optionType());
            series.add(new TrackedOiHistory.ContractSeries(
                    leg.label(), leg.strike(), leg.optionType(), points));
        }
        return new TrackedOiHistory(date, List.copyOf(series));
    }

    private static void addLeg(List<SelectedLeg> legs, java.sql.ResultSet rs, String label,
                               String strikeColumn, String optionType) throws java.sql.SQLException {
        double strike = rs.getDouble(strikeColumn);
        if (!rs.wasNull()) {
            legs.add(new SelectedLeg(label, strike, optionType));
        }
    }

    private static ChainOiSample latestAtOrBefore(List<ChainOiSample> samples, LocalDateTime target) {
        int low = 0;
        int high = samples.size() - 1;
        ChainOiSample result = null;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            ChainOiSample sample = samples.get(middle);
            if (!sample.capturedAt().isAfter(target)) {
                result = sample;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return result;
    }

    /** Returns every persisted {@link OiHistoryEntry} for {@code label} between {@code fromDate} and
     * {@code toDate} (inclusive), ordered chronologically by capture time. */
    public List<OiHistoryEntry> getHistory(String label, LocalDate fromDate, LocalDate toDate) {
        return jdbcTemplate.query("""
                        SELECT tick_date, tick_time, label, captured_at, strike, option_type, oi, ltp
                        FROM option_oi WHERE label = ? AND tick_date BETWEEN ? AND ? ORDER BY captured_at
                        """,
                OI_HISTORY_ROW_MAPPER, label, fromDate, toDate);
    }

    /** Returns persisted history for the fixed daily option chain. */
    public List<OiHistoryEntry> getChainHistory(LocalDate fromDate, LocalDate toDate) {
        return getHistory(CHAIN_LABEL, fromDate, toDate);
    }

    /** Returns the cached {@link OptionOi} for a label, or null if unavailable. <b>Does not validate
     * strike</b> — see {@link GreeksCacheService#getGreek(String)} for the same staleness caveat; prefer
     * {@link #getOi(String, double)} when the expected strike is known. */
    public OptionOi getOi(String label) {
        return oiByLabel.get(label);
    }

    /** Strike-validated variant of {@link #getOi(String)}: returns the cached {@link OptionOi} for
     * {@code label} only if it was fetched for exactly {@code expectedStrike}. Returns {@code null} (and
     * logs a warning) otherwise, e.g. right after an ATM/ITM re-selection swapped strikes but the periodic
     * OI refresh hasn't caught up yet. */
    public OptionOi getOi(String label, double expectedStrike) {
        OptionOi oi = oiByLabel.get(label);
        if (oi == null) {
            return null;
        }
        if (Double.compare(oi.strike(), expectedStrike) != 0) {
            log.warn("Stale OI for {}: cached strike={} but expected strike={}; suppressing to avoid "
                    + "mismatched OI", label, oi.strike(), expectedStrike);
            return null;
        }
        return oi;
    }

    /** Returns an immutable snapshot of all cached OI values. */
    public Map<String, OptionOi> getAllOi() {
        return Map.copyOf(oiByLabel);
    }

    /** Returns the latest available OI snapshot for the fixed daily chain, ordered by strike then type. */
    public List<OptionOi> getChainOi() {
        return oiByChainContract.values().stream()
                .sorted(Comparator.comparingDouble(OptionOi::strike).thenComparing(OptionOi::optionType))
                .toList();
    }
}

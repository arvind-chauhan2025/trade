package com.example.demo.service;

import com.example.demo.dto.BankNiftyDivergencePoint;
import com.example.demo.dto.OptionContract;
import com.example.demo.dto.OptionGreek;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class BankNiftyDivergencePersistenceService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private final JdbcTemplate jdbcTemplate;

    public BankNiftyDivergencePersistenceService(DataSource dataSource) {
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    @PostConstruct
    void init() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS banknifty_fixed_itm_selection (
                    tick_date DATE PRIMARY KEY,
                    expiry DATE NOT NULL,
                    ce_token VARCHAR(32) NOT NULL,
                    ce_strike DOUBLE PRECISION NOT NULL,
                    pe_token VARCHAR(32) NOT NULL,
                    pe_strike DOUBLE PRECISION NOT NULL,
                    selected_at TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS banknifty_divergence_reference (
                    tick_date DATE PRIMARY KEY,
                    reference_time TIME NOT NULL,
                    banknifty DOUBLE PRECISION NOT NULL,
                    ce_premium DOUBLE PRECISION NOT NULL,
                    ce_strike DOUBLE PRECISION NOT NULL,
                    ce_delta DOUBLE PRECISION,
                    ce_gamma DOUBLE PRECISION,
                    ce_theta DOUBLE PRECISION,
                    pe_premium DOUBLE PRECISION NOT NULL,
                    pe_strike DOUBLE PRECISION NOT NULL,
                    pe_delta DOUBLE PRECISION,
                    pe_gamma DOUBLE PRECISION,
                    pe_theta DOUBLE PRECISION
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS banknifty_interval_divergence_state (
                    tick_date DATE NOT NULL,
                    label VARCHAR(32) NOT NULL,
                    premium DOUBLE PRECISION NOT NULL,
                    banknifty DOUBLE PRECISION NOT NULL,
                    strike DOUBLE PRECISION NOT NULL,
                    snapshot_time TIME NOT NULL,
                    cumulative_divergence DOUBLE PRECISION NOT NULL,
                    updated_at TIMESTAMP NOT NULL DEFAULT now(),
                    PRIMARY KEY (tick_date, label)
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS banknifty_divergence_snapshot (
                    id BIGSERIAL PRIMARY KEY,
                    tick_date DATE NOT NULL,
                    tick_time TIME NOT NULL,
                    captured_at TIMESTAMP NOT NULL DEFAULT now(),
                    reference_time TIME,
                    banknifty DOUBLE PRECISION,
                    fixed_itm_ce DOUBLE PRECISION,
                    fixed_itm_ce_strike DOUBLE PRECISION,
                    fixed_itm_ce_expected DOUBLE PRECISION,
                    fixed_itm_ce_divergence DOUBLE PRECISION,
                    fixed_itm_ce_cumulative_divergence DOUBLE PRECISION NOT NULL,
                    fixed_itm_pe DOUBLE PRECISION,
                    fixed_itm_pe_strike DOUBLE PRECISION,
                    fixed_itm_pe_expected DOUBLE PRECISION,
                    fixed_itm_pe_divergence DOUBLE PRECISION,
                    fixed_itm_pe_cumulative_divergence DOUBLE PRECISION NOT NULL
                )
                """);
    }

    public record Selection(LocalDate expiry, String ceToken, double ceStrike,
                            String peToken, double peStrike, Instant selectedAt) {
    }

    public record Reference(LocalTime time, double bankNifty,
                            double cePremium, double ceStrike, OptionGreek ceGreek,
                            double pePremium, double peStrike, OptionGreek peGreek) {
    }

    public record IntervalState(double premium, double bankNifty, double strike,
                                LocalTime time, double cumulativeDivergence) {
    }

    public Map<String, IntervalState> restoreIntervalState(LocalDate date) {
        List<Map.Entry<String, IntervalState>> rows = jdbcTemplate.query("""
                        SELECT label, premium, banknifty, strike, snapshot_time, cumulative_divergence
                        FROM banknifty_interval_divergence_state WHERE tick_date = ?
                        """,
                (rs, rowNum) -> Map.entry(rs.getString("label"), new IntervalState(
                        rs.getDouble("premium"), rs.getDouble("banknifty"), rs.getDouble("strike"),
                        rs.getTime("snapshot_time").toLocalTime(), rs.getDouble("cumulative_divergence"))),
                date);
        Map<String, IntervalState> result = new LinkedHashMap<>();
        for (Map.Entry<String, IntervalState> row : rows) {
            result.put(row.getKey(), row.getValue());
        }
        return result;
    }

    public Reference restoreReference(LocalDate date) {
        List<Reference> rows = jdbcTemplate.query("""
                        SELECT * FROM banknifty_divergence_reference WHERE tick_date = ?
                        """,
                (rs, rowNum) -> new Reference(
                        rs.getTime("reference_time").toLocalTime(), rs.getDouble("banknifty"),
                        rs.getDouble("ce_premium"), rs.getDouble("ce_strike"), greek(rs, "ce"),
                        rs.getDouble("pe_premium"), rs.getDouble("pe_strike"), greek(rs, "pe")),
                date);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private OptionGreek greek(ResultSet rs, String prefix) throws SQLException {
        Double delta = nullableDouble(rs, prefix + "_delta");
        Double gamma = nullableDouble(rs, prefix + "_gamma");
        Double theta = nullableDouble(rs, prefix + "_theta");
        if (delta == null || gamma == null || theta == null) {
            return null;
        }
        return new OptionGreek(rs.getDouble(prefix + "_strike"),
                prefix.equals("ce") ? "CE" : "PE", delta, gamma, theta, 0.0, 0.0);
    }

    private Double nullableDouble(ResultSet rs, String column) throws SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? null : value;
    }

    public Selection restoreSelection(LocalDate date) {
        List<Selection> rows = jdbcTemplate.query("""
                        SELECT expiry, ce_token, ce_strike, pe_token, pe_strike, selected_at
                        FROM banknifty_fixed_itm_selection WHERE tick_date = ?
                        """,
                (rs, rowNum) -> new Selection(rs.getObject("expiry", LocalDate.class),
                        rs.getString("ce_token"), rs.getDouble("ce_strike"),
                        rs.getString("pe_token"), rs.getDouble("pe_strike"),
                        rs.getTimestamp("selected_at").toInstant()),
                date);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public void persistSelection(LocalDate date, OptionContract ce, OptionContract pe, Instant selectedAt) {
        jdbcTemplate.update("""
                INSERT INTO banknifty_fixed_itm_selection
                    (tick_date, expiry, ce_token, ce_strike, pe_token, pe_strike, selected_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tick_date) DO UPDATE SET
                    expiry = EXCLUDED.expiry, ce_token = EXCLUDED.ce_token, ce_strike = EXCLUDED.ce_strike,
                    pe_token = EXCLUDED.pe_token, pe_strike = EXCLUDED.pe_strike, selected_at = EXCLUDED.selected_at
                """, date, ce.expiry(), ce.token(), ce.strike(), pe.token(), pe.strike(),
                LocalDateTime.ofInstant(selectedAt, IST));
    }

    public void persistReference(LocalDate date, Reference reference) {
        jdbcTemplate.update("""
                INSERT INTO banknifty_divergence_reference (
                    tick_date, reference_time, banknifty,
                    ce_premium, ce_strike, ce_delta, ce_gamma, ce_theta,
                    pe_premium, pe_strike, pe_delta, pe_gamma, pe_theta
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (tick_date) DO NOTHING
                """, date, Time.valueOf(reference.time()), reference.bankNifty(),
                reference.cePremium(), reference.ceStrike(), delta(reference.ceGreek()),
                gamma(reference.ceGreek()), theta(reference.ceGreek()),
                reference.pePremium(), reference.peStrike(), delta(reference.peGreek()),
                gamma(reference.peGreek()), theta(reference.peGreek()));
    }

    private Double delta(OptionGreek greek) {
        return greek == null ? null : greek.delta();
    }

    private Double gamma(OptionGreek greek) {
        return greek == null ? null : greek.gamma();
    }

    private Double theta(OptionGreek greek) {
        return greek == null ? null : greek.theta();
    }

    public void persistIntervalState(LocalDate date, String label, IntervalState state) {
        jdbcTemplate.update("""
                INSERT INTO banknifty_interval_divergence_state (
                    tick_date, label, premium, banknifty, strike, snapshot_time, cumulative_divergence, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, now())
                ON CONFLICT (tick_date, label) DO UPDATE SET
                    premium = EXCLUDED.premium, banknifty = EXCLUDED.banknifty,
                    strike = EXCLUDED.strike, snapshot_time = EXCLUDED.snapshot_time,
                    cumulative_divergence = EXCLUDED.cumulative_divergence, updated_at = now()
                """, date, label, state.premium(), state.bankNifty(), state.strike(),
                Time.valueOf(state.time()), state.cumulativeDivergence());
    }

    public void persistSnapshot(BankNiftyDivergencePoint point) {
        jdbcTemplate.update("""
                INSERT INTO banknifty_divergence_snapshot (
                    tick_date, tick_time, captured_at, reference_time, banknifty,
                    fixed_itm_ce, fixed_itm_ce_strike, fixed_itm_ce_expected, fixed_itm_ce_divergence,
                    fixed_itm_ce_cumulative_divergence,
                    fixed_itm_pe, fixed_itm_pe_strike, fixed_itm_pe_expected, fixed_itm_pe_divergence,
                    fixed_itm_pe_cumulative_divergence
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, point.tickDate(), Time.valueOf(point.tickTime()), point.capturedAt(),
                point.referenceTime() == null ? null : Time.valueOf(point.referenceTime()),
                point.bankNifty(), point.fixedItmCe(), point.fixedItmCeStrike(),
                point.fixedItmCeExpected(), point.fixedItmCeDivergence(),
                point.fixedItmCeCumulativeDivergence(), point.fixedItmPe(), point.fixedItmPeStrike(),
                point.fixedItmPeExpected(), point.fixedItmPeDivergence(),
                point.fixedItmPeCumulativeDivergence());
    }

    /** Returns persisted Bank Nifty divergence broadcast snapshots in chronological order. */
    public List<BankNiftyDivergencePoint> getSnapshots(LocalDate fromDate, LocalDate toDate) {
        return jdbcTemplate.query("""
                        SELECT tick_date, tick_time, captured_at, reference_time, banknifty,
                               fixed_itm_ce, fixed_itm_ce_strike, fixed_itm_ce_expected,
                               fixed_itm_ce_divergence, fixed_itm_ce_cumulative_divergence,
                               fixed_itm_pe, fixed_itm_pe_strike, fixed_itm_pe_expected,
                               fixed_itm_pe_divergence, fixed_itm_pe_cumulative_divergence
                        FROM banknifty_divergence_snapshot
                        WHERE tick_date BETWEEN ? AND ?
                        ORDER BY tick_date, tick_time, captured_at, id
                        """,
                (rs, rowNum) -> new BankNiftyDivergencePoint(
                        rs.getObject("tick_date", LocalDate.class),
                        rs.getTime("tick_time").toLocalTime(),
                        rs.getObject("captured_at", LocalDateTime.class),
                        rs.getTime("reference_time") != null
                                ? rs.getTime("reference_time").toLocalTime() : null,
                        nullableDouble(rs, "banknifty"),
                        nullableDouble(rs, "fixed_itm_ce"),
                        nullableDouble(rs, "fixed_itm_ce_strike"),
                        nullableDouble(rs, "fixed_itm_ce_expected"),
                        nullableDouble(rs, "fixed_itm_ce_divergence"),
                        rs.getDouble("fixed_itm_ce_cumulative_divergence"),
                        nullableDouble(rs, "fixed_itm_pe"),
                        nullableDouble(rs, "fixed_itm_pe_strike"),
                        nullableDouble(rs, "fixed_itm_pe_expected"),
                        nullableDouble(rs, "fixed_itm_pe_divergence"),
                        rs.getDouble("fixed_itm_pe_cumulative_divergence")),
                fromDate, toDate);
    }

    /** Returns persisted snapshots whose tick date/time is within the inclusive bounds. */
    public List<BankNiftyDivergencePoint> getSnapshots(LocalDateTime from, LocalDateTime to) {
        return getSnapshots(from.toLocalDate(), to.toLocalDate()).stream()
                .filter(point -> {
                    LocalDateTime tickDateTime = LocalDateTime.of(point.tickDate(), point.tickTime());
                    return !tickDateTime.isBefore(from) && !tickDateTime.isAfter(to);
                })
                .toList();
    }

}

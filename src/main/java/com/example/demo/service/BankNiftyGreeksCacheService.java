package com.example.demo.service;

import com.example.demo.config.MockGreeksProperties;
import com.example.demo.dto.OptionContract;
import com.example.demo.dto.OptionGreek;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class BankNiftyGreeksCacheService {

    private static final Logger log = LoggerFactory.getLogger(BankNiftyGreeksCacheService.class);

    private final AngelOneOptionGreeksService greeksService;
    private final MockGreeksProperties mockProperties;
    private final JdbcTemplate jdbcTemplate;
    private final Map<String, OptionGreek> greeksByLabel = new ConcurrentHashMap<>();

    public BankNiftyGreeksCacheService(AngelOneOptionGreeksService greeksService,
                                        MockGreeksProperties mockProperties, DataSource dataSource) {
        this.greeksService = greeksService;
        this.mockProperties = mockProperties;
        this.jdbcTemplate = new JdbcTemplate(dataSource);
    }

    @PostConstruct
    void init() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS banknifty_option_greeks (
                    tick_date DATE NOT NULL,
                    tick_time VARCHAR(16) NOT NULL,
                    label VARCHAR(32) NOT NULL,
                    captured_at TIMESTAMP NOT NULL DEFAULT now(),
                    strike DOUBLE PRECISION NOT NULL,
                    option_type VARCHAR(4) NOT NULL,
                    delta DOUBLE PRECISION NOT NULL,
                    gamma DOUBLE PRECISION NOT NULL,
                    theta DOUBLE PRECISION NOT NULL,
                    vega DOUBLE PRECISION NOT NULL,
                    implied_volatility DOUBLE PRECISION NOT NULL
                )
                """);
    }

    public void refresh(LocalDate expiry, OptionContract ce, OptionContract pe, String tickTime) {
        if (mockProperties.isEnabled()) {
            cache("FIXED ITM CE", mock(ce, true), tickTime);
            cache("FIXED ITM PE", mock(pe, false), tickTime);
            return;
        }
        List<OptionGreek> greeks = greeksService.getGreeks("BANKNIFTY", expiry);
        updateFromResponse("FIXED ITM CE", ce, greeks, tickTime);
        updateFromResponse("FIXED ITM PE", pe, greeks, tickTime);
    }

    private OptionGreek mock(OptionContract contract, boolean call) {
        double delta = call ? Math.abs(mockProperties.getDelta()) : -Math.abs(mockProperties.getDelta());
        return new OptionGreek(contract.strike(), contract.optionType(), delta,
                mockProperties.getGamma(), mockProperties.getTheta(),
                mockProperties.getVega(), mockProperties.getImpliedVolatility());
    }

    private void updateFromResponse(String label, OptionContract contract, List<OptionGreek> greeks, String tickTime) {
        greeks.stream()
                .filter(greek -> greek.optionType().equalsIgnoreCase(contract.optionType())
                        && Double.compare(greek.strike(), contract.strike()) == 0)
                .findFirst()
                .ifPresentOrElse(
                        greek -> cache(label, greek, tickTime),
                        () -> log.warn("No BANKNIFTY Greeks entry found for {} strike={} expiry={}",
                                label, contract.strike(), contract.expiry()));
    }

    private void cache(String label, OptionGreek greek, String tickTime) {
        greeksByLabel.put(label, greek);
        try {
            jdbcTemplate.update("""
                    INSERT INTO banknifty_option_greeks (
                        tick_date, tick_time, label, strike, option_type, delta, gamma, theta, vega, implied_volatility
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    LocalDate.now(ZoneId.of("Asia/Kolkata")), tickTime, label, greek.strike(), greek.optionType(),
                    greek.delta(), greek.gamma(), greek.theta(), greek.vega(), greek.impliedVolatility());
        } catch (Exception ex) {
            log.warn("Failed to persist BANKNIFTY Greeks history for {}", label, ex);
        }
    }

    public OptionGreek getGreek(String label, double strike) {
        OptionGreek greek = greeksByLabel.get(label);
        return greek != null && Double.compare(greek.strike(), strike) == 0 ? greek : null;
    }
}

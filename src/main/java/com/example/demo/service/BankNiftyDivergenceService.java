package com.example.demo.service;

import com.example.demo.dto.BankNiftyDivergencePoint;
import com.example.demo.dto.BankNiftyMarketSnapshot;
import com.example.demo.dto.OptionGreek;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;

@Service
public class BankNiftyDivergenceService {

    private static final Logger log = LoggerFactory.getLogger(BankNiftyDivergenceService.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime MARKET_OPEN = LocalTime.of(9, 15);
    private static final String CE_LABEL = "FIXED ITM CE";
    private static final String PE_LABEL = "FIXED ITM PE";

    private final BankNiftyGreeksCacheService greeksCacheService;
    private final BankNiftyDivergencePersistenceService persistenceService;
    private final Map<String, BankNiftyDivergencePersistenceService.IntervalState> intervalStates = new HashMap<>();
    private LocalDate currentDate;
    private BankNiftyDivergencePersistenceService.Reference dayReference;

    public BankNiftyDivergenceService(BankNiftyGreeksCacheService greeksCacheService,
                                       BankNiftyDivergencePersistenceService persistenceService) {
        this.greeksCacheService = greeksCacheService;
        this.persistenceService = persistenceService;
    }

    @PostConstruct
    void restoreToday() {
        currentDate = LocalDate.now(IST);
        dayReference = persistenceService.restoreReference(currentDate);
        intervalStates.putAll(persistenceService.restoreIntervalState(currentDate));
        if (dayReference != null || !intervalStates.isEmpty()) {
            log.info("Restored BANKNIFTY divergence state for {} (reference={}, interval labels={})",
                    currentDate, dayReference != null, intervalStates.size());
        }
    }

    public synchronized BankNiftyDivergencePoint process(BankNiftyMarketSnapshot snapshot) {
        LocalDate today = LocalDate.now(IST);
        if (!today.equals(currentDate)) {
            currentDate = today;
            dayReference = null;
            intervalStates.clear();
            log.info("New BANKNIFTY trading date {}; divergence references and cumulative totals reset", today);
        }

        if (dayReference == null && snapshot.isComplete() && !snapshot.tickTime().isBefore(MARKET_OPEN)) {
            OptionGreek ceGreek = greeksCacheService.getGreek(CE_LABEL, snapshot.fixedItmCeStrike());
            OptionGreek peGreek = greeksCacheService.getGreek(PE_LABEL, snapshot.fixedItmPeStrike());
            BankNiftyDivergencePersistenceService.Reference captured =
                    new BankNiftyDivergencePersistenceService.Reference(
                            snapshot.tickTime(), snapshot.bankNifty(),
                            snapshot.fixedItmCe(), snapshot.fixedItmCeStrike(), ceGreek,
                            snapshot.fixedItmPe(), snapshot.fixedItmPeStrike(), peGreek);
            persistenceService.persistReference(today, captured);
            dayReference = captured;
            log.info("Captured BANKNIFTY fixed-ITM day reference at {}: spot={}, CE strike={}, PE strike={}",
                    snapshot.tickTime(), snapshot.bankNifty(),
                    snapshot.fixedItmCeStrike(), snapshot.fixedItmPeStrike());
        }

        processInterval(CE_LABEL, snapshot.fixedItmCe(), snapshot.fixedItmCeStrike(), snapshot);
        processInterval(PE_LABEL, snapshot.fixedItmPe(), snapshot.fixedItmPeStrike(), snapshot);

        Double ceExpected = expected(snapshot.fixedItmCe(), snapshot.fixedItmCeStrike(),
                dayReference != null ? dayReference.cePremium() : null,
                dayReference != null ? dayReference.ceStrike() : null,
                dayReference != null ? dayReference.ceGreek() : null, snapshot);
        Double peExpected = expected(snapshot.fixedItmPe(), snapshot.fixedItmPeStrike(),
                dayReference != null ? dayReference.pePremium() : null,
                dayReference != null ? dayReference.peStrike() : null,
                dayReference != null ? dayReference.peGreek() : null, snapshot);
        double ceCumulative = cumulative(CE_LABEL);
        double peCumulative = cumulative(PE_LABEL);
        BankNiftyDivergencePoint point = new BankNiftyDivergencePoint(
                today, snapshot.tickTime(), LocalDateTime.now(IST),
                dayReference != null ? dayReference.time() : null,
                snapshot.bankNifty(), snapshot.fixedItmCe(), snapshot.fixedItmCeStrike(),
                ceExpected, ceExpected == null || snapshot.fixedItmCe() == null
                        ? null : snapshot.fixedItmCe() - ceExpected,
                ceCumulative,
                snapshot.fixedItmPe(), snapshot.fixedItmPeStrike(),
                peExpected, peExpected == null || snapshot.fixedItmPe() == null
                        ? null : snapshot.fixedItmPe() - peExpected,
                peCumulative);
        persistenceService.persistSnapshot(point);
        return point;
    }

    private void processInterval(String label, Double premium, Double strike, BankNiftyMarketSnapshot snapshot) {
        if (premium == null || strike == null || snapshot.bankNifty() == null || snapshot.tickTime() == null) {
            return;
        }
        BankNiftyDivergencePersistenceService.IntervalState previous = intervalStates.get(label);
        double cumulative = previous != null ? previous.cumulativeDivergence() : 0.0;
        if (previous == null || Double.compare(previous.strike(), strike) != 0) {
            saveInterval(label, premium, snapshot.bankNifty(), strike, snapshot.tickTime(), cumulative);
            return;
        }
        if (snapshot.tickTime().isBefore(previous.time())) {
            log.warn("Ignoring out-of-order BANKNIFTY {} snapshot at {}; latest state is {}",
                    label, snapshot.tickTime(), previous.time());
            return;
        }
        if (snapshot.tickTime().equals(previous.time())
                && Double.compare(previous.premium(), premium) == 0
                && Double.compare(previous.bankNifty(), snapshot.bankNifty()) == 0) {
            return;
        }

        OptionGreek greek = greeksCacheService.getGreek(label, strike);
        if (greek == null) {
            log.debug("Skipping BANKNIFTY interval divergence for {}: no live Greek cached for strike={}",
                    label, strike);
            return;
        }
        double spotChange = snapshot.bankNifty() - previous.bankNifty();
        double elapsedDays = Duration.between(previous.time(), snapshot.tickTime()).toMillis() / 86_400_000.0;
        double expectedPremiumChange = greek.delta() * spotChange
                + 0.5 * greek.gamma() * spotChange * spotChange
                + greek.theta() * elapsedDays;
        cumulative += (premium - previous.premium()) - expectedPremiumChange;
        saveInterval(label, premium, snapshot.bankNifty(), strike, snapshot.tickTime(), cumulative);
    }

    private void saveInterval(String label, double premium, double spot, double strike,
                              LocalTime time, double cumulative) {
        BankNiftyDivergencePersistenceService.IntervalState next =
                new BankNiftyDivergencePersistenceService.IntervalState(premium, spot, strike, time, cumulative);
        persistenceService.persistIntervalState(currentDate, label, next);
        intervalStates.put(label, next);
    }

    private double cumulative(String label) {
        BankNiftyDivergencePersistenceService.IntervalState state = intervalStates.get(label);
        return state != null ? state.cumulativeDivergence() : 0.0;
    }

    private Double expected(Double actualPremium, Double actualStrike, Double referencePremium,
                            Double referenceStrike, OptionGreek referenceGreek,
                            BankNiftyMarketSnapshot snapshot) {
        if (dayReference == null || actualPremium == null || actualStrike == null
                || referencePremium == null || referenceStrike == null || referenceGreek == null
                || snapshot.bankNifty() == null
                || Double.compare(actualStrike, referenceStrike) != 0) {
            return null;
        }
        double spotChange = snapshot.bankNifty() - dayReference.bankNifty();
        double elapsedDays = Duration.between(dayReference.time(), snapshot.tickTime()).toMillis() / 86_400_000.0;
        return referencePremium + referenceGreek.delta() * spotChange
                + 0.5 * referenceGreek.gamma() * spotChange * spotChange
                + referenceGreek.theta() * elapsedDays;
    }
}

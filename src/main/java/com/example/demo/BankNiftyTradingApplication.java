package com.example.demo;

import com.example.demo.config.BankNiftyProperties;
import com.example.demo.dto.BankNiftyMarketSnapshot;
import com.example.demo.dto.OptionContract;
import com.example.demo.service.AngelOneAuthService;
import com.example.demo.service.BankNiftyDivergencePersistenceService;
import com.example.demo.service.BankNiftyFixedItmSelectionService;
import com.example.demo.service.BankNiftyGreeksCacheService;
import com.example.demo.service.BankNiftyMarketDataService;
import com.example.demo.service.BankNiftySpotPriceService;
import com.example.demo.service.BankNiftyTickStore;
import com.example.demo.service.ScripMasterService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class BankNiftyTradingApplication implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BankNiftyTradingApplication.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final BankNiftyProperties properties;
    private final BankNiftySpotPriceService spotPriceService;
    private final ScripMasterService scripMasterService;
    private final BankNiftyFixedItmSelectionService selectionService;
    private final BankNiftyDivergencePersistenceService persistenceService;
    private final BankNiftyGreeksCacheService greeksCacheService;
    private final BankNiftyMarketDataService marketDataService;
    private final BankNiftyTickStore tickStore;
    private final AngelOneAuthService authService;
    private final AtomicBoolean active = new AtomicBoolean();
    private volatile LocalDate expiry;
    private volatile OptionContract ce;
    private volatile OptionContract pe;

    @Value("${trading.run-on-startup:false}")
    private boolean runOnStartup;

    public BankNiftyTradingApplication(BankNiftyProperties properties,
                                       BankNiftySpotPriceService spotPriceService,
                                       ScripMasterService scripMasterService,
                                       BankNiftyFixedItmSelectionService selectionService,
                                       BankNiftyDivergencePersistenceService persistenceService,
                                       BankNiftyGreeksCacheService greeksCacheService,
                                       BankNiftyMarketDataService marketDataService,
                                       BankNiftyTickStore tickStore,
                                       AngelOneAuthService authService) {
        this.properties = properties;
        this.spotPriceService = spotPriceService;
        this.scripMasterService = scripMasterService;
        this.selectionService = selectionService;
        this.persistenceService = persistenceService;
        this.greeksCacheService = greeksCacheService;
        this.marketDataService = marketDataService;
        this.tickStore = tickStore;
        this.authService = authService;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (runOnStartup && properties.isEnabled()) {
            log.info("trading.run-on-startup=true; starting the separate BANKNIFTY pipeline");
            startPipeline();
        }
    }

    @Scheduled(cron = "0 15 9 * * MON-FRI", zone = "Asia/Kolkata")
    public synchronized void startPipeline() {
        if (!properties.isEnabled() || !active.compareAndSet(false, true)) {
            return;
        }
        try {
            LocalDate today = LocalDate.now(IST);
            double spot = spotPriceService.getBankNiftySpotPrice();
            List<OptionContract> contracts = scripMasterService.getBankNiftyOptions();
            BankNiftyDivergencePersistenceService.Selection restored =
                    persistenceService.restoreSelection(today);
            OptionContract selectedCe = null;
            OptionContract selectedPe = null;
            if (restored != null && !restored.expiry().isBefore(today)) {
                selectedCe = findByToken(contracts, restored.ceToken());
                selectedPe = findByToken(contracts, restored.peToken());
            }

            if (selectedCe == null || selectedPe == null) {
                BankNiftyFixedItmSelectionService.Selection selection =
                        selectionService.select(contracts, spot, today);
                selectedCe = selection.ce();
                selectedPe = selection.pe();
                persistenceService.persistSelection(today, selectedCe, selectedPe, java.time.Instant.now());
                log.info("Selected BANKNIFTY expiry={} fixed ITM CE={} PE={}",
                        selection.expiry(), selectedCe.strike(), selectedPe.strike());
            } else {
                log.info("Restored today's BANKNIFTY fixed ITM selection: expiry={} CE={} PE={}",
                        selectedCe.expiry(), selectedCe.strike(), selectedPe.strike());
            }

            ce = selectedCe;
            pe = selectedPe;
            expiry = selectedCe.expiry();
            refreshGreeks();
            marketDataService.start(authService.getJwtToken(), authService.getFeedToken(), ce, pe);
            log.info("Separate BANKNIFTY SmartStream subscription initiated");
        } catch (Exception ex) {
            active.set(false);
            log.error("Failed to bootstrap separate BANKNIFTY divergence pipeline", ex);
        }
    }

    @Scheduled(fixedRate = 30_000)
    public void refreshGreeks() {
        if (!active.get()) {
            return;
        }
        OptionContract selectedCe = ce;
        OptionContract selectedPe = pe;
        LocalDate selectedExpiry = expiry;
        if (selectedCe == null || selectedPe == null || selectedExpiry == null) {
            return;
        }
        BankNiftyMarketSnapshot latest = tickStore.getLatestCompleteSnapshot();
        String tickTime = latest != null
                ? latest.tickTime().toString()
                : LocalTime.now(IST).format(DateTimeFormatter.ofPattern("HH:mm:ss"));
        try {
            greeksCacheService.refresh(selectedExpiry, selectedCe, selectedPe, tickTime);
        } catch (Exception ex) {
            log.warn("Failed to refresh BANKNIFTY Option Greeks", ex);
        }
    }

    @Scheduled(cron = "0 30 15 * * MON-FRI", zone = "Asia/Kolkata")
    public synchronized void stopPipeline() {
        active.set(false);
        marketDataService.stop();
        ce = null;
        pe = null;
        expiry = null;
        log.info("Separate BANKNIFTY SmartStream subscription stopped for market close");
    }

    @PreDestroy
    void shutdown() {
        marketDataService.stop();
    }

    private OptionContract findByToken(List<OptionContract> contracts, String token) {
        return contracts.stream().filter(contract -> contract.token().equals(token)).findFirst().orElse(null);
    }
}

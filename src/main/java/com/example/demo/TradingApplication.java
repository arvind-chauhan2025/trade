package com.example.demo;

import com.example.demo.config.AngelOneProperties;
import com.example.demo.dto.OptionContract;
import com.example.demo.dto.TickSnapshot;
import com.example.demo.service.AngelOneAuthService;
import com.example.demo.service.AngelOneMarketDataService;
import com.example.demo.service.NiftyOptionSelector;
import com.example.demo.service.NiftySpotPriceService;
import com.example.demo.service.PaperTradeClosedEvent;
import com.example.demo.service.PaperTradingService;
import com.example.demo.service.PremiumReferenceService;
import com.example.demo.service.ScripMasterService;
import com.example.demo.service.FixedItmSelectionService;
import com.example.demo.service.GreeksCacheService;
import com.example.demo.service.OiCacheService;
import com.example.demo.service.TickPersistenceService;
import com.example.demo.service.TrackedSelectionPersistenceService;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Orchestrates Step 1 of the NIFTY live options trading analytics backend:
 * fetch the NIFTY spot price, resolve the nearest expiry and ATM CE contract
 * from the Scrip Master, log in to Angel One, and start streaming live LTP
 * ticks for both instruments over SmartStream.
 * <p>
 * The pipeline is scheduled to start automatically at market open (9:15 AM
 * IST) and stop at market close (3:30 PM IST) on trading weekdays. Every
 * trading day therefore starts from that morning's own spot — ATM/ITM
 * selections are never restored/pinned from a previous day. On top of that,
 * {@link #reselectAtmItmIfWindowElapsed()} re-runs the same ATM/ITM selection
 * every {@code angelone.atm-itm-reselect-minutes} (default 30) minutes during
 * the day using the latest live spot, so strikes track the market intraday
 * while staying fixed for the rest of each window.
 * <p>
 * A strike swap unsubscribes the old strike's live feed and re-anchors the shared rolling premium
 * reference, which would silently corrupt an in-flight {@code PaperTradingService} trade (its
 * entry-anchored reference/live premium belongs to the strike being dropped). So while
 * {@link PaperTradingService#hasOpenPosition()} is {@code true}, {@link #reselectAtmItmIfWindowElapsed()}
 * defers re-selection entirely — even if its 30-minute window has elapsed — and only proceeds once that
 * trade closes. {@link #onPaperTradeClosed(PaperTradeClosedEvent)} listens for the trade's close event
 * and immediately re-checks, so a re-selection overdue during the trade fires right away instead of
 * waiting up to a minute for the next scheduled tick.
 */
@Component
public class TradingApplication implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TradingApplication.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final NiftySpotPriceService niftySpotPriceService;
    private final ScripMasterService scripMasterService;
    private final NiftyOptionSelector niftyOptionSelector;
    private final AngelOneAuthService angelOneAuthService;
    private final AngelOneMarketDataService angelOneMarketDataService;
    private final AngelOneProperties properties;
    private final FixedItmSelectionService fixedItmSelectionService;
    private final GreeksCacheService greeksCacheService;
    private final OiCacheService oiCacheService;
    private final PremiumReferenceService premiumReferenceService;
    private final PaperTradingService paperTradingService;
    private final TrackedSelectionPersistenceService trackedSelectionPersistenceService;

    @Value("${trading.run-on-startup:false}")
    private boolean OnStartup;

    private final AtomicBoolean pipelineActive = new AtomicBoolean(false);
    private volatile LocalDate trackedExpiry;
    private volatile Map<String, OptionContract> trackedContracts = Map.of();
    /** Contracts for the currently tracked expiry only, cached at pipeline start so each 30-minute
     * re-selection doesn't need to re-download/re-filter the full Scrip Master. */
    private volatile List<OptionContract> trackedExpiryContracts = List.of();
    /** OI chain selected around the first spot of the trading day; unlike ATM/ITM, this never rolls intraday. */
    private volatile List<OptionContract> trackedOiChainContracts = List.of();
    /** When the ATM/ITM strikes were last (re-)selected; drives the 30-minute rolling window. */
    private volatile Instant lastAtmItmSelectionAt;

    public TradingApplication(NiftySpotPriceService niftySpotPriceService,
                               ScripMasterService scripMasterService,
                               NiftyOptionSelector niftyOptionSelector,
                               AngelOneAuthService angelOneAuthService,
                               AngelOneMarketDataService angelOneMarketDataService,
                               AngelOneProperties properties,
                               FixedItmSelectionService fixedItmSelectionService,
                               GreeksCacheService greeksCacheService,
                               OiCacheService oiCacheService,
                               PremiumReferenceService premiumReferenceService,
                               PaperTradingService paperTradingService,
                               TrackedSelectionPersistenceService trackedSelectionPersistenceService) {
        this.niftySpotPriceService = niftySpotPriceService;
        this.scripMasterService = scripMasterService;
        this.niftyOptionSelector = niftyOptionSelector;
        this.angelOneAuthService = angelOneAuthService;
        this.angelOneMarketDataService = angelOneMarketDataService;
        this.properties = properties;
        this.fixedItmSelectionService = fixedItmSelectionService;
        this.greeksCacheService = greeksCacheService;
        this.oiCacheService = oiCacheService;
        this.premiumReferenceService = premiumReferenceService;
        this.paperTradingService = paperTradingService;
        this.trackedSelectionPersistenceService = trackedSelectionPersistenceService;
    }


    /**
     * When {@code trading.run-on-startup=true}, invokes {@link #startPipeline()} once
     * immediately at application boot — useful for testing outside the 9:15 AM–3:30 PM
     * IST schedule. No-op (default) otherwise.
     */
    @Override
    public void run(ApplicationArguments args) {
        if (OnStartup) {
            log.info("trading.run-on-startup=true; starting pipeline immediately for testing");
            startPipeline();
        }
    }

    /** Starts the NIFTY streaming pipeline every trading weekday at 9:15 AM IST (market open). On the
     * first pipeline start of the day, (re)computes ATM/FIXED ITM CE/PE from that morning's own spot
     * price and persists the selection via {@link TrackedSelectionPersistenceService}. On any later
     * (re)start the same day (e.g. after a crash/restart), restores and reuses that exact persisted
     * selection instead of re-deriving (possibly different, since spot has moved) strikes from the
     * current spot price — so strikes stay pinned across restarts within the same trading day, just as
     * they would have without the restart. Falls back to a fresh live-spot selection if nothing was
     * persisted yet, or if a persisted leg's token can no longer be resolved against the freshly loaded
     * Scrip Master (e.g. a now-missing contract). */
    @Scheduled(cron = "0 15 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void startPipeline() {
        try {
            double spot = niftySpotPriceService.getNiftySpotPrice().ltp();
            log.info("NIFTY spot price: {}", spot);

            List<OptionContract> allContracts = scripMasterService.getNiftyOptions();
            FixedItmSelectionService.Selection fixed = fixedItmSelectionService.select(
                    allContracts, spot, LocalDate.now(IST));
            List<OptionContract> expiryContracts = allContracts.stream()
                    .filter(c -> c.expiry().equals(fixed.expiry())).toList();
            log.info("Selected NIFTY expiry: {}", fixed.expiry());
            List<OptionContract> oiChainContracts = oiCacheService.getOrInitializeChain(
                    LocalDate.now(IST), expiryContracts, spot);
            trackedOiChainContracts = oiChainContracts;

            OptionContract atmCe;
            OptionContract atmPe;
            OptionContract fixedItmCe;
            OptionContract fixedItmPe;
            Instant selectionInstant;

            // Restoring (and pinning) today's already-persisted selection across a restart only applies
            // when periodic re-selection is disabled (atm-itm-reselect-minutes <= 0): that's the only
            // case where a restart should *not* just recompute from the current live spot like before.
            // When periodic re-selection is enabled, every (re)start keeps the original behavior of
            // always deriving fresh strikes from the live spot price.
            boolean pinningEnabled = properties.getAtmItmReselectMinutes() <= 0;
            ResolvedSelection resolved = pinningEnabled
                    ? trackedSelectionPersistenceService.restoreTodaysSelection()
                            .filter(sel -> sel.expiry().equals(fixed.expiry()))
                            .flatMap(sel -> resolvePersistedSelection(sel, expiryContracts))
                            .orElse(null)
                    : null;

            if (resolved != null) {
                atmCe = resolved.atmCe();
                atmPe = resolved.atmPe();
                fixedItmCe = resolved.fixedItmCe();
                fixedItmPe = resolved.fixedItmPe();
                selectionInstant = resolved.selectedAt();
                log.info("Restored today's already-persisted ATM/ITM selection (selected at {}); strikes stay pinned across this restart",
                        selectionInstant);
            } else {
                atmCe = niftyOptionSelector.selectAtmCe(spot, expiryContracts, properties.getStrikeStep());
                atmPe = niftyOptionSelector.selectAtmPe(spot, expiryContracts, properties.getStrikeStep());
                fixedItmCe = fixed.ce();
                fixedItmPe = fixed.pe();
                selectionInstant = Instant.now();
                if (pinningEnabled) {
                    trackedSelectionPersistenceService.persist(selectionInstant, fixed.expiry(), atmCe, atmPe, fixedItmCe, fixedItmPe);
                }
            }

            log.info("ATM CE selected: symbol={} token={} strike={} expiry={}",
                    atmCe.symbol(), atmCe.token(), atmCe.strike(), atmCe.expiry());
            log.info("ATM PE selected: symbol={} token={} strike={} expiry={}",
                    atmPe.symbol(), atmPe.token(), atmPe.strike(), atmPe.expiry());
            log.info("FIXED ITM CE: symbol={} token={} strike={} expiry={}",
                    fixedItmCe.symbol(), fixedItmCe.token(), fixedItmCe.strike(), fixedItmCe.expiry());
            log.info("FIXED ITM PE: symbol={} token={} strike={} expiry={}",
                    fixedItmPe.symbol(), fixedItmPe.token(), fixedItmPe.strike(), fixedItmPe.expiry());

            OptionContract niftyFut = scripMasterService.getNearestNiftyFuture();
            log.info("NIFTY FUT selected: symbol={} token={} expiry={}",
                    niftyFut.symbol(), niftyFut.token(), niftyFut.expiry());
            log.info("Fixed daily OI chain contains {} contracts; strike range is centered on startup spot {}",
                    oiChainContracts.size(), spot);

            String jwtToken = angelOneAuthService.getJwtToken();
            String feedToken = angelOneAuthService.getFeedToken();

            trackedExpiry = fixed.expiry();
            trackedExpiryContracts = expiryContracts;
            trackedContracts = Map.of(
                    "ATM CE", atmCe, "ATM PE", atmPe,
                    "FIXED ITM CE", fixedItmCe, "FIXED ITM PE", fixedItmPe);
            lastAtmItmSelectionAt = selectionInstant;
            premiumReferenceService.setExpectedStrikes(atmCe, atmPe, fixedItmCe, fixedItmPe);
            premiumReferenceService.resetRollingReferenceIfStaleFor(atmCe, atmPe, fixedItmCe, fixedItmPe);

            try {
                greeksCacheService.refresh(trackedExpiry, trackedContracts, currentTickTime());
            } catch (Exception ex) {
                log.warn("Failed to fetch Option Greeks; Delta will be unavailable for this session", ex);
            }
            try {
                oiCacheService.refresh(trackedContracts, trackedOiChainContracts, currentTickTime());
            } catch (Exception ex) {
                log.warn("Failed to fetch Open Interest; OI will be unavailable for this session", ex);
            }

            angelOneMarketDataService.start(jwtToken, feedToken, atmCe, atmPe, fixedItmCe, fixedItmPe, niftyFut);
            pipelineActive.set(true);
            log.info("SmartStream subscription initiated for NIFTY, ATM CE/PE, fixed ITM CE/PE and NIFTY FUT");
        } catch (Exception ex) {
            log.error("Failed to bootstrap NIFTY trading pipeline", ex);
        }
    }

    private record ResolvedSelection(Instant selectedAt, OptionContract atmCe, OptionContract atmPe,
                                      OptionContract fixedItmCe, OptionContract fixedItmPe) {
    }

    /** Resolves each leg of a {@link TrackedSelectionPersistenceService.PersistedSelection} to the
     * matching live {@link OptionContract} (by token) out of the freshly-loaded {@code expiryContracts}.
     * Returns empty if any leg's token can no longer be found, so the caller falls back to a fresh
     * live-spot selection instead of starting with an incomplete/stale one. */
    private Optional<ResolvedSelection> resolvePersistedSelection(TrackedSelectionPersistenceService.PersistedSelection selection,
                                                                    List<OptionContract> expiryContracts) {
        OptionContract atmCe = findByToken(expiryContracts, selection.atmCe().token());
        OptionContract atmPe = findByToken(expiryContracts, selection.atmPe().token());
        OptionContract fixedItmCe = findByToken(expiryContracts, selection.fixedItmCe().token());
        OptionContract fixedItmPe = findByToken(expiryContracts, selection.fixedItmPe().token());
        if (atmCe == null || atmPe == null || fixedItmCe == null || fixedItmPe == null) {
            log.warn("Persisted tracked selection references a contract no longer present in today's Scrip "
                    + "Master; falling back to a fresh live-spot selection instead");
            return Optional.empty();
        }
        return Optional.of(new ResolvedSelection(selection.selectedAt(), atmCe, atmPe, fixedItmCe, fixedItmPe));
    }

    private OptionContract findByToken(List<OptionContract> contracts, String token) {
        return contracts.stream().filter(c -> c.token().equals(token)).findFirst().orElse(null);
    }

    /** Resolves a single tick time to stamp all Greeks from one {@link GreeksCacheService#refresh} call
     * with, so every label refreshed together shares the exact same tick time instead of each drifting a
     * few milliseconds apart. Prefers the latest complete live {@link TickSnapshot}'s own tick time (so
     * the Greeks history row lines up with the matching {@code ticks}/{@code tick_snapshot} row); falls
     * back to the current wall-clock time (e.g. right at pipeline startup, before any tick has arrived
     * yet) when no complete snapshot exists. */
    private String currentTickTime() {
        TickSnapshot latest = TickPersistenceService.getLatestCompleteSnapshot();
        return latest != null
                ? latest.tickTime().toString()
                : LocalTime.now(IST).format(DateTimeFormatter.ofPattern("HH:mm:ss"));
    }

    /** Refreshes the cached Option Greeks/Delta every 30 seconds while the pipeline is active. */
    @Scheduled(fixedRate = 30_000)
    public void refreshGreeks() {
        if (!pipelineActive.get()) {
            return;
        }
        LocalDate expiry = trackedExpiry;
        Map<String, OptionContract> contracts = trackedContracts;
        if (expiry == null || contracts.isEmpty()) {
            return;
        }
        try {
            greeksCacheService.refresh(expiry, contracts, currentTickTime());
        } catch (Exception ex) {
            log.warn("Failed to refresh Option Greeks", ex);
        }
    }

    /** Refreshes the cached Open Interest (OI) every 30 seconds while the pipeline is active. */
    @Scheduled(fixedRate = 30_000)
    public void refreshOi() {
        if (!pipelineActive.get()) {
            return;
        }
        Map<String, OptionContract> contracts = trackedContracts;
        if (contracts.isEmpty()) {
            return;
        }
        try {
            oiCacheService.refresh(contracts, trackedOiChainContracts, currentTickTime());
        } catch (Exception ex) {
            log.warn("Failed to refresh Open Interest", ex);
        }
    }

    /**
     * Checked every minute; once {@code angelone.atm-itm-reselect-minutes} (default 30) has elapsed
     * since the last ATM/ITM selection, re-runs ATM CE/PE and FIXED ITM CE/PE selection against the
     * latest live spot price. Strikes are held fixed for the rest of the current window and only change
     * here, at the window boundary — never on every tick. If any leg's strike actually changed, the
     * SmartStream subscription is atomically swapped to the new tokens, Greeks are refreshed for the new
     * contracts, and the premium reference's rolling baseline is invalidated (via
     * {@link PremiumReferenceService#resetRollingReference()}) so a stale strike's captured premium (e.g.
     * ATM 23400) is never compared against a different, now-current strike's premium (e.g. ATM 23550).
     * <p>
     * While {@link PaperTradingService#hasOpenPosition()} is {@code true}, re-selection is deferred
     * entirely (even past an elapsed window) so the open trade's entry strike keeps streaming and its
     * anchored reference stays valid for its whole lifetime; {@link #onPaperTradeClosed} re-checks
     * immediately once that trade closes.
     */
    @Scheduled(fixedRate = 60_000)
    public void reselectAtmItmIfWindowElapsed() {
        if (!pipelineActive.get()) {
            return;
        }
        int reselectMinutes = properties.getAtmItmReselectMinutes();
        if (reselectMinutes <= 0) {
            // 0 (or negative) disables periodic ATM/ITM re-selection entirely: strikes picked at
            // pipeline startup are held for the rest of the day instead of rolling every N minutes.
            return;
        }
        Instant last = lastAtmItmSelectionAt;
        Duration window = Duration.ofMinutes(reselectMinutes);
        if (last == null || Duration.between(last, Instant.now()).compareTo(window) < 0) {
            return;
        }
        if (paperTradingService.hasOpenPosition()) {
            log.debug("30-min rolling window elapsed but a paper trade is currently open; deferring ATM/ITM re-selection until it closes");
            return;
        }

        List<OptionContract> expiryContracts = trackedExpiryContracts;
        LocalDate expiry = trackedExpiry;
        if (expiryContracts.isEmpty() || expiry == null) {
            return;
        }

        try {
            double spot = currentSpotForReselection();

            OptionContract newAtmCe = niftyOptionSelector.selectAtmCe(spot, expiryContracts, properties.getStrikeStep());
            OptionContract newAtmPe = niftyOptionSelector.selectAtmPe(spot, expiryContracts, properties.getStrikeStep());
            FixedItmSelectionService.Selection newItm = fixedItmSelectionService.select(expiryContracts, spot, LocalDate.now(IST));

            Map<String, OptionContract> previous = trackedContracts;
            boolean changed = !sameContract(previous.get("ATM CE"), newAtmCe)
                    || !sameContract(previous.get("ATM PE"), newAtmPe)
                    || !sameContract(previous.get("FIXED ITM CE"), newItm.ce())
                    || !sameContract(previous.get("FIXED ITM PE"), newItm.pe());

            if (changed) {
                log.info("30-min rolling window elapsed (spot={}); re-selecting ATM/ITM: ATM CE {}->{}, ATM PE {}->{}, FIXED ITM CE {}->{}, FIXED ITM PE {}->{}",
                        spot,
                        strikeOf(previous.get("ATM CE")), newAtmCe.strike(),
                        strikeOf(previous.get("ATM PE")), newAtmPe.strike(),
                        strikeOf(previous.get("FIXED ITM CE")), newItm.ce().strike(),
                        strikeOf(previous.get("FIXED ITM PE")), newItm.pe().strike());

                angelOneMarketDataService.updateSelection(newAtmCe, newAtmPe, newItm.ce(), newItm.pe());
                trackedContracts = Map.of(
                        "ATM CE", newAtmCe, "ATM PE", newAtmPe,
                        "FIXED ITM CE", newItm.ce(), "FIXED ITM PE", newItm.pe());
                try {
                    greeksCacheService.refresh(expiry, trackedContracts, currentTickTime());
                } catch (Exception ex) {
                    log.warn("Failed to refresh Option Greeks after rolling ATM/ITM re-selection", ex);
                }
                try {
                    oiCacheService.refresh(trackedContracts, trackedOiChainContracts, currentTickTime());
                } catch (Exception ex) {
                    log.warn("Failed to refresh Open Interest after rolling ATM/ITM re-selection", ex);
                }
                premiumReferenceService.setExpectedStrikes(newAtmCe, newAtmPe, newItm.ce(), newItm.pe());
                premiumReferenceService.resetRollingReference();
                // Persist this new selection as today's current pin, so a same-day restart before the
                // *next* rolling window restores these (newer) strikes instead of the original 9:15 ones.
                trackedSelectionPersistenceService.persist(Instant.now(), expiry, newAtmCe, newAtmPe, newItm.ce(), newItm.pe());
            } else {
                log.debug("30-min rolling window elapsed (spot={}); ATM/ITM strikes unchanged", spot);
            }
        } catch (Exception ex) {
            log.error("Failed rolling ATM/ITM re-selection; keeping previously selected strikes", ex);
        } finally {
            lastAtmItmSelectionAt = Instant.now();
        }
    }

    /** Fired the instant {@code PaperTradingService} closes a paper trade. Immediately re-checks whether
     * the 30-minute ATM/ITM window had already elapsed but was deferred while that trade was open, so
     * re-selection happens right away instead of waiting up to a minute for the next scheduled tick. */
    @EventListener
    public void onPaperTradeClosed(PaperTradeClosedEvent event) {
        log.info("Paper trade id={} ({}) closed at {}; re-checking deferred ATM/ITM re-selection",
                event.orderId(), event.direction(), event.exitTime());
        reselectAtmItmIfWindowElapsed();
    }

    /** Prefers the latest live tick's NIFTY price (no extra REST call); falls back to the Market Quote
     * REST API only if no complete tick snapshot has arrived yet. */
    private double currentSpotForReselection() {
        TickSnapshot latest = TickPersistenceService.getLatestCompleteSnapshot();
        if (latest != null && latest.nifty() != null) {
            return latest.nifty();
        }
        return niftySpotPriceService.getNiftySpotPrice().ltp();
    }

    private boolean sameContract(OptionContract a, OptionContract b) {
        if (a == null || b == null) {
            return a == b;
        }
        return a.token().equals(b.token());
    }

    private Object strikeOf(OptionContract contract) {
        return contract != null ? contract.strike() : null;
    }

    /** Stops the NIFTY streaming pipeline every trading weekday at 3:30 PM IST (market close). */
    @Scheduled(cron = "0 30 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void stopPipeline() {
        try {
            pipelineActive.set(false);
            angelOneMarketDataService.stop();
            log.info("SmartStream subscription stopped for market close");
        } catch (Exception ex) {
            log.error("Failed to stop NIFTY trading pipeline", ex);
        }
    }
}

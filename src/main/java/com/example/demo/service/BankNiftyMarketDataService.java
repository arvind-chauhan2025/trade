package com.example.demo.service;

import com.example.demo.config.AngelOneProperties;
import com.example.demo.config.BankNiftyProperties;
import com.example.demo.dto.OptionContract;
import com.example.demo.dto.TickRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class BankNiftyMarketDataService {

    private static final Logger log = LoggerFactory.getLogger(BankNiftyMarketDataService.class);
    private static final URI SMART_STREAM_URI = URI.create("wss://smartapisocket.angelone.in/smart-stream");
    private static final int NSE_CM = 1;
    private static final int NSE_FO = 2;
    private static final int MODE_LTP = 1;
    private static final int LTP_PACKET_LENGTH = 51;
    private static final DateTimeFormatter TICK_TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.of("Asia/Kolkata"));

    private final AngelOneProperties angelOneProperties;
    private final BankNiftyProperties bankNiftyProperties;
    private final BankNiftyTickStore tickStore;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicBoolean reconnectPending = new AtomicBoolean();
    private volatile ScheduledExecutorService reconnectExecutor;
    private volatile ScheduledFuture<?> heartbeatTask;
    private volatile WebSocket webSocket;
    private volatile boolean stopped = true;
    private volatile long generation;
    private volatile String jwtToken;
    private volatile String feedToken;
    private volatile Map<String, String> tokensByLabel = Map.of();
    private volatile Map<String, OptionContract> contractsByLabel = Map.of();

    public BankNiftyMarketDataService(AngelOneProperties angelOneProperties,
                                      BankNiftyProperties bankNiftyProperties,
                                      BankNiftyTickStore tickStore) {
        this.angelOneProperties = angelOneProperties;
        this.bankNiftyProperties = bankNiftyProperties;
        this.tickStore = tickStore;
    }

    public synchronized void start(String jwtToken, String feedToken,
                                   OptionContract fixedItmCe, OptionContract fixedItmPe) {
        stop();
        long sessionGeneration = ++generation;
        this.jwtToken = jwtToken;
        this.feedToken = feedToken;
        this.tokensByLabel = Map.of(
                "BANKNIFTY FIXED ITM CE", fixedItmCe.token(),
                "BANKNIFTY FIXED ITM PE", fixedItmPe.token());
        this.contractsByLabel = Map.of(
                "BANKNIFTY FIXED ITM CE", fixedItmCe,
                "BANKNIFTY FIXED ITM PE", fixedItmPe);
        this.stopped = false;
        this.reconnectPending.set(false);
        this.reconnectExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "banknifty-smartstream-reconnect");
            thread.setDaemon(true);
            return thread;
        });
        tickStore.beginSession();
        connect(sessionGeneration);
    }

    public synchronized void stop() {
        stopped = true;
        generation++;
        if (reconnectExecutor != null) {
            reconnectExecutor.shutdownNow();
            reconnectExecutor = null;
        }
        if (heartbeatTask != null) {
            heartbeatTask.cancel(false);
            heartbeatTask = null;
        }
        WebSocket current = webSocket;
        webSocket = null;
        if (current != null) {
            current.sendClose(WebSocket.NORMAL_CLOSURE, "client shutdown");
        }
        tickStore.endSession();
    }

    private void connect(long sessionGeneration) {
        if (stopped || sessionGeneration != generation) {
            return;
        }
        HttpClient.newHttpClient().newWebSocketBuilder()
                .header("Authorization", "Bearer " + jwtToken)
                .header("x-api-key", angelOneProperties.getApiKey())
                .header("x-client-code", angelOneProperties.getClientCode())
                .header("x-feed-token", feedToken)
                .connectTimeout(Duration.ofSeconds(15))
                .buildAsync(SMART_STREAM_URI, new TickListener(sessionGeneration))
                .whenComplete((socket, error) -> {
                    if (stopped || sessionGeneration != generation) {
                        if (socket != null) {
                            socket.sendClose(WebSocket.NORMAL_CLOSURE, "stale session");
                        }
                        return;
                    }
                    if (error != null) {
                        log.error("BANKNIFTY SmartStream connection failed", error);
                        scheduleReconnect(sessionGeneration);
                        return;
                    }
                    webSocket = socket;
                    subscribe(socket);
                    ScheduledExecutorService executor = reconnectExecutor;
                    if (executor != null && !executor.isShutdown()) {
                        if (heartbeatTask != null) {
                            heartbeatTask.cancel(false);
                        }
                        heartbeatTask = executor.scheduleAtFixedRate(() -> {
                            if (stopped || sessionGeneration != generation) {
                                return;
                            }
                            try {
                                socket.sendText("ping", true);
                            } catch (Exception ex) {
                                log.warn("Failed to send BANKNIFTY SmartStream heartbeat", ex);
                            }
                        }, 20, 20, TimeUnit.SECONDS);
                    }
                });
    }

    private void subscribe(WebSocket socket) {
        try {
            Map<String, Object> request = Map.of(
                    "correlationID", "banknifty-fixed-itm-stream",
                    "action", 1,
                    "params", Map.of(
                            "mode", MODE_LTP,
                            "tokenList", List.of(
                                    Map.of("exchangeType", NSE_CM,
                                            "tokens", List.of(bankNiftyProperties.getToken())),
                                    Map.of("exchangeType", NSE_FO,
                                            "tokens", tokensByLabel.values().stream().distinct().sorted().toList())
                            )
                    )
            );
            socket.sendText(objectMapper.writeValueAsString(request), true);
            log.info("Subscribed separate BANKNIFTY stream for spot and fixed ITM CE/PE");
        } catch (Exception ex) {
            log.error("Failed to send BANKNIFTY SmartStream subscription", ex);
        }
    }

    private void scheduleReconnect(long sessionGeneration) {
        if (stopped || sessionGeneration != generation || !reconnectPending.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService executor = reconnectExecutor;
        if (executor == null || executor.isShutdown()) {
            reconnectPending.set(false);
            return;
        }
        executor.schedule(() -> {
            reconnectPending.set(false);
            connect(sessionGeneration);
        }, 5, TimeUnit.SECONDS);
    }

    private class TickListener implements WebSocket.Listener {

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final long sessionGeneration;

        private TickListener(long sessionGeneration) {
            this.sessionGeneration = sessionGeneration;
        }

        @Override
        public void onOpen(WebSocket socket) {
            log.info("BANKNIFTY SmartStream connected");
            socket.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
            if (stopped || sessionGeneration != generation) {
                socket.request(1);
                return null;
            }
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            buffer.writeBytes(chunk);
            socket.request(1);
            if (last) {
                byte[] packet = buffer.toByteArray();
                buffer.reset();
                try {
                    processTick(packet);
                } catch (Exception ex) {
                    log.warn("Failed to decode BANKNIFTY SmartStream tick packet", ex);
                }
            }
            return null;
        }

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            log.debug("BANKNIFTY SmartStream text message: {}", data);
            socket.request(1);
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            log.error("BANKNIFTY SmartStream error", error);
            scheduleReconnect(sessionGeneration);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
            log.warn("BANKNIFTY SmartStream closed: status={} reason={}", statusCode, reason);
            if (sessionGeneration != generation) {
                return null;
            }
            if (heartbeatTask != null) {
                heartbeatTask.cancel(false);
                heartbeatTask = null;
            }
            scheduleReconnect(sessionGeneration);
            return null;
        }
    }

    private void processTick(byte[] packet) {
        if (packet.length < LTP_PACKET_LENGTH) {
            log.warn("Ignoring undersized BANKNIFTY SmartStream packet of length {}", packet.length);
            return;
        }
        ByteBuffer buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        int mode = buffer.get(0) & 0xFF;
        int exchangeType = buffer.get(1) & 0xFF;
        if (mode != MODE_LTP) {
            return;
        }
        byte[] tokenBytes = new byte[25];
        buffer.get(2, tokenBytes);
        String token = new String(tokenBytes, StandardCharsets.US_ASCII).trim().replace("\u0000", "");
        long exchangeTimestampMillis = buffer.getLong(35);
        String tickTime = exchangeTimestampMillis > 0
                ? TICK_TIME_FORMAT.format(Instant.ofEpochMilli(exchangeTimestampMillis))
                : "n/a";
        if ("n/a".equals(tickTime)) {
            return;
        }
        double price = buffer.getLong(43) / 100.0;

        if (exchangeType == NSE_CM && token.equals(bankNiftyProperties.getToken())) {
            tickStore.offer(new TickRecord("BANKNIFTY", token, price, 0,
                    exchangeTimestampMillis, tickTime));
            return;
        }
        if (exchangeType != NSE_FO) {
            return;
        }
        tokensByLabel.forEach((label, selectedToken) -> {
            if (token.equals(selectedToken)) {
                OptionContract contract = contractsByLabel.get(label);
                tickStore.offer(new TickRecord(label, token, price, contract.strike(),
                        exchangeTimestampMillis, tickTime));
            }
        });
    }
}

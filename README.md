# NIFTY Live Options Trading Analytics Backend — Step 1

A Spring Boot backend that connects to **Angel One SmartAPI** and streams
NIFTY spot, and rolling ATM CE/PE + ITM CE/PE pairs over SmartStream.
All option tokens, strikes and expiries are discovered from the Scrip Master.

## Rolling ATM CE/PE and ITM CE/PE (30-minute window)

The original CE-only walkthrough below describes the foundation; the current
pipeline subscribes to all four option roles plus NIFTY spot.

- At market open (9:15 AM IST) and again every `angelone.atm-itm-reselect-minutes`
  (default 30) minutes thereafter, round the current live spot to
  `round(spot / strikeStep) * strikeStep`.
- ITM CE strike = rounded ATM minus `itmDepth * strikeStep`.
- ITM PE strike = rounded ATM plus `itmDepth * strikeStep`.
- Example: spot 25412.30, step 50, depth 1: ATM 25400,
  ITM CE 25350 and ITM PE 25450. These are illustrative,
  not hard-coded selections. Exact ITM strikes must exist in the master.
- Both ATM CE/PE (`NiftyOptionSelector`) and ITM CE/PE (`FixedItmSelectionService`)
  are recomputed fresh from the live spot every window — **never** pinned across
  restarts or across days. Each trading day therefore starts from that morning's
  own spot, and strikes are held fixed for the rest of each 30-minute window,
  only changing at the window boundary (`TradingApplication
  .reselectAtmItmIfWindowElapsed()`), not on every tick.
- When a window's re-selection changes any leg's strike, the SmartStream
  subscription is atomically swapped to the new token(s)
  (`AngelOneMarketDataService.updateSelection`), Greeks are refreshed for the
  new contracts, and `PremiumReferenceService`'s 30-minute rolling reference is
  invalidated so a stale strike's captured premium (e.g. ATM 23400) is never
  compared against a different, now-current strike's premium (e.g. ATM 23550);
  `PremiumReferenceService` also records the strike each reference was captured
  at and suppresses `xExpected30m`/`xDivergence30m` output if it ever mismatches
  the current tick's strike.
- Expiry is the nearest listed non-expired NIFTY expiry (including monthly-expiry
  weeks). Dates use Asia/Kolkata. There is **no automatic in-process expiry
  rollover** mid-day beyond the next re-selection window naturally picking up
  the next expiry once the current one has passed.

Configuration:

```properties
angelone.strike-step=50
angelone.itm-depth=${ANGELONE_ITM_DEPTH:1}
angelone.atm-itm-reselect-minutes=${ANGELONE_ATM_ITM_RESELECT_MINUTES:30}
```

Depth 2 means 100 points on either side of the rounded ATM with step 50.

Startup and rolling-reselection logs show each symbol, token, strike and expiry
(and, on a re-selection, the old→new strike for every leg that changed). Tick
labels are `NIFTY`, `ATM CE`, `ATM PE`, `FIXED ITM CE`, and `FIXED ITM PE`, each
followed by price and exchange time. Offline selection tests are available with:

```powershell
.\gradlew.bat test --tests "com.example.demo.service.FixedItmSelectionServiceTest"
```

## Separate Bank Nifty fixed-ITM divergence

Bank Nifty is an independent pipeline that runs alongside Nifty. Its market
data, contract selection, Greeks cache, day reference, cumulative interval
state, database tables, and WebSocket endpoint are separate. It does not add
Bank Nifty fields to Nifty's `TickSnapshot`, `enriched_snapshot`, or
`/ws/tick-snapshot`.

### Startup and fixed-ITM selection

`BankNiftyTradingApplication` starts the pipeline at 9:15 AM IST on weekdays.
For testing, setting the existing `trading.run-on-startup=true` starts both
pipelines at application startup (provided Bank Nifty is enabled).

At startup the Bank Nifty pipeline:

1. Requests Bank Nifty's live spot quote from Angel One.
2. Gets BANKNIFTY index-option contracts from the Scrip Master.
3. Restores today's CE/PE tokens and strikes from `banknifty_fixed_itm_selection`
   if those contracts still exist and their expiry is still current. Otherwise,
   it calculates a new pair and stores it.
4. Fetches Greeks for the selected contracts and starts its own Angel One
   SmartStream WebSocket connection, subscribing to Bank Nifty spot plus only
   the selected fixed-ITM CE and PE.

The ITM anchor is `round(spot / banknifty.strike-step) *
banknifty.strike-step`. The CE is `itm-depth` steps below the anchor and the PE
is the same number of steps above it. For example, with step 100, depth 2, and
an anchor of 50,100, the selected strikes are CE 49,900 and PE 50,300. Exact
strikes must be present in the Scrip Master. The selected pair remains pinned
for the day; unlike Nifty's rolling ATM/ITM selection, Bank Nifty does not
reselect on a timer. The selection is persisted so a same-day app restart can
reuse it rather than selecting new strikes from the moved spot.

The main settings are independent of Nifty:

| Property | Default | Purpose |
|---|---:|---|
| `banknifty.enabled` (`BANKNIFTY_ENABLED`) | `true` | Enable or disable the Bank Nifty pipeline without stopping Nifty. |
| `banknifty.token` (`BANKNIFTY_TOKEN`) | `26009` | Bank Nifty spot token for SmartStream. |
| `banknifty.quote-token` (`BANKNIFTY_QUOTE_TOKEN`) | `99926009` | Bank Nifty spot token for Angel One's NSE quote request. |
| `banknifty.strike-step` (`BANKNIFTY_STRIKE_STEP`) | `100` | Strike interval used to calculate the rounded anchor. |
| `banknifty.itm-depth` (`BANKNIFTY_ITM_DEPTH`) | `2` | Number of strike intervals away from the anchor for each ITM leg. |

Equivalent properties-file configuration:

```properties
banknifty.enabled=true
banknifty.token=26009
banknifty.quote-token=99926009
banknifty.strike-step=100
banknifty.itm-depth=2
```

### Divergence calculations

The broadcast worker runs every five seconds while the Bank Nifty stream is
active. It reads the latest complete Bank Nifty aggregate in memory: a spot
price and both fixed-ITM leg prices/strikes. It does not store individual
SmartStream ticks in these divergence tables. On app startup the aggregate
starts empty and is populated again from live ticks; the historical
`banknifty_divergence_snapshot` rows are not used as a substitute for a fresh
live aggregate.

The first complete aggregate with an exchange tick time at or after 9:15 AM
becomes that day's fixed reference. For each leg the reference records its
premium, strike, spot, reference time, and the Greeks available for that
strike. There is no 30-minute reference for Bank Nifty.

For each fixed-ITM leg, the reference-based values use the same
Delta/Gamma/Theta Taylor estimate as Nifty:

```text
spotChange   = current Bank Nifty spot - reference Bank Nifty spot
elapsedDays  = time since reference / 86,400,000 milliseconds
expected     = reference premium
               + (reference delta * spotChange)
               + (0.5 * reference gamma * spotChange^2)
               + (reference theta * elapsedDays)
divergence   = current premium - expected
```

Expected premium and divergence are `null` until that day's reference and all
required reference Greeks are available, or if the live leg's strike does not
match the reference strike. The fixed reference does not move during the day.

The separate interval-cumulative value is calculated per fixed-ITM leg from
the previous saved premium/spot/time and the currently cached Greeks:

```text
interval residual = (current premium - previous premium)
                    - expected premium change for that interval
cumulative divergence = previous cumulative divergence + interval residual
```

The expected interval premium change uses live delta, gamma, and theta with the
same Taylor terms shown above, but applied to the interval's spot change and
elapsed time. The interval baseline and cumulative value are saved per leg.
When the selected strike changes, that leg's baseline is resynchronized to the
new strike and its cumulative total is retained; an interval is skipped rather
than calculated if the matching live Greek is unavailable. Repeated polling of
an unchanged exchange snapshot does not add the same interval residual again.

### Persistence, restart, and broadcast

Bank Nifty creates and uses only these dedicated tables:

| Table | What it stores |
|---|---|
| `banknifty_fixed_itm_selection` | The day's selected expiry, CE/PE tokens and strikes, and selection time. |
| `banknifty_option_greeks` | BANKNIFTY CE/PE Greeks refresh history. |
| `banknifty_divergence_reference` | The day's fixed reference spot, time, leg premiums/strikes, and reference Greeks. |
| `banknifty_interval_divergence_state` | The latest interval baseline and cumulative divergence for each leg; upserted as it changes so processing can resume after restart. |
| `banknifty_divergence_snapshot` | Append-only broadcast history, with tick time, capture time, spot, leg prices/strikes, day-reference expected/divergence values, and interval-cumulative totals. |

On a same-day restart, the service restores the pinned option selection, fixed
reference, and interval state from those tables. It then waits for a new
complete live aggregate before broadcasting fresh values. Each five-second
broadcast cycle with a complete live aggregate appends a row to
`banknifty_divergence_snapshot`, even if the latest live values have not
changed. This history is a record of broadcast cycles, not a raw tick archive.

Clients connect to:

```text
ws://localhost:8282/ws/banknifty-divergence
```

The JSON payload contains `tickDate`, `tickTime`, `capturedAt`, `referenceTime`,
`bankNifty`, and separate fixed-ITM CE/PE premium, strike, expected, divergence,
and cumulative-divergence values. The websocket is independent of
`ws://localhost:8282/ws/tick-snapshot`.

Persisted broadcast snapshots can also be fetched over HTTP:

```text
GET http://localhost:8282/api/banknifty/snapshots
GET http://localhost:8282/api/banknifty/snapshots?days=5
GET http://localhost:8282/api/banknifty/snapshots?start=2026-12-24T09:15:00&end=2026-12-24T15:30:00
```

The endpoint returns today's snapshots by default, accepts a calendar-day
window with `days`, or an inclusive ISO date-time range with both `start` and
`end`. Range bounds take precedence over `days`; supplying only one bound or a
start later than end returns HTTP 400. Results are ordered by tick date/time
and include the capture time and all values stored for each broadcast cycle.

---

## Table of contents

- [Architecture overview](#architecture-overview)
- [Separate Bank Nifty fixed-ITM divergence](#separate-bank-nifty-fixed-itm-divergence)
- [How ATM is retrieved (end-to-end)](#how-atm-is-retrieved-end-to-end)
- [Project structure](#project-structure)
- [Configuration](#configuration)
- [Running the app](#running-the-app)
- [Testing](#testing)
- [SmartStream protocol notes](#smartstream-protocol-notes)
- [Known limitations / Step 1 scope](#known-limitations--step-1-scope)

---

## Architecture overview

```
                    ┌────────────────────────────┐
                    │   TradingApplication        │  (ApplicationRunner —
                    │   (orchestrator)             │   runs once at startup)
                    └───────────┬────────────────┘
                                │
        ┌───────────────────────┼───────────────────────┬─────────────────────┐
        ▼                       ▼                       ▼                     ▼
┌───────────────┐   ┌───────────────────┐   ┌──────────────────────┐  ┌──────────────────────┐
│ NiftySpotPrice │   │ ScripMasterService │   │ NiftyOptionSelector  │  │ AngelOneAuthService   │
│ Service        │   │                    │   │                      │  │                       │
│ (REST quote)   │   │ (download + parse  │   │ (ATM strike +        │  │ (login, JWT + feed    │
│                │   │  Scrip Master,     │   │  nearest CE match)   │  │  token, TOTP)         │
│                │   │  nearest expiry)   │   │                      │  │                       │
└───────┬────────┘   └─────────┬──────────┘   └──────────┬───────────┘  └───────────┬───────────┘
        │                      │                          │                          │
        └──────────────────────┴──────────────────────────┴──────────────────────────┘
                                             │
                                             ▼
                              ┌───────────────────────────────┐
                              │  AngelOneMarketDataService      │
                              │  (SmartStream WebSocket client:  │
                              │   subscribe + decode LTP ticks)  │
                              └───────────────────────────────┘
                                             │
                                             ▼
                          Console logs:  NIFTY = 23347.65
                                         ATM CE = 118.35
```

---

## How ATM is retrieved (end-to-end)

This is the core logic of Step 1. On every application startup,
`TradingApplication` (an `ApplicationRunner`) executes the following pipeline:

### 1. Get the current NIFTY spot price
`NiftySpotPriceService` calls Angel One's **Market Quote REST API**
(`POST /rest/secure/angelbroking/market/v1/quote/`) for the NSE index token
`99926000` (configured as `angelone.niftyQuoteToken`, defaults hard-coded in
`AngelOneProperties`) and returns the last traded price (LTP), e.g. `23348.15`.

### 2. Download & parse the Angel One Scrip Master
`ScripMasterService` downloads the full instrument dump from:
```
https://margincalculator.angelone.in/OpenAPI_File/files/OpenAPIScripMaster.json
```
(configurable via `angelone.scrip-master-url`). This is a large JSON array
containing **every tradable instrument** across all exchanges/segments.

The service filters this list down to NIFTY index options only, keeping a
row only if **all** of the following match:

| Field              | Required value | Meaning                                   |
|--------------------|-----------------|--------------------------------------------|
| `exch_seg`         | `NFO`           | NSE Futures & Options segment              |
| `instrumenttype`   | `OPTIDX`        | Index option (not stock option/future)     |
| `name`             | `NIFTY`         | The underlying is NIFTY 50                 |

For every matching row, it also:
- **Parses the expiry** (`expiry` field, format `ddMMMyyyy`, e.g. `30SEP2026`)
  into a `LocalDate` (case-insensitive month parsing, e.g. `SEP`/`Sep` both work).
- **Converts the strike price**: Angel One stores strikes **multiplied by
  100** in the Scrip Master (e.g. `2500000` really means strike `25000.00`),
  so the service divides by `100.0`.
- **Derives the option type** (`CE` or `PE`) from the trading symbol suffix
  (e.g. `NIFTY30SEP2625000CE` → `CE`).
- Builds an `OptionContract` record with: `token`, `symbol`, `name`,
  `exchSeg`, `instrumentType`, `expiry`, `strike`, `optionType`, `lotSize`.

The parsed list is **cached in memory for 1 hour** (`CACHE_TTL_MILLIS`) to
avoid re-downloading the (multi-MB) file on every request.

### 3. Find the nearest expiry
From all parsed NIFTY option contracts, `ScripMasterService
.getNiftyOptionsForNearestExpiry()`:
- Filters out any expiry **before today** (already expired contracts).
- Picks the **minimum (soonest) remaining expiry date** — this is always the
  current weekly/monthly expiry, whichever comes first chronologically.
- Returns only the contracts (`CE` + `PE`, all strikes) belonging to that
  single nearest expiry date, wrapped in a `NiftyExpiryContracts(expiry,
  contracts)` record.

### 4. Calculate the ATM strike
`NiftyOptionSelector.selectAtmCe(spotPrice, contracts, strikeStep)` computes:

```
atmStrike = round(spotPrice / strikeStep) * strikeStep
```

With the default `strikeStep = 50` (configurable via
`angelone.strike-step`), a spot price of `23348.15` rounds to the nearest
50-point strike: `23350`.

### 5. Find the matching ATM CE contract
From the nearest-expiry contract list, the selector:
- Filters to **CE (Call) contracts only**.
- Picks the contract whose `strike` has the **smallest absolute difference**
  from the computed `atmStrike` (handles cases where the exact strike isn't
  listed, by picking the closest available one).
- Throws `IllegalStateException` if no CE contract is found at all (should
  not normally happen given a valid expiry).

The result is a fully-populated `OptionContract` — **no token, symbol,
strike, or expiry is ever hard-coded**; everything is derived live from the
Scrip Master + live spot price on every run.

### 6. Authenticate with Angel One
`AngelOneAuthService`:
- Generates a fresh **TOTP** code from the Base32 secret
  (`angelone.totp-secret`) using a self-contained RFC 6238 implementation
  (`TotpGenerator`) — no external TOTP library dependency.
- Calls `POST /rest/auth/angelbroking/user/v1/loginByPassword` with
  `clientcode`, `password` (trading PIN), and `totp`.
- Caches the returned **JWT token** and **feed token** in memory, refreshing
  automatically after 5 hours (`TOKEN_TTL_MILLIS`).

### 7. Connect to SmartStream and subscribe
`AngelOneMarketDataService.start(jwtToken, feedToken, atmCe)`:
- Opens a WebSocket connection to
  `wss://smartapisocket.angelone.in/smart-stream`, authenticated via headers
  (`Authorization: Bearer <jwt>`, `x-api-key`, `x-client-code`,
  `x-feed-token`).
- Sends a JSON subscription request in **LTP mode** for two instruments:
  - `NSE_CM` (exchange type `1`), token `26000` → NIFTY 50 index.
  - `NSE_FO` (exchange type `2`), token = the dynamically discovered ATM CE
    token.
- Sends a periodic heartbeat/ping every 20 seconds to keep the connection
  alive.

### 8. Decode and log live ticks
Incoming binary WebSocket frames are buffered and decoded per Angel One's
documented SmartStream LTP packet layout:

| Byte offset | Field              |
|-------------|---------------------|
| 0           | Subscription mode   |
| 1           | Exchange type       |
| 2–26        | Token (25 bytes)    |
| 43–50       | Last traded price (`long`, paise, little-endian) |

The price is converted from paise to rupees:
```
price = lastTradedPrice / 100.0
```

Matching ticks are logged as:
```
NIFTY = 23348.15
ATM CE = 118.35
```

---

## Project structure

```
src/main/java/com/example/demo/
├── DemoApplication.java                Spring Boot entry point
├── TradingApplication.java             Orchestrates the full Step 1 pipeline on startup
├── config/
│   └── AngelOneProperties.java         All Angel One / trading configuration (typed)
├── controller/
│   ├── NiftyPriceController.java       GET /api/nifty/spot (REST quote, independent of the streaming pipeline)
│   └── GlobalExceptionHandler.java     Surfaces service errors as JSON instead of generic 500 pages
├── dto/
│   ├── NiftySpotPrice.java             REST quote response record
│   └── OptionContract.java             Parsed option contract record (token, symbol, expiry, strike, type, lot size)
├── service/
│   ├── AngelOneAuthService.java        Login, TOTP, JWT + feed token caching
│   ├── NiftySpotPriceService.java      NIFTY spot price via Market Quote REST API
│   ├── ScripMasterService.java         Downloads/parses/filters/caches the Scrip Master; resolves nearest expiry
│   ├── NiftyOptionSelector.java        ATM strike calculation + nearest CE contract selection
│   └── AngelOneMarketDataService.java  SmartStream WebSocket client (connect, subscribe, decode ticks)
└── util/
    └── TotpGenerator.java              Self-contained RFC 6238 TOTP generator (Base32 secret → 6-digit code)
```

---

## Configuration

All settings live in `src/main/resources/application.properties`. Secrets
default to environment variables (fill in real values via env vars, **do not
commit real secrets to source control**):

```properties
spring.application.name=nifty-trading
server.port=8282

# Angel One SmartAPI credentials
angelone.api-key=${ANGELONE_API_KEY:}
angelone.client-code=${ANGELONE_CLIENT_CODE:}
angelone.password=${ANGELONE_PASSWORD:}          # trading PIN, not your web login password
angelone.totp-secret=${ANGELONE_TOTP_SECRET:}    # Base32 secret from SmartAPI profile setup
angelone.local-ip=${ANGELONE_LOCAL_IP:127.0.0.1}
angelone.public-ip=${ANGELONE_PUBLIC_IP:127.0.0.1}
angelone.mac-address=${ANGELONE_MAC_ADDRESS:00:00:00:00:00:00}

# Instrument / ATM configuration
angelone.scrip-master-url=https://margincalculator.angelone.in/OpenAPI_File/files/OpenAPIScripMaster.json
angelone.nifty-token=26000     # NSE_CM token for NIFTY 50 index (SmartStream subscription)
angelone.strike-step=50        # Strike interval used to round spot price to the nearest ATM strike
```

> Note: `angelone.nifty-quote-token` (defaults to `99926000`) is used
> internally by `NiftySpotPriceService` for the REST Market Quote API — this
> is a separate token space from the SmartStream `nifty-token` (`26000`)
> used for WebSocket subscriptions.

### Getting your Angel One credentials
1. Create an app on the [SmartAPI developer portal](https://smartapi.angelbroking.com/) to get your `api-key`.
2. Your `client-code` is your Angel One login ID (e.g. `A123456`).
3. `password` is your **trading PIN** (numeric), not your website password.
4. `totp-secret` is the Base32 secret shown when you set up TOTP/2FA for the
   SmartAPI (usually a QR code you scan into Google Authenticator — the
   underlying Base32 string is what you need here).

---

## Running the app

```powershell
cd demo
./gradlew.bat bootRun
```

On startup, watch the console for (in order):
1. `Downloading Angel One Scrip Master from ...`
2. `Nearest NIFTY expiry resolved: <date> with <N> contracts`
3. `NIFTY spot price: <value>`
4. `ATM CE selected: symbol=... token=... strike=... expiry=...`
5. `SmartStream WebSocket connected`
6. Continuous live ticks:
   ```
   NIFTY = 23348.55
   ATM CE = 118.85
   ```

Ticks only update meaningfully during **NSE market hours** (9:15 AM – 3:30 PM
IST, Monday–Friday).

---

## Testing

### 1. Full pipeline (console logs)
Run `./gradlew.bat bootRun` and watch the console as described above. Any
failure at any stage (auth, scrip master download, spot price, ATM
selection, WebSocket) is logged with a full stack trace and a clear message.

### 2. REST endpoint in isolation
While the app is running, in a separate terminal:
```powershell
curl.exe -s http://localhost:8282/api/nifty/spot
```
This exercises only `AngelOneAuthService` + `NiftySpotPriceService`,
independent of the Scrip Master / WebSocket pipeline — useful for isolating
login/auth issues.

### 3. Negative test (bad credentials)
Temporarily set an invalid `angelone.totp-secret` or `angelone.password`,
restart, and confirm you get a clear `Angel One login failed: ...` error
instead of a silent hang.

### 4. Sanity-check ATM math
Compare the logged spot price against the logged `ATM CE selected:
strike=...` — the strike should always be the nearest multiple of
`angelone.strike-step` (default 50) to the spot. E.g. spot `23348` → strike
`23350`.

### 5. Stop the app
`Ctrl+C` in the terminal, or:
```powershell
Get-Process -Name java | Stop-Process -Force
```

---

## SmartStream protocol notes

The official `smartapi-java` SDK could not be resolved from Maven Central or
JitPack in this environment (both dependency coordinates failed to
resolve). Instead, `AngelOneMarketDataService` implements the **publicly
documented SmartStream v2 binary tick protocol** directly using the JDK's
built-in `java.net.http.WebSocket` client — no extra runtime dependency
required. If you have access to the official SDK artifact in your build
environment, you can swap out the WebSocket connection/decoding logic in
`AngelOneMarketDataService` for the SDK's ticker class without touching the
rest of the pipeline (`ScripMasterService`, `NiftyOptionSelector`,
`AngelOneAuthService` remain unchanged).

---

## Known limitations / Step 1 scope

As per the Step 1 requirements, the following are **intentionally not
implemented** yet:
- Order placement
- Option Greeks
- Support/resistance analytics
- Angular frontend
- MongoDB persistence

These will be addressed in subsequent steps.

ws://localhost:8282/ws/tick-snapshot
curl -X POST http://localhost:8282/api/premium-reference/rolling/refresh

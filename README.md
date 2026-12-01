# BTC Alerts — Lock-Screen Trading Desk & Multi-Exchange Alarm App

A native Android trading alarm app built with **Kotlin**, **Jetpack Compose (Material 3)**, **Room**, and **OkHttp**.  
Designed like an incoming phone call over your lock screen so you never miss a key entry, Dynamic VWAP touch, multi-timeframe candle confirmation, or exchange Stop Loss / Take Profit — even in Deep Doze or with the screen locked.

---

## Core Markets

| Symbol | Feed Source | Candles & VWAP Source | TradingView Link |
| :--- | :--- | :--- | :--- |
| **`BTCUSD.P`** (`BTCUSD`) | Bybit V5 Inverse Perpetual WebSocket (`wss://stream.bybit.com/v5/public/inverse`) | Bybit Inverse Klines | `BYBIT:BTCUSD` |
| **`XAUUSD`** (Gold Spot / USD) | Swissquote Live BBO (`XAU/USD`) polled every 10s | Delta India `PAXGUSD` candles & 24h change | `OANDA:XAUUSD` |

---

## How the App Works (Architecture & Monitoring Engine)

When opened (and automatically on device reboot via `BootReceiver`), the app starts `PriceMonitorService`, an Android `START_STICKY` foreground service holding a `PARTIAL_WAKE_LOCK` with five concurrent monitoring loops:

1. **Live Tick Stream & Watchdog (`BTCUSD` WS + `XAUUSD` 10s REST)**
   - `BTCUSD` streams live last prices over WebSocket (`tickers.BTCUSD`). If no tick arrives for 45 seconds (network switch, Doze, OEM kill), a 30-second watchdog reconnects the socket and forces a REST tick refresh.
   - Evaluates **Cross / Touch** alerts against previous vs. current tick diffs per alert (`60s` cooldown between rings) so moving targets (like Dynamic VWAP) and fixed prices both trigger cleanly without double-firing.
2. **Closed-Candle Pattern Engine (12s loop)**
   - Fetches bars only for `(market, timeframe)` pairs used by active alerts.
   - Evaluates strictly on the latest **completed closed candle** (`startMs + timeframeMs <= now`) — never repainting on unclosed candles and never misfiring on historical bars that closed before you created or edited the alert.
3. **UTC Session VWAP Engine (30s loop)**
   - Anchored to **`00:00 UTC`** using up to `100 × 15m` candles (`Σ(typicalPrice × volume) / Σ(volume)`).
   - Continuously updates active **Dynamic VWAP** alerts as intraday volume shifts (falling back to recent bars only during the first 2 bars of a fresh UTC session).
4. **Multi-Exchange Auto SL/TP Loop (6s loop)**
   - Polls your configured read-only exchange API or Webhook/ntfy stream for open positions and protective orders, creating and updating SL/TP alerts automatically with zero lock on your manual edits.
5. **Bidirectional Device Sync Loop (20s loop)**
   - Syncs alert additions, edits, and deletions (with tombstones in Room `deleted_alerts`) across your phone and PC using either **`ntfy.sh` Cloud Sync** or a **Local LAN PC server**.

---

## Features in Detail

### 1. Call-Style Lock-Screen Alarm (`AlarmActivity`)
- Pops directly over the lock screen (`setShowWhenLocked`, `setTurnScreenOn`, `CATEGORY_ALARM`, `PRIORITY_MAX`, `USE_FULL_SCREEN_INTENT`) until you interact.
- **Category Badges:** Visual badges for **ENTRY**, **SL**, **TP**, **LEVEL**, or custom alert types, plus the exact confirmation reason (e.g., `⚡ Bullish Pin Bar at VWAP (15m)`).
- **One-Tap Chart Jump:** Opens **`BYBIT:BTCUSD`** or **`OANDA:XAUUSD`** directly in TradingView.
- **Flexible Controls:** **Snooze** (`5m`, `15m`, `30m`, `1h`) or **Dismiss** (automatically removes `Once` alerts and suppresses auto-trade recreation unless that SL/TP price changes).

### 2. Dynamic Session VWAP Alerts (Opt-In)
- Toggle **Dynamic VWAP** inside the alert editor (`targetPrice = -1.0`) to make an alert automatically follow the live `00:00 UTC` session VWAP instead of staying at one fixed number.
- Prefer a fixed level near VWAP? Tap **Fill Static Snapshot of VWAP** inside the alert sheet, or use the quick percentage offset chips (**`-1%`**, **`-0.5%`**, **`Live`**, **`+0.5%`**, **`+1%`**).
- Works both on tick touch (`CROSS`) and alongside candle confirmations (e.g., *Bullish Pin Bar / Engulfing / Retest at Dynamic VWAP*).

### 3. Multi-Confirmation & Multi-Timeframe Alerts
Combine as many confirmations across as many timeframes as you want inside **a single alert**:
- **Entry Confirmations (`TriggerDetector`):**
  - **Cross / Touch:** Instant trigger when live price crosses the level or touches Dynamic VWAP.
  - **Bullish Pin Bar / Bearish Pin Bar:** Candle tests within `0.20%` of the level with rejection wick `≥ 55%` of total range, small body `≤ 35%`, and opposite wick `≤ 25%` (filtering out micro-candles `< 0.03%`).
  - **Bullish Engulfing / Bearish Engulfing:** Candle pairs testing within `0.20%` of the level where the confirming body is `≥ 95%` of the prior opposite candle's body and `≥ 30%` of the candle's range.
  - **Retest Bounce / Retest Reject:** Strict directional pullback detection supporting both **1-bar bounce/rejection** (`0.15%` touch zone, close holding support/resistance with directional close bias) and **2-bar touch-and-confirm** continuation (`0.05%` hold tolerance + breakout of prior bar high/low), rejecting raw breakouts/breakdowns and flat `< 0.04%` chop.
  - Quick presets: **+ All Bullish Set** (`Pin Bar + Engulfing + Retest Bounce`) and **+ All Bearish Set**.
- **Timeframes:** Multi-select any combination of **`5m`**, **`15m`**, **`1h`**, and **`4h`** (fires at most once per alert & timeframe on each closed candle).

### 4. Multi-Exchange Auto Trade SL/TP Alerts (Zero User Lock)
Tap the **`🔑 Auto Trade SL/TP`** bar on the home screen to connect your trading account:

| Exchange / Source | How It Connects | Markets Mapped |
| :--- | :--- | :--- |
| **Bybit** | Read-only V5 API Key + Secret (`Inverse`, `Linear`, `Both`, Testnet) | `BTCUSD`, `BTCUSDT` → `BTCUSD` |
| **Delta Exchange India** | Read-only V2 API Key + Secret (+ Testnet) | `BTCUSD`, `PAXGUSD` → `BTCUSD` / `XAUUSD` |
| **Binance Futures** | Read-only API Key + Secret (`USD-M` & `Coin-M`, Testnet) | `BTCUSDT`, `BTCUSD_PERP`, `PAXGUSDT` |
| **OKX** | Read-only V5 API Key + Secret + Passphrase (+ Demo toggle) | `BTC-USD-SWAP`, `BTC-USDT-SWAP`, `XAU/PAXG` |
| **Any Exchange / MT4 / MT5 / TradingView** | Secret **`ntfy.sh` topic** or **custom JSON URL** (no API keys needed on phone) | `BTC*` → `BTCUSD`, `XAU*` / `PAXG*` / `GOLD*` → `XAUUSD` |

#### Webhook / MT4 / MT5 JSON Format
Post JSON to `https://ntfy.sh/<your-secret-topic>` (from an MT5 Expert Advisor, TradingView webhook, or Python bot):
```json
{"tradeId": "7001", "symbol": "XAUUSD", "sl": 3620.0, "tp": 3680.0}
```
And send a close event when exited:
```json
{"tradeId": "7001", "symbol": "XAUUSD", "closed": true}
```

#### Zero Lock on Auto Alerts
You always own every alert:
- Tap any `auto ...` alert to **change its price**, **switch it to Dynamic VWAP**, **add Pin Bar / Engulfing / Retest confirmations**, **change timeframes**, **assign a custom sound**, **pause**, or **delete** it.
- Exchange polling tracks `lastSyncedPrices` and `userEditedIds` / `userEditedPriceIds`:
  - Editing the price or switching to VWAP **permanently detaches price sync** for that alert so exchange polling never overwrites it.
  - Editing triggers, timeframes, sound, once/repeat, or active toggle **preserves all customizations**, even if you trail SL on the exchange.
  - User-customized alerts are **never auto-deleted** when a trade closes.

### 5. Per-Type Custom Ringtones (Offline Storage)
- Set a **Universal Sound**, category-specific sounds (**`ENTRY`**, **`SL`**, **`TP`**, **`LEVEL`**), or an alert-specific sound.
- Resolution priority: `Alert Custom Tone` → `Alert Type Tone` → `Universal Tone` → `System Default Alarm`.
- Selected audio files are copied directly into app-internal storage (`custom_ringtones/*.audio`) so Android storage permissions never expire after updates or reboots.

### 6. Local Persistence, Device Sync, Backup & In-App Self-Updates
- **Room Database + Internal Mirror:** Alerts live locally in Room (`alerts.db`) with automatic JSON mirroring (`alerts_backup.json`). Upgrading the release APK keeps all alerts and settings intact.
- **Export / Restore JSON:** One-tap backup export and restore in **Settings & Permissions**.
- **PC / Device Sync (`🔄 PC Sync`):** Sync alerts bidirectionally across phone and PC using a secret **`ntfy.sh` topic** (works anywhere over 4G/5G/Wi-Fi) and/or a **Local LAN URL**. Deletion tombstones ensure deleted alerts don't bounce back.
- **Visible In-App Updater:** Checks GitHub Releases (`com.btcusd.alerts`) on launch or via **Check for updates** at the bottom of the screen, shows a live non-dismissible download progress dialog (MB read, progress bar, percentage), verifies package match, guides you through Android's `Install unknown apps` toggle if needed, and installs cleanly in place.

---

## Installation, Setup & Everyday Usage

1. Download **`btc-alerts-vX.Y.Z.apk`** (release APK, package `com.btcusd.alerts`) from the [Releases](https://github.com/SujalBhure/btcusd-alerts/releases) page and install it.
2. Open the app → tap the **Settings (gear)** icon → grant all permissions for reliable screen-off alarms:
   - **Notifications** (lock-screen alarm banners)
   - **Display over other apps** (call-style alarm popup over other apps)
   - **Ignore battery optimization** (prevents Android Doze from pausing live monitoring)
   - **Full-screen alerts** (required on Android 14+ for lock-screen alarms)
   - **Install unknown apps** (enables one-tap in-app updates)
3. *(vivo / Xiaomi / Samsung / OPPO)* Enable **Autostart / Background app launch** using the in-app **Autostart help** button so the OS does not kill the service overnight.
4. Tap **`Test ring`** in the top bar before placing a live trade to verify lock-screen alarm audio and vibration.
5. **Create an Alert:** Tap **`BTCUSD.P`** or **`XAUUSD`** → choose **Fixed Price** or **Dynamic VWAP** → pick **ENTRY / SL / TP / LEVEL** → select any combination of **Cross / Pin Bar / Engulfing / Retest** and timeframes (`5m`, `15m`, `1h`, `4h`) → **Save**.
6. **Connect Exchange / Broker (Optional):** Tap **`🔑 Auto Trade SL/TP`** to mirror live trade SL & TP orders automatically — and edit any created alert freely afterward.

---

## Project Structure & Building from Source

```text
app/src/main/java/com/btcusd/alerts/
├── MainActivity.kt                  # Watchlist, AlertSheet, TradeApiSheet, Sound & Update UI
├── alarm/
│   ├── AlarmActivity.kt             # Lock-screen incoming-call UI, TradingView jump, Snooze
│   ├── BootReceiver.kt              # Auto-restarts price monitoring after device reboot
│   ├── RingtonePlayer.kt            # Looping STREAM_ALARM playback & vibration controller
│   └── SoundSettings.kt             # Internal custom audio storage & resolution priority
├── ui/
│   └── Theme.kt                     # Dark trading terminal theme
└── data/
    ├── AlertDb.kt                   # Room v5 database (alerts + deleted_alerts tombstones)
    ├── AlertBackup.kt               # Internal JSON mirror & Export/Restore serializer
    ├── Markets.kt                   # Supported markets (BTCUSD, XAUUSD) & TradingView URLs
    ├── Feed.kt                      # Live quotes, candles & 00:00 UTC session VWAP calculator
    ├── BybitApi.kt / DeltaApi.kt / SwissquoteApi.kt
    ├── TriggerDetector.kt           # Pin Bar, Engulfing & 1-bar/2-bar Retest detection
    ├── PriceMonitorService.kt       # Foreground service orchestrating all 5 live loops
    ├── BybitPrivateApi.kt           # Signed Bybit V5 Private Positions & Orders client
    ├── ExchangeTradeClients.kt      # Delta India, Binance Futures, OKX & Webhook clients
    ├── BybitTradeSync.kt            # Zero-lock auto SL/TP reconciliation engine
    ├── SyncManager.kt               # Bidirectional ntfy.sh cloud + Local LAN sync
    └── UpdateChecker.kt             # GitHub Release semver checker & streaming APK installer
```

### Build & Test Commands
```bash
# Run Kotlin compile + all JVM unit tests
gradle :app:compileDebugKotlin :app:testDebugUnitTest

# Build release APK locally
gradle :app:assembleRelease
```

### CI/CD (GitHub Actions)
- [`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml) automatically runs `:app:testDebugUnitTest`, builds and signs the release APK (`com.btcusd.alerts`) with repository keystore secrets, and publishes `btc-alerts-vX.Y.Z.apk` + `app-release.apk` to GitHub Releases.

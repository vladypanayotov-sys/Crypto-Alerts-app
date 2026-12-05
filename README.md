# Crypto Alerts

An Android app for price-action alerts on crypto, using Binance's free live data. Each alert can play its own sound.

## What it does
- Watches any Binance coin pair (BTCUSDT, ETHUSDT, SOLUSDT…) live in the background.
- **BackBurner**: a higher-timeframe uptrend plus an oversold RSI on the lower timeframe marks a likely higher low:
  - 1H uptrend with 5m oversold
  - 4H uptrend with 15m oversold
  - Daily uptrend with 1H oversold
  - Weekly uptrend with 4H oversold
  - Monthly uptrend with Daily oversold

  The ⭐ ideal sound plays when price also touches the trend timeframe's EMA12.
- **SuperStack**: RSI is oversold on 5m, 15m, 30m, 1H, 4H, 12H and Daily at the same time. The ⭐ strong sound plays when the average RSI is in the teens.
- Each alert shows a live line with its RSI, trend and EMA values.
- You can also set these alerts:
  - Price crosses above or below a level
  - Candle closes above or below a level
  - Price breaks the previous candle's high or low
  - Bullish or bearish engulfing candle
  - Bullish pin bar (hammer) or bearish pin bar (shooting star)
  - A candle moves more than a set percentage
- Timeframes from 1m to 1w.
- Each alert gets its own sound. You can pick a built-in phone sound or any audio file (mp3 or wav). Sounds play at **alarm volume**, so you hear them even when the phone is on silent for notifications.
- Level alerts switch off after they fire. Pattern alerts keep running and fire at most once per candle.

No account, API key or paid plan is needed.

## Get the APK
Open the **Actions** tab. The "Build APK" job runs after every change and takes about 5 minutes. Open the finished run and download **CryptoAlerts-apk**. Unzip it and install `app-debug.apk` on your phone. Android will ask you to allow installing from unknown sources.

## After installing
1. Allow notifications when the app asks.
2. Tap **"Allow running in background"** so the phone doesn't stop the app. On Xiaomi, Samsung and Huawei phones, also set the app's battery setting to "No restrictions" or "Unrestricted".
3. Tap **+** to add an alert, pick a sound and test it with ▶, then save.

## Files
- `RuleEngine.kt` contains all the rules: BackBurner, SuperStack and the candle patterns. Settings such as RSI length, the EMAs and the touch tolerance are at the top of the file.
- `Indicators.kt` calculates RSI (TradingView formula) and EMA.
- `PriceService.kt` runs in the background, connects to Binance and fires alerts.
- `SoundPlayer.kt` plays the alert sounds.
- `MainActivity.kt` is the app screen.

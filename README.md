# PocketMuse — Free Offline + Online Mobile AI Agent (Honor 600)

Built specifically for **HONOR 600 (Snapdragon 7 Gen 4 • 8GB/12GB RAM • MagicOS 10 / Android 16)** — **100% free ($0 / no credit card required)**.

## Features
- **Instant Offline Mode (Zero Internet, Zero API):** Understands Roman Urdu & English commands directly (`YouTube kholo`, `torch on`, `alarm lagao 7:30 am`, `timer 5 minute`, `volume badhao`, `battery kitni hai`, `wifi settings`, `notifications parho`, `yaad rakhna: ...`, `10 min baad yaad dilana ...`, `screen par kya hai`, `scroll down`, `tap Search`, `call Ali`, `sms ...`).
- **Optional True Offline Local AI (Termux `llama.cpp`):** Connect `http://127.0.0.1:8080/v1/chat/completions` to run Gemma 3 / Qwen3 locally on Snapdragon 7 Gen 4.
- **Free Online API Auto-Fallback Chain (No Credit Card):**
  1. Google AI Studio (`gemini-3.5-flash-lite`)
  2. Groq Free (`openai/gpt-oss-20b`)
  3. OpenRouter Free Router (`openrouter/free`)
  Falls back automatically if one hits a rate limit or internet disconnects!
- **All-App Control:** Android `AccessibilityService` (screen read, tap, type, scroll, back/home/recents/screenshot) + `NotificationListenerService` (read & reply).
- **Muse-Style Background Tasks:** `ForegroundService` (Quick Command notification reply + battery alert) + `AlarmManager` scheduled one-time/repeating tasks that survive reboot.
- **Safety Gate:** Asks approval before calling, sending SMS, replying to notifications, or tapping sensitive buttons (`Send`, `Pay`, `Delete`, `Buy`, `Confirm`).

## Honor 600 (MagicOS 10 / Android 16) Setup After Installing APK
1. Install `PocketMuse-debug.apk` (allow "Install unknown apps").
2. Open **Honor Setup** tab inside PocketMuse:
   - On Android 16 sideloaded apps, tap **App Info → ⋮ (top right) → Allow restricted settings** first.
   - Enable **Accessibility Service → PocketMuse Phone Control**.
   - Enable **Notification Access → PocketMuse Notification Reader**.
   - Tap **Disable Battery Optimization**.
   - In **App Info → Battery / App Launch → Manage manually**, turn ON:
     - Auto-launch
     - Secondary launch
     - Run in background
   - Grant **Mic / Call / SMS / Contacts / Notifications** permissions.
3. Optional: Open **AI Keys** tab to paste free no-card API keys and tap **Test**.

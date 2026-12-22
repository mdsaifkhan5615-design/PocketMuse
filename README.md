# PocketMuse — Free Offline + Online Mobile AI Agent (Honor 600)

Built specifically for **HONOR 600 (Snapdragon 7 Gen 4 • 8GB/12GB RAM • MagicOS 10 / Android 16)** — **100% free ($0 / no credit card required)**.

## Features
- **J.A.R.V.I.S. Voice & Wake Word (`v1.1.0`):** Say **"Hey Jarvis"**, **"Jarvis torch on"**, **"Sun Jarvis YouTube kholo"**, **"Hey Muse"**, or **"جاروس"** to wake it up hands-free! Includes animated Arc-Reactor HUD orb, synthesized sci-fi wake chimes, echo-proof TTS voice replies (ON by default with crisp voice tuning), and one-tap **Talk** button in the persistent notification.
- **Instant Offline Mode (Zero Internet, Zero API):** Understands Roman Urdu & English commands directly (`YouTube kholo`, `torch on`, `alarm lagao 7:30 am`, `timer 5 minute`, `volume badhao`, `battery kitni hai`, `wifi settings`, `notifications parho`, `yaad rakhna: ...`, `10 min baad yaad dilana ...`, `screen par kya hai`, `scroll down`, `tap Search`, `call Ali`, `sms ...`).
- **Built-in Offline Local AI (Google LiteRT-LM `0.19.0`):** Runs **Qwen3-0.6B** directly inside the app (no Termux, no API key, no HuggingFace login needed). Open **Local / AI** tab → tap **Download Model** (`~328 MB` Compact or `~585 MB` Standard) once → **100% offline forever** with Snapdragon/Adreno 722 GPU acceleration and automatic CPU fallback!
- **Optional External Local Server (Termux `llama.cpp`):** Still supported (`http://127.0.0.1:8080/v1/chat/completions`) if you want bigger models later.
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

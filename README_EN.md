[简体中文](./README.md) | **English** | [Changelog / Release Notes](./CHANGELOG.md)

# Phone Receptionist (来电代接) v2.0.3

![Android](https://img.shields.io/badge/Android-14%2B%20(SDK%2034--36)-3DDC84?logo=android&logoColor=white)
![License](https://img.shields.io/badge/License-MIT-blue.svg)
![Release](https://img.shields.io/badge/Release-v2.0.3-brightgreen)

> **An open-source, on-device AI call screener and anti-spam cockpit built for users in mainland China running Hong Kong, US, Japanese, or Global Android phones.**

---

## Why This Project?

Many users in mainland China carry **HK/Global Xiaomi (HyperOS Global), Google Pixel, HK/US Samsung Galaxy (One UI), OnePlus OxygenOS, Sony, Nothing, or AOSP-based ROMs** as daily drivers. Because these systems ship with the stock Google/AOSP dialer:
- They lack mainland China OEM assistants (such as XiaoAi Call or Celia Call);
- They lack localized real-time recognition for Chinese couriers, food delivery, real-estate telemarketers, and debt-collection robocalls;
- Google Call Screen is unavailable in mainland China.

**Phone Receptionist** brings full AI call screening directly on-device: **no backend server required**, zero telemetry, and full control using your own LLM voice API key.

---

## Supported Real-Time Voice Providers

| Provider | Protocol | Mainland Direct Connect | Default Model | Required Credentials |
| :--- | :--- | :---: | :--- | :--- |
| **Alibaba Cloud DashScope (Qwen-Omni-Realtime)** | Full-duplex WebSocket Audio | ✅ | `qwen3.8-omni-flash-realtime` | DashScope API Key (optional custom workspace Base URL) |
| **ByteDance Volcengine (Doubao Realtime)** | V3 Binary Full-Duplex Protocol | ✅ | `volc.speech.dialog` | App ID + Access Key + Resource ID |
| **Xiaomi MiMo Open Platform** | ASR + Reasoning + Streaming PCM TTS | ✅ | `mimo-v2.6-flash` / `mimo-v2.5-asr` / `mimo-v2.5-tts` | MiMo API Key |
| **OpenAI Live / Realtime** | Realtime WebSocket + Responses Tools | Proxy / Relay | `gpt-live-1.2` / `gpt-live-1.1` / `gpt-realtime-2.1` | OpenAI API Key (custom Base URL supported) |
| **Google Gemini Live** | Native Audio WebSocket | Proxy / Relay | `gemini-2.5-flash-native-audio-preview-12-2025` | Gemini API Key (custom Base URL supported) |

> 💡 **Unified Direct Routing for Quick Chips & Summaries**: When using Qwen, Xiaomi MiMo, or DeepSeek, in-call quick guidance chips and post-call summaries automatically route through the same direct mainland endpoint—no second overseas key needed.

---

## Key Features (v2.0.3)

- **5 Global & Domestic Voice Engines + 0ms Ringing Prewarm**:
  - Switch freely among Qwen-Omni-Realtime, Volcengine Doubao, Xiaomi MiMo, OpenAI, and Google Gemini Live; incoming calls immediately prewarm the voice session in parallel so AI takeover responds instantly.
- **Two-Stage Incoming Call Triage Overlay (2-Row 3-Button Anti-Race Layout)**:
  - Pops up during ringing (including on lock screen without requiring unlock, just like native phone calls): full-width **Take Over with AI** on top, with **Decline** (bottom-left) and **Answer Myself** (bottom-right), backed by a strict answer/reject mutex so the stock dialer's `CallStyle` heads-up banner never freezes.
  - Live role-tagged transcript (Caller / AI / Owner Guidance), **3 one-tap Quick Guidance Chips** (0 ms local keyword match + fast cloud refinement), manual text steering, hardware mic mute toggle, and **Take Over Now** anytime.
- **Anti-Spam, Debt-Collector & Dead-Air Auto-Hangup**:
  - Detects AI robocalls, loan/insurance/real-estate pitches, and identity-probing collectors and immediately invokes `finish_call` without small talk or verifying personal details.
  - Handles dead-air calls via a deterministic escalation (`4.2s -> prompt 1 -> 4.2s -> prompt 2 -> 2.5s -> hang up`) without spamming silent notifications.
- **No-PC One-Tap Privilege Setup (Shizuku / Root)**:
  - Grants `MANAGE_ONGOING_CALLS`, `SYSTEM_ALERT_WINDOW`, Doze whitelists, and HyperOS autostart/lock-screen ops directly on the phone—no PC ADB commands required.
  - Built-in **Device & Line Diagnostics** inspects SoC and `TYPE_TELEPHONY` uplink routing health.
- **3 One-Tap Rule Templates**:
  - Switch between **Balanced Daily (Default)**, **Strict Anti-Spam**, and **Polite Business**, or customize your own prompt rules.
- **Cross-Border Dual-SIM / eSIM Contact Matching**:
  - Normalizes numbers across Mainland China (`+86`), Hong Kong (`+852`), Macau (`+853`), Taiwan (`+886`), Singapore (`+65`), and North America (`+1`) so known contacts are never intercepted.
  - Strictly ignores VoIP calls (`PROPERTY_SELF_MANAGED`) such as WeChat, WhatsApp, and Telegram.

---

## Device Compatibility Matrix

| Device / ROM | Call Audio Uplink (`Shizuku` / `Root`) | Overlay & Keep-Alive | Notes |
| :--- | :---: | :---: | :--- |
| **HK / Global Xiaomi HyperOS** | ✅ Full Support | ✅ One-Tap Setup | Daily-driven and verified on Xiaomi 17 Ultra |
| **Google Pixel (Android 14–16/17)** | ✅ Supported (modem-dependent) | ✅ Supported | Run in-app Device Diagnostics to verify `TYPE_TELEPHONY` |
| **HK / US Samsung One UI** | ✅ Cellular Package Ready | ✅ Supported | Includes `com.samsung.android.incallui` allowlist |
| **OnePlus OxygenOS / AOSP ROMs** | ✅ Full Support | ✅ Supported | Keep Shizuku locked in background |

---

## Quick Start

1. Install `PhoneReceptionist-v2.0.3.apk` from Releases (requires **Android 14 / SDK 34+**).
2. Install and start **[Shizuku](https://shizuku.rikka.app/)** (via Wireless Debugging or Root).
3. Open **Phone Receptionist**:
   - Tap **⚡ One-Tap Setup** to grant call control, overlay, and battery exemptions;
   - Grant **Contacts** and **Phone / SIM Region** permissions;
   - *(Optional)* Tap **🩺 Device & Line Diagnostics** to confirm `TYPE_TELEPHONY` uplink readiness.
4. Open **Settings & Voice** (top right):
   - Pick your provider (**Qwen / Doubao / Xiaomi MiMo** work without proxy in mainland China), enter your API key (expand **Custom Base URL** if using a relay/workspace);
   - Test with **▶ Preview Voice** or **Save & Test Connection**.
5. Return to Home and enable **Auto-Screen Unknown Calls**.

---

## Privacy & Security

- **100% On-Device Direct Calls**: No developer backend, analytics, or telemetry server.
- **Hardware-Backed Key Storage**: API keys and access tokens are encrypted locally with Android `KeyStore` (`AES/GCM/NoPadding`), and `SettingsActivity` enforces `FLAG_SECURE` against screenshots.
- **Optional Local Recording**: Dual-channel recordings (if enabled) stay strictly inside app-private storage.

---

## Build & CI

Requires **JDK 17+** and **Android SDK 36**:

```powershell
.\gradlew.bat testDebugUnitTest :app:assembleDebug
```

For release-signed APKs, provide `JIEXIAN_STORE_FILE`, `JIEXIAN_STORE_PASSWORD` (and optional `JIEXIAN_KEY_ALIAS`) via environment variables:

```powershell
.\gradlew.bat testDebugUnitTest :app:assembleRelease
```

---

## License

Licensed under the **MIT License** — see [LICENSE](./LICENSE) and upstream attribution [LICENSE-OpenLine.txt](./LICENSE-OpenLine.txt).

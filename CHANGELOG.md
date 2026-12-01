# 更新日志 / Changelog

## v2.0.0 — 开源正式版 / Open-Source Release (2026-12-01)

### 🇨🇳 中文说明

专为**在中国大陆使用港版 / 美版 / 日版 / 国际版 Android 手机**的用户打造，首次完整开源发布：

- **五大实时语音服务商（国内三家免梯直连）**：
  - 新增 **阿里云百炼（Qwen-Omni-Realtime）** 全双工 WebSocket 接入与 ASR 转写配置；
  - 新增 **字节火山引擎·豆包（Doubao Realtime Dialogue）** V3 二进制协议、多凭据（`App ID + Access Key + Resource ID`）与挂断指令；
  - 新增 **小米 MiMo 开放平台（`api.xiaomimimo.com`）** `mimo-v2.5-asr` + `mimo-v2.6-flash` + `mimo-v2.5-tts` 流式 PCM 接入；
  - 保留并增强 **OpenAI（`gpt-live-1.1` / `gpt-realtime-2.1`）** 与 **Google Gemini Live**，全服务商支持可折叠自定义 Base URL 与音色试听。
- **国产直连智能胶囊与通话总结**：
  - 来电中「一键指导胶囊」与挂断后摘要自动适配百炼、小米 MiMo 与 DeepSeek，国内单 Key 即可完整运行。
- **外版机免电脑一键权限 + 线路自检**：
  - 首页新增 **「⚡ 一键配齐防杀与悬浮窗」**（通过 Shizuku / Root 自动授予 `MANAGE_ONGOING_CALLS`、`SYSTEM_ALERT_WINDOW`、Doze 白名单及 HyperOS 自启/锁屏权限）；
  - 新增 **「🩺 机型与线路自检」**，直接检查芯片平台与 `TYPE_TELEPHONY` 上行音频通路。
- **跨国双卡与外版 ROM 兼容**：
  - 通讯录号码匹配扩展支持港澳台（`+852`/`+853`/`+886`）、新加坡（`+65`）与北美（`+1`）；
  - 兼容 `com.android.phone`、`com.android.server.telecom` 与三星 `com.samsung.android.incallui`，同时严格排除微信 / WhatsApp 等网络语音来电。
- **工程化与质量验证**：
  - 全量 245 项单元测试通过，提供 MIT 开源协议与安全 `.gitignore`。

---

### 🇬🇧 English Release Notes

Built for **users in mainland China running HK / US / JP / Global Android phones**, marking the first full open-source release:

- **5 Real-Time Voice Providers (3 Direct-Connect in Mainland China)**:
  - Added **Alibaba Cloud DashScope (Qwen-Omni-Realtime)** full-duplex WebSocket & ASR transcription support;
  - Added **ByteDance Volcengine Doubao Realtime Dialogue** V3 binary codec (`App ID + Access Key + Resource ID`) & call termination handling;
  - Added **Xiaomi MiMo Open Platform** (`mimo-v2.5-asr` + `mimo-v2.6-flash` + streaming `mimo-v2.5-tts` PCM);
  - Enhanced **OpenAI (`gpt-live-1.1` / `gpt-realtime-2.1`)** and **Google Gemini Live** with collapsible custom Base URL and live voice preview.
- **Direct-Connect Quick Guidance Chips & Call Summaries**:
  - Automatically routes non-reasoning helper calls through Qwen, Xiaomi MiMo, or DeepSeek when configured.
- **No-PC One-Tap Privilege Setup & Line Diagnostics**:
  - Added Shizuku / Root one-tap setup for `MANAGE_ONGOING_CALLS`, `SYSTEM_ALERT_WINDOW`, Doze exemption, and HyperOS ops;
  - Added in-app **Device & Line Diagnostics** for SoC & `TYPE_TELEPHONY` verification.
- **Cross-Border Dual-SIM & Global ROM Compatibility**:
  - Expanded contact normalization for HK (`+852`), MO (`+853`), TW (`+886`), SG (`+65`), and North America (`+1`);
  - Supports stock AOSP telecom packages and Samsung `com.samsung.android.incallui` while ignoring `PROPERTY_SELF_MANAGED` VoIP calls.
- **Verification & Open-Source Tooling**:
  - All 245 unit tests passing, with MIT license and secret-safe `.gitignore`.

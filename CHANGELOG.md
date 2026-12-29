# 更新日志 / Changelog

## v2.0.4 — 港版澎湃 OS 3 原生拒接超级岛僵尸横幅自愈与冷启动加固 / HyperOS 3 Super Island Stuck Banner Auto-Sweep & Cold-Start Guard (2026-12-29)

### 🇨🇳 中文说明
- **根治港版澎湃 OS 3 点击原生横幅「拒接」后超级岛来电框卡死常驻**：
  - 针对港版/国际版 HyperOS 3（如 Xiaomi 17 Ultra `OS3.0.337`）配 Google 原生电话时，在顶部超级岛原生横幅上点击「拒接」会导致 `SystemUI` 超级岛 `VRI[dialer]` 孤儿窗口卡死常驻的系统级兼容缺陷，新增挂断后 `1.5s / 2.8s / 4.8s` 纯温和无损自愈清道夫（`AudioUserService.setDialerBannerSweep`）；
  - **四重零误伤硬门槛（Fail-Closed）**：必须同时满足 ① 默认电话为 Google/AOSP 电话、② 双卡 `telephony.registry` 全部 `mCallState=0` 且无截断报错、③ `Telecom` `CallsManager` 确认 `mCalls` 与 `Foreground call` 为空、④ `WindowManager` 确认拨号盘无前台/收尾界面且**真实检测到残留的 `SystemUI` 超级岛 `VRI[dialer]` 僵尸窗口**（正常通话结束无残留时直接短路跳过）；
  - **纯温和无损回收（零 `force-stop`）**：仅在检出僵尸窗口时先后通过 `am kill` 与 Android 14+ 原生 `am stop-app` 温和回收后台驻留进程以触发 `am_uid_stopped` 秒消僵尸横幅，保持 `stopped=false`，不清理任何定时任务、广播或后续来电唤醒。
- **修复来电冷启动 Shizuku 异步握手竞态闪退**：
  - 修复 `PhoneService` 随来电冷启动极窄窗口内，Shizuku Binder 已连通但 `attachApplication` 尚未完成时调用 `Shizuku.checkSelfPermission()` / `requestPermission()` 抛出 `IllegalStateException: Not an attached client` 导致进程闪退重拉的问题，并补齐自动延迟重试收敛（全量 **282/282** 单元测试通过）。

### 🇬🇧 English Release Notes
- **Fixed Orphaned HyperOS 3 Super Island Incoming-Call Banner on Native Decline**:
  - Added a pure-benign post-call sweeper (`1.5s / 2.8s / 4.8s` after all calls end) on Xiaomi/HyperOS devices to automatically clear orphaned `SystemUI` Super Island `VRI[dialer]` windows left behind when declining a call via Google Dialer's native top heads-up banner;
  - **4-Gate Fail-Closed Verification**: Triggers strictly when (1) default dialer is Google/AOSP Dialer, (2) all SIMs report `mCallState=0` in non-truncated `telephony.registry`, (3) `Telecom` `mCalls` and `Foreground call` are positively empty, and (4) `WindowManager` confirms no foreground/post-call Dialer Activity is visible while a live non-activity `VRI[dialer]` zombie window remains on screen;
  - **Zero `force-stop` Side Effects**: Uses benign `am kill` / Android 14+ `am stop-app` (`stopped=false`, preserving all scheduled alarms, jobs, and incoming-call wakeups) to emit `am_uid_stopped` and immediately release the stuck `SystemUI` window.
- **Cold-Start Shizuku Attachment Race Guard**:
  - Fixed a cold-start `IllegalStateException: Not an attached client` crash in `LineAccess.granted()` / `request()` when `Shizuku.pingBinder()` becomes true milliseconds before `shizuku_server` finishes client attachment, adding bounded automatic retry recovery (**282/282** unit tests passing).

---

## v2.0.3 — 私有源 HTTPS 安全热更新通道（公私隔离构建） / Authenticated HTTPS Self-Hosted OTA Updater (2026-12-23)

### 🇨🇳 中文说明
- **公私构建物理隔离与 HTTPS 锁定信任锚（零后台轮询）**：
  - 支持通过本地未追踪的 `local.properties`（`private.update.url` / `private.update.token` / `private.update.ca_b64`）构建自用私有版本，强制仅允许 `https://` 加密传输并支持独立私有 CA 证书锁定，设置页顶部自动激活 **「私有版本更新」** 面板（纯手动点击触发，零后台网络进程、全局严禁明文 HTTP）；公开开源构建（`-PpublicOssBuild=true` 或未配私有源）默认物理剥离并隐藏该面板，0 字节私有凭据残留。
- **五重密码学与反重放校验**：
  - 非递归 `O(1)` 栈深扁平清单解析器（免疫深度嵌套 JSON `StackOverflowError`）+ 同源路径强约束 + 禁用重定向防 `X-Update-Token` 跨源外泄；
  - 使用本机当前已安装应用的 X.509 签名公钥对 `manifest.json`（`jiexian-ota-v2`，全字段覆盖版本号、文件名、体积、SHA-256、发布时间与更新日志摘要）执行离线数字签名验真；
  - 持久化记录历史最高已验证 `versionCode` 拦截旧版合法清单重放 + 流式体积上限拦截 + 单一只读句柄 `lseek(0)` 零 TOCTOU 复核 `SHA-256` + `GET_SIGNING_CERTIFICATES` 签名证书集合锁定。
- **Shizuku 免权限热更、通话硬互锁与后台提交回执兜底**：
  - 无需声明高危 `REQUEST_INSTALL_PACKAGES` 权限，通过 Shizuku 流式写入系统 `PackageInstaller` 会话（并发排空管道 + 统一超时强杀防阻塞 + 令牌所有权互斥锁），并在独立脱离会话最终 `install-commit` 前二次复核 `telephony.registry` 与音频通话忙态，绝不切断正在进行的来电或通话；
  - 新增后台提交存活回执看门狗：若系统/澎湃安装策略拦截了后台静默提交，6.5 秒内自动感知未生效并无损导出至系统「下载」目录（带 `MediaStore` URI 存活校验去重）同时恢复重试与一键跳转安装（全量 **271/271** 单元测试通过）。

### 🇬🇧 English Release Notes
- **Isolated HTTPS Self-Hosted OTA Channel with Pinned Trust Anchor (Zero Background Polling)**:
  - Optional private build configuration via untracked `local.properties` (`private.update.url` / `private.update.token` / `private.update.ca_b64`) enforces `https://`-only transport with dedicated CA pinning and surfaces a manual-only **Private Channel Update** card in Settings, while public OSS builds (`-PpublicOssBuild=true`) strip all private configuration with global cleartext disabled.
- **5-Layer Cryptographic Integrity, Anti-Replay & Zero-TOCTOU Guard**:
  - Features a non-recursive `O(1)`-stack flat JSON parser, same-origin no-redirect requests, full-field `jiexian-ota-v2` detached signature verification against the installed APK's X.509 signing key, persisted highest-version anti-replay tracking, single-FD `lseek(0)` `SHA-256` verification, and `GET_SIGNING_CERTIFICATES` signer-set pinning.
- **Zero-Permission Shizuku Hot-Install, Pre-Commit Call Guard & Survival Watchdog**:
  - Streams verified APK descriptors to `system_server` install sessions via bounded non-blocking subprocesses without `REQUEST_INSTALL_PACKAGES`, re-verifies live telephony/audio call state immediately before `install-commit`, and automatically falls back to deduplicated `MediaStore.Downloads` export if background commit is intercepted by OS policy (**271/271** unit tests passing).

---

## v2.0.2 — 全面适配 OpenAI `gpt-live-1.2` / OpenAI `gpt-live-1.2` Support (2026-12-23)

### 🇨🇳 中文说明
- **默认升级旗舰 `gpt-live-1.2` 与中转站安全迁移**：
  - OpenAI 默认模型升级至 **`gpt-live-1.2`**；针对老版本升级实施智能分流迁移——官方直连配置自动无感升级至 `gpt-live-1.2`，填写了自定义中转站 `Base URL` 的配置自动保留原模型不强改，设置页同时提供 `gpt-live-1.2` / `gpt-live-1.1` / `gpt-realtime-2.1` 一键切换预设。
- **原生普通话音色（`bailin` / `tanyang`）与三档音色兼容保护**：
  - 新增 `gpt-live-1.2` 专属 10 款多语种音色（置顶原生普通话女声 **`bailin`**、普通话男声 **`tanyang`**）；
  - 设置页与运行时 `OpenAiLiveEngine` 同步升级为 **三档音色分级过滤**（`1.2` 31 音色 / `1.1` 21 音色 / `Realtime` 10 音色），切换低版本模型时自动回退至兼容音色 `marin`，彻底杜绝跨版本非法音色握手失败。
- **`gpt-live-1.2` 专属接话积极度与来电原声判别配置**：
  - 新增 **`speech_eagerness`（接话积极度：`low` 稳重防抢话 / `medium` 均衡自然 / `high` 敏捷快接）** 可视化选择，并仅在 `1.2+` 会话中注入；
  - 新增 **`delegation.responses.include_input_audio`（原声辅助后台判别）** 开关：开启时自动切换至支持原生音频输入的 `gpt-6.3-astra` 委托模型（若账号权限不足收到异步 `responses_validation_failed` 自动无感重建 `gpt-6-luna` 纯文本委托新会话不断线），关闭时保持轻量 `gpt-6-luna`（全量 **266/266** 单元测试通过）。

### 🇬🇧 English Release Notes
- **OpenAI `gpt-live-1.2` Default & Relay-Safe Auto-Migration**:
  - Upgraded the default OpenAI model to **`gpt-live-1.2`**; official direct-connect profiles automatically migrate from `gpt-live-1.1` to `gpt-live-1.2`, while profiles using a custom relay `Base URL` keep their configured model intact.
- **Native Mandarin Voices (`bailin` / `tanyang`) & 3-Tier Voice Guard**:
  - Added all 10 new `gpt-live-1.2` voices (highlighting Mandarin female **`bailin`** and male **`tanyang`**) with 3-tier filtering across `gpt-live-1.2` (31 voices), `gpt-live-1.1` (21 voices), and legacy `gpt-realtime` (10 voices), automatically falling back to `marin` on older models.
- **`speech_eagerness` & `include_input_audio` Controls**:
  - Added Settings UI and call-snapshot support for `session.speech_eagerness` (`low` / `medium` / `high`) and `session.delegation.responses.include_input_audio` exclusively when running `gpt-live-1.2+` (**266/266** unit tests passing).

---

## v2.0.1 — 来电防卡横幅与多引擎稳定性加固 / Call Control & Multi-Engine Hardening (2026-12-23)

### 🇨🇳 中文说明
- **根治手动拒接后系统来电横幅卡死常驻**：
  - 响铃悬浮窗与首页兜底卡片升级为 **「上一下二」双排三按钮**（上排通栏 `立即 AI 接管`，下排左红 `拒接` / 右绿 `我自己接听`），锁屏下免解锁直接操作，并增加响铃态顶部 `215dp` 安全区与 `FLAG_SECURE` 防录屏；
  - `PhoneService` 新增单点拒接（`Call.REJECT_REASON_DECLINED`）、全局 `endRequested` 接听/拒接硬互斥锁、按键静音自动取消抢接（`onSilenceRinger`）、`DISCONNECTING` 即时收尾与 5 秒终态看门狗；
  - 来电/通话期间绑定 Shizuku 跳过 `capability()` 硬件音频流开闭探测，消除响铃期音频策略抖动。
- **来电 `0ms` 瞬时无损预连**：
  - 合法来电进入瞬间并发预连实时语音模型，并将通讯录联系人身份延后至开场指令动态注入，消除通讯录查完后的断线二次握手；拒接或自接时 0ms 立即断连释放并发槽位。
- **音频跨进程异步化与崩溃静音自愈**：
  - `CallLine` 推流与清空改为独立工作队列，`AudioUserService.stop` 移出全局同步锁，彻底消除主线程跨进程阻塞 ANR 风险；持久化本应用静音标记，异常重启重绑时自动恢复机主麦克风。
- **五大语音引擎与隐私边界加固**：
  - 修复字节豆包否定句/疑问句误触发挂断与关闭帧丢失；
  - 修复阿里百炼取消轮次残余音频漏播、指导代次竞态与会话错误吞没；
  - 修复小米 MiMo 建连超时假死、HTTP 无限等待、连续说话跨段 ASR 历史丢失与建连缓存语音误打断开场白；
  - 修复 Gemini Live 迟到转写锁死静音追问；
  - 禁止智能胶囊跨服务商回退上传实时字幕，补齐自定义 `https://` Base URL 继承、跨站重定向关闭、自管理 VoIP 双通话避让与港澳台无规范化号码通讯录匹配（全量 **262/262** 单元测试通过）。

### 🇬🇧 English Release Notes
- **Fixed Orphaned System Incoming-Call Banner on Manual Reject**:
  - Upgraded the ringing triage overlay & fallback home card to a **2-row 3-button layout** (full-width `Take Over with AI` on top; `Decline` bottom-left & `Answer Myself` bottom-right), operable directly on lock screen with `FLAG_SECURE` and a `215dp` top banner safe zone;
  - Added `endRequested` answer/reject mutex, `Call.REJECT_REASON_DECLINED`, `onSilenceRinger()` auto-pickup suppression, immediate `DISCONNECTING` teardown, 5s terminal watchdog, and zero hardware audio probing during active ringing.
- **0ms Instant Lossless Model Prewarm**:
  - Prewarms the voice session immediately on `onCallAdded` and refines caller contact status in-place without tearing down or reconnecting the socket.
- **Async Audio IPC & Crash Mic Self-Healing**:
  - Moved `CallLine` PCM playback IPC off the main thread, moved `Session.close()` outside `AudioUserService` monitor lock, and added crash-safe microphone mute restoration.
- **Multi-Engine & Privacy Hardening**:
  - Fixed Doubao negation/question false-positive hangups & graceful close frames, Qwen cancelled `response_id` audio bleed & stale finish race, MiMo connect-timeout hang, multi-utterance ASR history retention & historical replay false barge-in, Gemini late `inputTranscription` silence-prompt wedge, `QuickChips` cross-provider isolation + custom HTTPS Base URL inheritance, VoIP dual-call visibility, and Macau/Taiwan unnormalized contact matching (**262/262** unit tests passing).

---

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

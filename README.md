**简体中文** | [English](./README_EN.md) | [更新日志 / Release Notes](./CHANGELOG.md)

# 来电代接（Phone Receptionist）v2.0.3

![Android](https://img.shields.io/badge/Android-14%2B%20(SDK%2034--36)-3DDC84?logo=android&logoColor=white)
![License](https://img.shields.io/badge/License-MIT-blue.svg)
![Release](https://img.shields.io/badge/Release-v2.0.3-brightgreen)

> **专为在中国大陆日常使用港版 / 美版 / 日版 / 国际版 Android 手机的用户打造的开源端侧 AI 来电代接与防骚扰操控舱。**

---

## 为什么做这个项目？

很多人在国内主力机用的是 **港版小米（HyperOS Global）、Google Pixel、港/美版三星 Galaxy（One UI）、一加 OxygenOS、Sony、Nothing 或类原生 AOSP ROM**。这些系统只内置 Google 原生电话：
- 没有大陆国行系统的「小爱通话 / 小艺帮接」；
- 没有本土化的快递 / 外卖 / 房产推销 / 网贷催收实时识别；
- Google Call Screen 在中国大陆无法使用。

**「来电代接」** 在纯端侧补齐了这一切：**无需自建后端服务器**，不收集任何通话隐私，直接用你自己的大模型 API Key 接管陌生来电。

---

## 支持的实时语音服务商

| 服务商 | 接入协议 | 大陆免梯直连 | 默认模型 | 所需凭据 |
| :--- | :--- | :---: | :--- | :--- |
| **阿里云百炼（Qwen-Omni-Realtime）** | WebSocket 全双工实时音频 | ✅ | `qwen3.8-omni-flash-realtime` | DashScope API Key（可选专属工作空间 Base URL） |
| **字节火山引擎·豆包（Doubao Realtime）** | V3 二进制全双工协议 | ✅ | `volc.speech.dialog` | App ID + Access Key + Resource ID |
| **小米 MiMo 开放平台** | ASR + 推理 + 流式 PCM TTS | ✅ | `mimo-v2.6-flash` / `mimo-v2.5-asr` / `mimo-v2.5-tts` | MiMo API Key |
| **OpenAI Live / Realtime** | WebSocket 实时语音 + Responses 工具 | 需代理 / 中转 | `gpt-live-1.2` / `gpt-live-1.1` / `gpt-realtime-2.1` | OpenAI API Key（支持自定义 Base URL） |
| **Google Gemini Live** | 原生音频 WebSocket | 需代理 / 中转 | `gemini-2.5-flash-native-audio-preview-12-2025` | Gemini API Key（支持自定义 Base URL） |

> 💡 **智能指导胶囊 & 通话总结联动直连**：当你选择百炼、小米 MiMo 或配置了 DeepSeek Key 时，来电中的「一键指导胶囊」与挂断后的通话摘要也会自动走国内直连快速通道，无需单配两套海外/国内 Key。

---

## 核心特性（v2.0.3）

- **海内外五大实时语音引擎 + 响铃 0ms 瞬时预连**：
  - 覆盖阿里云百炼、字节豆包、小米 MiMo、OpenAI、Google Gemini 五大实时语音方案；来电响铃第一时间后台并发预连模型，点击接管零冷启动等待。
- **两段式来电分流悬浮窗（上一下二防撞车三按钮）**：
  - 响铃期第一时间弹窗：上排通栏主按钮 **「立即 AI 接管」**，下排左红 **「拒接」**、右绿 **「我自己接听」**（内置接听/拒接硬互斥锁，彻底消除系统来电横幅卡死；锁屏下与原生电话一致免解锁直接操作）。
  - 代接中实时滚动分角色字幕（来电 / 代接 / 机主指导）、**3 枚一键指导胶囊**（0ms 本机关键词 + 云端零思考模型精炼）、手打文字指导、物理麦克风开关、**「本人接手」**随时切回。
- **防骚扰 / 催收 / 空响自动挂断**：
  - 识别 AI 外呼、贷款/保险/房产推销或盘问姓名的催收电话，第一时间调用 `finish_call` 挂断，不寒暄不核实身份；
  - 对方沉默时 `4.2s -> 追问1 -> 4.2s -> 追问2 -> 2.5s -> 自动挂断`，且静音空响不会弹出扰民通知。
- **外版机免电脑一键配齐权限（Shizuku / Root）**：
  - 首页一键自动授予 `MANAGE_ONGOING_CALLS`、`SYSTEM_ALERT_WINDOW`、Doze 防杀白名单与 HyperOS 自启/锁屏权限，告别连电脑敲 ADB；
  - 内置 **「机型与线路自检」**，直接输出 SoC、`TYPE_TELEPHONY` 上行路由状态。
- **3 套一键代接规则模板**：
  - 内置 **「日常均衡（默认）」「防骚扰强拦截」「商务礼貌接待」** 一键填入，也支持完全自定义提示词。
- **跨国双卡 / eSIM 通讯录识别**：
  - 覆盖大陆（`+86`/座机区号/IP前缀）、香港（`+852`）、澳门（`+853`）、台湾（`+886`）、新加坡（`+65`）、北美（`+1`）来电识别，通讯录熟人永远不抢接；
  - 严格排除微信 / WhatsApp / Telegram 等 `PROPERTY_SELF_MANAGED` 网络语音通话。

---

## 机型兼容矩阵

| 机型 / 系统 | 通话音频通道 (`Shizuku` / `Root`) | 悬浮窗与防杀 | 说明 |
| :--- | :---: | :---: | :--- |
| **港版/国际版 小米 HyperOS Global** | ✅ 完整支持 | ✅ 一键配齐 | 已在 Xiaomi 17 Ultra 实机真卡长期日用验证 |
| **Google Pixel (Android 14–16/17)** | ✅ 支持（视基带固件） | ✅ 支持 | 建议先跑首页「机型线路自检」确认 `TYPE_TELEPHONY` |
| **港/美版 三星 One UI** | ✅ 兼容蜂窝服务 | ✅ 支持 | 已适配 `com.samsung.android.incallui` |
| **一加 OxygenOS / 类原生 AOSP** | ✅ 完整支持 | ✅ 支持 | 建议同时将 Shizuku 锁定后台 |

---

## 快速上手

1. 下载并安装 Release 中的 `PhoneReceptionist-v2.0.3.apk`（最低 Android 14 / SDK 34）。
2. 安装并启动 **[Shizuku](https://shizuku.rikka.app/)**（无线调试或 Root 模式均可）。
3. 打开「来电代接」首页：
   - 点 **「⚡ 一键配齐防杀与悬浮窗」**，自动授予通话接管、悬浮窗及防杀白名单；
   - 授予 **通讯录** 与 **SIM 地区** 权限；
   - （可选）点 **「🩺 机型与线路自检」** 确认 `TYPE_TELEPHONY` 上行音频通道就绪。
4. 进入右上角 **「设置与音色」**：
   - 选择顺手的服务商（大陆无代理环境推荐 **阿里云百炼 / 字节豆包 / 小米 MiMo**），填入 Key（如需代理或中转站可展开「自定义接口地址」）；
   - 可点击 **「▶ 试听当前音色」** 或 **「保存并测试连接」**。
5. 返回首页开启 **「陌生来电自动代接」** 即可（也可先用「测试回放」自检通话双向声音）。

---

## 隐私与安全声明

- **100% 纯端侧直连**：没有任何开发者后端、统计埋点或云端中转服务器。
- **硬件级加密存储**：所有 API Key 与 Access Token 均通过 Android `KeyStore`（`AES/GCM/NoPadding`）加密保存于本地私有空间，设置页启用 `FLAG_SECURE` 防截屏。
- **本机可选录音**：双声道通话录音（如有开启）仅保存在应用私有目录。

---

## 本地构建与 CI

需要 **JDK 17+** 与 **Android SDK 36**：

```powershell
.\gradlew.bat testDebugUnitTest :app:assembleDebug
```

Release 签名包构建需在环境变量中注入 `JIEXIAN_STORE_FILE`、`JIEXIAN_STORE_PASSWORD`（可选 `JIEXIAN_KEY_ALIAS`）：

```powershell
.\gradlew.bat testDebugUnitTest :app:assembleRelease
```

---

## 开源协议

本项目基于 **MIT License** 开源（详见 [LICENSE](./LICENSE) 与上游归属声明 [LICENSE-OpenLine.txt](./LICENSE-OpenLine.txt)）。

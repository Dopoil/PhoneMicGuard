# PhoneMicGuard

[![Android](https://img.shields.io/badge/Android-10--16%20(API%2029--37)-3DDC84.svg)](https://developer.android.com)
[![Xposed API](https://img.shields.io/badge/libxposed%20API-101%20%2F%20102-1A56DB.svg)](https://github.com/libxposed/api)
[![Kotlin](https://img.shields.io/badge/Kotlin-Built--in%20AGP%209.1-7F52FF.svg)](https://kotlinlang.org)
[![UI](https://img.shields.io/badge/UI-Material%203%20%2F%20You-4285F4.svg)](https://m3.material.io)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)

> 模块包名（Application ID）：`io.github.dopoil.phonemicguard`

一款基于现代 **libxposed API 101 / 102** 的系统级音频路由模块：在插入 **3.5mm 有线耳机、Type-C 模拟/数字耳机或 DAC 转接线**时，强制使用手机内置麦克风收音；同时提供**可选的蓝牙耳机麦克风屏蔽（含游戏防降音质模式）**与**零权限蓝牙编码/采样率/位深实时监测**。

---

## 核心痛点与特性

### 1. 有线与 Type-C 耳机强制手机麦（默认开启）
- **系统框架级全局生效**：在 `system_server` 的 `AudioSystem.setDeviceConnectionState` 与上游服务节点统一拦截外接输入设备上线，覆盖系统录音、微信/QQ 语音、相机录像、原生游戏语音（AAudio / OpenSL ES）及蜂窝通话，**无需在 LSPosed 中勾选第三方应用**。
- **3.5mm / 模拟 Type-C 语义降级**：将 `WiredAccessoryManager` 中的 `BIT_HEADSET` 语义降级为 `BIT_HEADSET_NO_MIC` 并修正 `ACTION_HEADSET_PLUG` 广播（`microphone = 0`），使状态栏与第三方应用一致识别为无麦耳机，同时完整保留耳机放音与线控按键。
- **根治“无麦耳机插廉价 Type-C 小尾巴录音静音”**：许多未正确实现 Jack Detection 的 USB-C DAC 转接线在插入无麦三段式耳机时仍会上报输入能力。模块通过 `UsbAlsaDevice` 与 ALSA 声卡输出注册表精确识别带放音通道的 USB 音频设备，拦截其输入而保留纯外置独立麦克风（如 DJI Mic、Rode 等，同时提供开关支持全拦）。
- **绝不卡死状态机**：始终放行 `DEVICE_STATE_UNAVAILABLE` 下线事件，避免中途切换开关或拔出耳机后出现耳机图标卡死或外放无声。

### 2. 可选：两档蓝牙耳机麦克风控制（默认关闭）
- **档位 1 — 屏蔽蓝牙耳机麦克风**：同时拦截经典蓝牙（`DEVICE_IN_BLUETOOTH_SCO_HEADSET` / `A2DP`）与 LE Audio（`DEVICE_IN_BLE_HEADSET`）输入上线，并将 `AudioSystem.setForceUse(FOR_RECORD, FORCE_BT_SCO)` 重置为 `FORCE_NONE`，在完整保留 `BtHelper` 通话链路与蓝牙耳机听音的同时，全场景（含普通电话、微信/QQ、游戏、录音）强制使用手机内置麦收音。另内置默认关闭的**「蜂窝通话兼容模式」**，仅在个别机型普通电话出现无声、单通或回声时按需开启，通话期间临时恢复蓝牙麦，挂断后立即切回屏蔽。
- **档位 2 — 游戏防降音质模式（强保 A2DP 立体声）**：通过 `AudioSystem.setPhoneState` 实时感知通话状态，在**非蜂窝通话（非 `MODE_IN_CALL` / `MODE_RINGTONE`）**场景下阻止切入低音质单声道 SCO（拦截 `FOR_COMMUNICATION -> FORCE_BT_SCO`、`AudioDeviceBroker.startBluetoothSco*` 与 `setCommunicationDevice(TYPE_BLUETOOTH_SCO)`），让游戏音效始终保持 A2DP 立体声；蜂窝来电自动放行。

### 3. 零权限实时蓝牙编码规格监测
- 直接在 `system_server` 内通过 `BtHelper` / `BluetoothA2dp` 代理及 `CODEC_CONFIG_CHANGED` 广播捕获真实音频参数（UI 层无需申请蓝牙权限），结合 `AudioManager` 兜底识别：
  - 实时显示**设备名称**、**链路模式**（`A2DP 媒体` / `LE Audio` / `SCO 通话`）、**编码与码率**（SBC / AAC / aptX / aptX HD / aptX Adaptive / LDAC 990·660·330 kbps / LHDC / LC3 / Opus）、**采样率**（44.1 ~ 192 kHz）与**位深/声道**（16 / 24 / 32-bit）。

### 4. Material 3 / Material You 界面与内置诊断工具
- **首页双状态 Hero 卡片**：同屏展示「有线耳机」与「蓝牙无线」实时连接状态、当前编码规格与总拦截统计，支持免插拔实时热切换。
- **二级页面 1 — 音频监测与收音实测**：蓝牙编码三栏规格卡片 + 实时分贝条 + `AudioRecord.routedDevice` 硬件路由识别 + 3 秒录音回放（轻敲手机底部麦即可秒级验真）。
- **二级页面 2 — 系统诊断与拦截日志**：展示框架/API 版本、Hook 挂载点、拦截统计仪表盘与事件日志终端，支持一键复制完整诊断报告。
- **二级页面 3 — 高级与兼容模式**：内置 **App 侧降级模式**（供 LSPatch / 单应用作用域环境备用）及详尽的多场景激活指引。

### 5. 现代 libxposed API 101 / 102
- 完全迁移至 `io.github.libxposed:api:102.0.0` 与 `io.github.libxposed:service:102.0.0`，使用 `META-INF/xposed/` 清单、`XposedModule`、`Hooker` 拦截链、`ExceptionMode.PROTECTIVE` 及 `RemotePreferences`，无 `legacy` 废弃警告。

---

## 兼容性矩阵

| 维度 | 支持范围 |
| :--- | :--- |
| **Android 版本** | Android 10 – Android 16（API 29 – 37，同时兼容旧 `int` 位掩码与新 `AudioDeviceAttributes` / AIDL 签名） |
| **系统 ROM** | 小米 HyperOS / MIUI、vivo OriginOS、OPPO ColorOS（含一加/真我）、三星 One UI、Pixel OS / 类原生 AOSP |
| **Root 与框架环境** | ① **完全 Root**（Magisk / KernelSU / APatch + Zygisk + LSPosed）<br>② **临时 Root**（支持软重启加载系统框架的方案，Hook 隔离防无限软重启 + 广播热同步兜底）<br>③ **免 Root / LSPatch**（可选 App 侧降级模式，仅对标准 Java 录音有效，不覆盖游戏 Native 与蜂窝通话） |

---

## 安装与使用

1. 前往 [Releases](https://github.com/Dopoil/PhoneMicGuard/releases) 下载最新 `PhoneMicGuard` APK 并安装。
2. **完全 Root 机型**：
   - 打开 LSPosed 管理器，启用 **PhoneMicGuard**；
   - 确保作用域仅勾选 **系统框架 (`system`)**；
   - **重启手机** 后打开 App，确认顶部卡片显示「手机麦克风保护中」。
3. **临时 Root 机型**：
   - 同样在 LSPosed 启用模块并勾选 **系统框架 (`system`)**；
   - **请执行「软重启（重启用户空间）」**，切勿整机硬重启以免丢失临时 Root。
4. **免 Root / LSPatch 降级使用**：
   - 使用 LSPatch 将本模块嵌入目标应用，并在模块「高级与兼容模式」中保持「App 侧降级模式」开启。
5. **实测验证**：
   - 插入 3.5mm / Type-C 耳机或连接蓝牙耳机，进入「音频监测与收音实测」，点击「开始实时监测」或「录 3 秒并回放」，轻敲手机底部麦克风即可确认实际收音设备为 `手机内置麦克风 (BUILTIN_MIC)`。

---

## 从源码构建

### 环境要求
- JDK 17+（本项目在 JDK 25 + Gradle 9.3.1 + AGP 9.1.1 下验证通过）
- Android SDK（`compileSdk = 37`，`minSdk = 29`，`targetSdk = 35`）

### 编译步骤
```bash
# 1. 运行单元测试
./gradlew testDebugUnitTest

# 2. 编译 Debug / Release APK
./gradlew assembleDebug assembleRelease
```

### 使用正式签名密钥打包（推荐）
将 [keystore.properties.example](keystore.properties.example) 复制为 `keystore.properties` 并填入你本地的 `.jks` 签名信息（该文件与 `*.jks` 已加入 `.gitignore`，切勿提交至版本库）：
```properties
storeFile=release.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=phonemicguard
keyPassword=YOUR_KEY_PASSWORD
```
若未配置 `keystore.properties`，Release 构建会自动回退至本地 Debug 密钥签名以便快速本地测试。

---

## 更新日志

### v1.3.2
- **修复蜂窝通话双边无声问题**：修复戴蓝牙耳机接听蜂窝来电（带内铃声已先连 SCO）或极速 SCO 去电时，在高通 AR-PAL 等架构下 `VoiceStart` 触发 `-19 [TF-NOSOUND]` 导致的双边无声问题。通过纯 AOSP `system_server` 路由自举引导（`AudioSystem` 策略追踪 + `setPhoneState` + `TelephonyRegistry.notifyPreciseCallState`），无需新增 LSPosed 作用域，在保留「蓝牙听音 + 手机麦收音」的前提下稳定拉起通话流。
- **修复配置同步被旧值回滚**：为 `RemotePreferences` 与实时 IPC 配置同步引入单调时间戳与本地待同步标记，确保所有开关及详细调试日志即时生效并可靠持久化。
- **补充单元测试**：补齐蜂窝通话自举状态机与配置同步优先级单元测试（22 项全量通过）。

### v1.3.1
- 新增蜂窝通话兼容模式开关（默认关闭）并优化蓝牙耳机麦克风屏蔽与系统诊断体验。

---

## 版权与开源协议

- Copyright © 2026 **Dopoil**
- 本项目基于 **GNU General Public License v3.0 (GPL-3.0)** 开源，完整条款见 [LICENSE](LICENSE)。任何二次修改或分发必须保留原作者版权声明并同样以 GPL-3.0 开源。

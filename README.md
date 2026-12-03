<p align="center">
  <img src="docs/assets/banner.jpg" alt="miMoe" width="100%">
</p>

# xiaomi-ai-glasses2grok-and-so-on

给小米 AI 智能眼镜（`M2442G1`）接上任意大模型。包含蓝牙 SPP 协议文档、Android Kotlin SDK、Python 帧解析参考，以及配套的 Compose 示例 App **miMoe**。

[English](README.en.md) · [演示视频](https://www.bilibili.com/video/BV1jn456gEeQ/) · [SDK 架构](docs/SDK-ARCHITECTURE.md) · [能力矩阵](docs/CAPABILITY-MATRIX.md) · [云端仓库](https://github.com/slchy/dsh-pet-wearable)

[![CI](https://github.com/slchy/xiaomi-ai-glasses2grok-and-so-on/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/slchy/xiaomi-ai-glasses2grok-and-so-on/actions/workflows/ci.yml)
![SDK](https://img.shields.io/badge/SDK-v0.3.0-blue)
![Android](https://img.shields.io/badge/Android-API%2024%2B-3DDC84?logo=android&logoColor=white)
![License](https://img.shields.io/badge/Docs-CC0%201.0-lightgrey)

---

通过眼镜的音频通道（A2DP 放音、HFP 收音），把眼镜的 mSBC 语音流送去自己的后端。

## 整体结构：设备与云端分开演进

设备协议只在发现新固件指令时才动，云端语音识别、声学判停和对话链路每天都在调。把两件事拆给两个独立仓库，两边不共享代码，靠一条双向 **v2** TCP/TLS 线协议连起来：

```text
小米 AI 眼镜 (M2442G1)
  │  SPP (A5A5 / AES-CTR)：触控、快门、佩戴与电量事件、mSBC 上行音频、预览抓拍
  │  Wi-Fi Direct (:8080) 原图/录像同步 · RTMP 第一人称直播推流
  ▼
米馍 App (sdk/sample)
  │  v2 TCP/TLS（5 字节帧头：Hello → Welcome · Call / Event / CaptureImage）
  │  上行原样转发 mSBC、抓拍图与佩戴状态 · 下行接收 24 kHz PCM 与控制指令
  ▼
dsh-pet-wearable
     Live / Cascade 双语音管道 · VAD 与声学判停 · 全双工打断 · 工具调用
```

- **本仓（设备侧）**：协议文档、7 模块 Kotlin SDK、Python 帧校验参考，以及手机端示例 App。
- **[`dsh-pet-wearable`](https://github.com/slchy/dsh-pet-wearable)（云端侧）**：完整的全双工语音后端，本仓 [`cloud/README.md`](cloud/README.md) 仅留作迁出指路。

> [!NOTE]
> 设备端与云端握手通过 `Hello → Welcome` 确认能力集后，统一跑 5 字节帧头的 **v2** 协议（`Call` / `Event` / `CaptureImage`）。

---

## 示例 App：**miMoe**（`sdk/sample/`）

> [!IMPORTANT]
> 本内容仅供学习与研究交流使用，不适用于商业用途或生产环境。使用者应自行承担使用本内容所带来的全部风险，作者不对由此产生的任何直接或间接损失及法律后果负责。

<p align="center"><sub>真机截图里的蓝牙 MAC、Token、服务器地址、证书和相册私人照片均已打码。</sub></p>

<table>
  <tr>
    <td align="center" width="20%"><img src="docs/assets/screenshot-home.jpg" alt="伴随" width="180"></td>
    <td align="center" width="20%"><img src="docs/assets/screenshot-live.jpg" alt="直播" width="180"></td>
    <td align="center" width="20%"><img src="docs/assets/screenshot-gallery.jpg" alt="相册" width="180"></td>
    <td align="center" width="20%"><img src="docs/assets/screenshot-settings.jpg" alt="设置" width="180"></td>
    <td align="center" width="20%"><img src="docs/assets/screenshot-probe.jpg" alt="探针" width="180"></td>
  </tr>
  <tr>
    <td align="center"><b>伴随</b><br><sub>状态胶囊与宠物光环</sub></td>
    <td align="center"><b>直播</b><br><sub>RTMP 推流与本地预览</sub></td>
    <td align="center"><b>相册</b><br><sub>Wi-Fi Direct 同步媒体</sub></td>
    <td align="center"><b>设置</b><br><sub>账号凭据、TLS 与日志</sub></td>
    <td align="center"><b>探针</b><br><sub>adb 打开的单点指令台</sub></td>
  </tr>
</table>

四个底部标签加一个隐藏探针：

- **伴随 (`PetHomeScreen`)**：顶部胶囊盯住 SPP 状态、电量、佩戴和云端连线，中间用光环区隔休眠/倾听/播报三种相态，下面是实时听写、离线播报和一键重连。
- **直播 (`LiveStreamScreen`)**：设好清晰度（480p / 720p / 1080p）和帧率（15 / 24 / 30 fps）让眼镜推流出来，手机内置的 RTMP 服务接住后直接用 `MediaCodec` 解在屏幕上。
- **相册 (`GalleryScreen`)**：Android 10 以上走 Wi-Fi Direct 建组，不弹系统确认窗，连上 `:8080` 拉取原图、录像和录音；同时也配合 `PhotoFsm` 跑按物理快门回传高清照的两段式流程。
- **设置 (`SettingsScreen`)**：支持在手机本地直接登录小米账号（含短信/邮箱两步验证），从绑定列表读取 16 字节硬件 Token，也可以蓝牙扫描或手填 MAC + 32 位十六进制串；云端通道可以直接粘贴 `dshpet://pair?...` 导入。下面还挂了前台服务、Android 13+ CDM 伴随设备关联、SPP 计数和日志导出。
- **探针 (`ProbeScreen`)**：界面上找不到入口，调试单个 SDK 命令时从电脑跑一句 `adb shell am start -n st.moe.mimoe/.ui.PetMainActivity --ez probe true` 打开。

---

## 协议与架构文档

| 文档 | 中文 | English | 内容 |
|---|---|---|---|
| L1 / SAR 协议 | [a5a5.md](docs/a5a5.md) | [a5a5.en.md](docs/a5a5.en.md) | `A5 A5` 帧头、CRC16-ARC、魔数重同步与滑动窗口 |
| 形式化规约 | [FORMAL.md](docs/FORMAL.md) | [FORMAL.en.md](docs/FORMAL.en.md) | L1 / L2 边界不变量，对应 Python 14 项校验 |
| 能力矩阵 | [CAPABILITY-MATRIX.md](docs/CAPABILITY-MATRIX.md) | | 58 项能力盘点（43 项已封装 ✅，15 项明确不做 ❌） |
| SDK 架构 | [SDK-ARCHITECTURE.md](docs/SDK-ARCHITECTURE.md) | | 7 模块分层、单泵线程、车道配额与错误模型 |
| Python 参考 | [a5a5.py](python/a5a5.py) | | 零依赖 L1 参考实现，配套 [test_frame.py](tests/test_frame.py) |
| 云端后端 | [cloud/README.md](cloud/README.md) | | 指向 `dsh-pet-wearable` 与那边的架构/运维文档 |

---

## Android SDK（`sdk/`）

### 模块分工

工程拆成 7 个 Gradle 模块。核心引擎 `:core` 和蓝牙传输 `:transport` 在 `:facade` 里面走的是 `implementation` 依赖，业务方编译期只能拿到契约层 `:core-api` 和 `GlassesSession`，误触内部状态机在编译那一步就过不去。

| 模块 | 类型 | 坐标 / 包名 | 职责 |
|---|---|---|---|
| `:core-proto` | JVM | 内部 | Varint (`Pb`)、Hex、CRC16-ARC、精简 JSON |
| `:core-api` | JVM | 公开契约 | `SessionState`、`GlassesEvent`、查询结构、协议常量与 `ErrorCode` |
| `:core` | JVM | 内部引擎 | L1 解包、L2 多路复用、SAR 状态机、三步握手与 AES-CTR |
| `:transport` | Android | 内部传输 | SPP Socket I/O、重连驱动与引擎线程 |
| `:facade` | Android | `io.github.slchy.glasses2grok:sdk` | 主入口 AAR（开 `explicitApi()`，提供 `GlassesSession`） |
| `:ktx` | Android | `io.github.slchy.glasses2grok:sdk-ktx` | 可选协程扩展（`awaitReady()`、`events()`、`audio()`） |
| `:sample` | Android | `st.moe.mimoe` | 米馍示例 App（MIT 许可） |

### 引入方式

当前版本是 **`0.3.0`**，还没推到 Maven Central，先装进本地 Maven：

```bash
cd sdk
./gradlew publishToMavenLocal        # Windows: .\gradlew.bat publishToMavenLocal
```

然后在你的 Android 工程里打开 `mavenLocal()`：

```kotlin
repositories {
    mavenLocal()
    mavenCentral()
    google()
}

dependencies {
    implementation("io.github.slchy.glasses2grok:sdk:0.3.0")
    implementation("io.github.slchy.glasses2grok:sdk-ktx:0.3.0") // 需要 Flow 扩展再加
}
```

### 上手示例

```kotlin
import io.github.slchy.glasses2grok.core.query.QueryResult
import io.github.slchy.glasses2grok.core.session.GlassesEvent
import io.github.slchy.glasses2grok.core.session.SessionState
import io.github.slchy.glasses2grok.sdk.GlassesSession

// 1. 建连（非阻塞；token 支持 ByteArray 或 32 位 hex 字符串两种重载）
val device = bluetoothAdapter.getRemoteDevice(address)
val session = GlassesSession.open(context, device, token16)

// 2. 听事件
session.addListener { event ->
    when (event) {
        is GlassesEvent.StateChanged   -> if (event.state == SessionState.READY) session.requestWearStatus()
        is GlassesEvent.WearChanged    -> println("佩戴: ${event.status.isWorn}")
        is GlassesEvent.BatteryChanged -> println("电量: ${event.status.batteryPercent}%")
        is GlassesEvent.Image          -> println("抓拍 JPEG: ${event.jpeg.size} bytes")
        is GlassesEvent.Audio          -> { /* 原始 mSBC 上行块: event.data */ }
        is GlassesEvent.Error          -> println("错误 ${event.code}: ${event.message}")
        else -> Unit
    }
}

// 3. 入队类调用：主线程安全，结果靠上面的监听器回调回来
session.capturePhoto()
session.syncTime()

// 4. 查询类调用：要等设备回包（3~8 秒），必须丢后台线程
lifecycleScope.launch(Dispatchers.IO) {
    when (val info = session.deviceInfo()) {
        is QueryResult.Ok     -> println(info.value)
        is QueryResult.Failed -> println("查询失败: ${info.reason}")
    }
}

// 5. 用 -ktx 的话可以直接挂起等待并收集 Flow
// lifecycleScope.launch {
//     session.awaitReady()
//     session.events().collect { ... }
// }

session.close() // 异步关闭；需要阻塞等停稳用 closeAndWait()
```

### 真机集成时容易踩的点

> [!WARNING]
> 1. **主线程调查询会直接抛 `IllegalStateException`**：返回 `QueryResult` 或 `SettingWriteResult` 的方法默认受 `SessionOptions.threadGuards` 拦住，省得把界面卡出 ANR。
> 2. **打开 TLS 必须配信任锚**：在 `Tls.kt` 里如果打开了 TLS 却既没有手填 PEM CA、没有 `assets/local-ca.pem`、也没显式打开系统 CA 开关，连接会被直接拒掉，不会偷偷回退系统根证书。另外还支持用 `assets/server-pin.txt` 钉死叶子公钥 SPKI。
> 3. **相册需要放行明文 HTTP**：Wi-Fi Direct 组网（API 29+，Android 13+ 需 `NEARBY_WIFI_DEVICES`）连上之后，取原图访问的是 `http://192.168.43.1:8080`。
> 4. **蓝牙权限**：Android 12 以上需要运行时 `BLUETOOTH_CONNECT` 和 `BLUETOOTH_SCAN`，部分机型扫描还需要位置权限。

常见错误码（`ErrorCode.kt`）：`108` Token 校验没过、`201` SPP 传输失败、`202` 协议或解密出错、`203` 超时、`204` 会话没就绪、`207` 发送队列满、`208` 握手期间瞬时超时（这种重试通常有用）。

### 本地编译与测试

需要 **JDK 17** 和 Android SDK（`compileSdk 34`、`minSdk 24`，配置 `ANDROID_HOME` 或在 `sdk/local.properties` 写 `sdk.dir`）：

```bash
cd sdk
./gradlew test                            # 全模块纯 JVM 单测，不用接真机
./gradlew assemble :sample:assembleDebug  # 打出所有 JAR / AAR 和示例 Debug APK
./gradlew build                           # 全量构建加 Lint
```

---

## 云端伴生仓库 & Python 自检

如果想跑通整套实时语音，配套仓库 [`dsh-pet-wearable`](https://github.com/slchy/dsh-pet-wearable)（MIT 许可）可以直接接上这里：

- 运行环境需要 **Node.js >= 22.18.0**，解码真机 mSBC 音频需要本机有 `ffmpeg`。
- 启动时在 `VOICE_PIPELINE=live`（Omni 前台直出、后台异步跑 `dsh` 工具）和 `cascade`（Silero v5 VAD + 进程内 ONNX Smart Turn v3.2 判停 + 流式 ASR/TTS）之间二选一，两种管道在同一次运行里不会混用。
- 没接硬件、没填 API Key 也能用 `--stt canned --tts silent --agent echo` 配合那边的 `tools/fake-phone.ts` 或 `npm run sim` 跑本地闭环；配对命令生成的 `dshpet://pair?...` 可以直接粘进米馍设置页。

只想先核对 A5A5 帧格式和 CRC 算法的话，直接跑仓库里的 Python 脚本就行：

```bash
python tests/test_frame.py     # 14 项校验，不依赖第三方包
```

```python
# 把 python/ 加进 PYTHONPATH 后可直接导入
from a5a5 import build, parse

raw = build(b"hi", ftype=3, seq=0)
frames, bad_crc, resync, dropped = parse(raw)
```

---

## 许可证与免责声明

项目按目录分开授权，具体看 [LICENSE.md](LICENSE.md)：

| 目录 / 文件 | 许可证 | 说明 |
|---|---|---|
| `docs/`、`python/`、`tests/test_frame.py` | [CC0 1.0 Universal](LICENSES/CC0-1.0.txt) | 协议事实与帧解析参考放到公有领域 |
| `sdk/core-proto/`、`core-api/`、`core/`、`transport/`、`facade/`、`ktx/` | [PolyForm Noncommercial 1.0.0](LICENSES/PolyForm-Noncommercial-1.0.0.txt) | Android SDK 核心引擎与传输驱动，**只限非商业研究与个人自用** |
| `sdk/sample/`、`cloud/`、README 示例片段 | [MIT License](LICENSES/MIT.txt) | 示例应用、指路说明与集成胶水代码 |

1. **非官方声明**：这是一个独立第三方的开源研究项目，与小米科技（Xiaomi）或蜂巢科技（Superhexa）没有附属、赞助或合作关系。
2. **商标权属**：提到的产品名和商标归原厂商所有，只用于指明硬件兼容范围。
3. **凭据自备（BYOD）**：本仓库不自带、不代存、也不经任何第三方服务器中转硬件 Token。需要的凭据只能由设备持有者自己提供，要么离线手填，要么在用户自己的手机本地直接向品牌方账号接口做只读查询拿到。请在自己合法持有和授权的设备上使用。

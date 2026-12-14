# GlassesMinds Android

使用 Kotlin + Jetpack Compose 编写的原生 Android 应用，可直接用 Android Studio 打开本目录。
包名 `com.glassesminds.app`，最低 Android 8.0，当前编译/目标 SDK 36。
独立于仓库中的 Expo 应用，无需 Expo、Node.js 或 Web Bluetooth。

## 使用

1. 安装 `app/build/outputs/apk/debug/app-debug.apk`，打开 **GlassesMinds**。
2. 在“眼镜”页搜索设备，允许“附近设备”权限，选择 **OpenGlass**。
   Android 11 及更早版本需要定位权限，并需要开启系统定位服务进行 BLE 扫描。
3. 点击“拍一张”，接收 JPEG 并按设置旋转显示。可保存最新照片、清空会话或识别画面。
4. 在“助手”页输入问题，或使用手机系统语音识别填入文字，再点击发送。
5. “眼镜录音”可从 XIAO 麦克风接收音频，最长 60 秒；结束后可回放、保存 WAV、调用 Groq 转写。
   转写只填入问题输入框，由用户点击发送。
6. 在“同传”页选择原文和译文语言，默认日语译简体中文。点击“开始实时翻译”，每段原文和逐步生成的译文会显示在同一张字幕卡上，最新一段在顶部。
   点击“停止收音”会处理末段，点击“取消”可中止剩余请求。切换页面停止收音，进入后台取消实时会话。页面保留最近 60 段字幕，重新开始时清空。
7. 连接支持 WakeNet 的眼镜后，在“助手”页开启“Jarvis 语音唤醒”。说 Jarvis，看到“已唤醒”后说一句问题。自动断句后，手机将这段录音交给 Groq 转写并问答。语音问答仅使用本次问题，播报遵循“自动朗读”设置。
   等待开口的时间为 8 秒，提问限时 30 秒。切换页面、按 Home 键或打开其他应用后仍支持 Jarvis。可在助手页或通知栏关闭唤醒，断开眼镜后服务停止。若没有开关，请确认眼镜固件包含 `19B10008` 通知特征并重新连接。
8. 可以说“打开淘宝”“请帮我打开网易云音乐”“打开 B 站”或直接输入命令并发送。其他应用按桌面名称精确查找。前台直接打开，后台点通知打开，通知 60 秒后失效。Android 13 及以上首次开启唤醒时请允许通知。未授权时仍可后台问答，打开应用需回到前台。
9. 设置页可试听快速中文和高清中英两种离线音色，选择后保存设置。支持停止朗读。如果安装了 Android 系统语音包，也可选择对应音色。
10. 在“设置 → 天气与周边 · 高德 MCP”填写高德 Web 服务 Key，保存后在助手页输入问题或通过 Jarvis 提问。首次查询“我附近”时在前台允许使用位置。使用精确位置能缩小搜索偏差，也可以只允许大致位置。

## 高德天气与周边

| 问法 | 查询内容 |
| --- | --- |
| 深圳明天天气怎么样 | 深圳市预报，无需定位 |
| 深圳北站附近有哪些咖啡店 | 按地标定位，在周边搜索，无需手机定位 |
| 我附近500米内有没有药店 | 按手机位置查询，最多返回三个地点和地址 |
| 今天要不要带伞 | 按手机所在城市查询白天和夜间的天气预报 |

使用[高德 MCP 的 Streamable HTTP 接口](https://lbs.amap.com/api/mcp-server/gettingstarted)。手机端直接调用 `maps_weather`、`maps_geo`、`maps_regeocode` 和 `maps_around_search`，无需启动电脑端服务。天气为今天至大后天的逐日预报。周边搜索默认半径 1500 米，按高德返回顺序展示，不保证按距离排序。

本地天气和“我附近”查询只在收到指令后取位置，可复用 90 秒以内的系统定位，等待新定位最多 12 秒。手机 GPS 坐标通过[高德坐标转换接口](https://lbs.amap.com/api/webservice/guide/api/convert)转为高德坐标。应用不保存轨迹，不持续定位，不申请始终允许定位。后台 Jarvis 通过已在前台开启的连接设备和定位服务按需查询。未授权时可改用指定地标。文字地图查询不调用 Groq 或 Ollama，语音查询仍通过 Groq 转写，地图查询结果由手机直接组织成回复。

## 实时翻译和后台行为

实时翻译使用眼镜麦克风。手机在本地去除直流偏移，用 WebRTC VAD 每 20 毫秒检测一次人声。界面会显示“等待说话”“正在收音”或“等待续说”。
确认开口时保留最近 320 毫秒音频。默认连续静默 640 毫秒后提交，期间继续说话会重新计时。根据这一句中的停顿，等待时间可延长到 1 秒。
点击“停止收音”会立即提交已确认的语音。为限制持续噪声占用的内存，单段最多缓存 1,024,000 个采样点（约 128 秒）。
每段 WAV 发给 Groq Whisper，转写结果交给设置中的问答模型（例如 `openai/gpt-oss-120b`）流式翻译。短语音也会消耗单次转写额度，详见 [Groq 语音转写说明](https://console.groq.com/docs/speech-to-text)。

BLE 接收/拍照/录音不需要 AI Key。识图、问答、云端语音转写需要配置相应服务。
开启 Jarvis 时使用 connectedDevice 前台服务维持现有 BLE 连接。唤醒词由眼镜本地检测，待机不向手机连续传输音频。只在处理问题时短时使用 CPU 唤醒锁。退入后台会停止普通录音、录音回放、视频、同传和手机语音输入。录音、同传或视频占用眼镜时暂停响应唤醒。
语音命令先由 Groq 转写，应用名在手机本地匹配，匹配过程中不上传应用列表。文字打开命令无需联网。只有用户发出的启动命令可打开应用，模型回复不执行。系统强制停止进程后需重新连接眼镜并开启 Jarvis。
旋转屏幕保留 ViewModel 中的照片与连接，但会停止正在进行的录音。
退出进程后重新连接。最近 8 张照片和录音存放在当前会话中，需长期留存时使用保存按钮。

## AI 设置

“设置”页提供以下配置；没有把原 Expo 中的密钥复制或打包进 APK。

| 字段 | 用途 / 示例 |
| --- | --- |
| Ollama 地址 | `http://192.168.1.10:11434`，也支持完整 `/api/chat` 地址 |
| 图像模型 | 默认为原项目使用的 `moondream:1.8b-v2-fp16`，可改成服务器实际安装的视觉模型 |
| Groq API Key | 用于文字问答、城市提取和录音转写；使用 Android Keystore 加密保存 |
| 问答与翻译模型 | 新安装默认 `openai/gpt-oss-120b`，已有用户沿用保存的模型 |
| 高德 Web 服务 Key | 用于天气和周边查询，与 Groq 密钥分别加密保存 |
| 原 MCP API 地址 | 未配置高德 Key 时可使用旧版天气接口，例如 `http://192.168.1.10:5000/api` |
| 照片旋转 | 默认 270°，与原 Web 应用一致；支持 0/90/180/270° |
| 自动朗读、音色 | 默认使用快速中文，可切换高清中英或已安装的系统音色，可关闭自动朗读 |

服务在电脑上时，应填写电脑的局域网 IP，手机和电脑需要网络互通；`localhost` 在手机上代表手机。
Ollama 必须监听可供手机访问的接口，并允许相应端口；原 Python 天气服务需要单独启动。
为兼容原项目的局域网 Ollama/天气服务，应用允许 HTTP；Groq 固定使用 HTTPS。

拍照本身不自动上传。点击识别或发送涉及照片的问题时，将照片发送到配置的 Ollama 服务；
普通问答时把图像描述和问题发送到 Groq。地图查询跳过照片识别。
语音转写将选定的当前录音发送到 Groq `whisper-large-v3-turbo`。
手机语音输入取决于手机安装的识别服务，可能使用该服务提供商的网络能力。

## 内置朗读资源

应用直接从 APK 读取资源，首次启动无需联网下载音色。默认使用 8 kHz 快速中文，纯英文自动使用 44.1 kHz 高清中英模型。中英混读建议手动选择高清音色，英文读音受词典覆盖范围限制。系统音色的联网行为由对应引擎决定。

- `app/libs` 使用 [sherpa-onnx 2.0.4](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v2.0.4) 静态链接 ONNX Runtime 的 Android AAR，SHA-256 为 `0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087`。
- `app/src/main/assets/tts/fast` 使用 [Icefall AISHELL-3](https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-icefall-zh-aishell3.tar.bz2) 的模型、词表和词典，使用 10 号音色，模型 SHA-256 为 `5511d651b7840c0a93a6bbfd4afd070a2c7f39ca1ec3ff2ecd73191519bbb852`。两款模型共用数字、日期和电话读法规则。
- `app/src/main/assets/tts` 使用 [MeloTTS 中文模型](https://huggingface.co/csukuangfj/vits-melo-tts-zh_en/tree/main) 的 `model.int8.onnx`，SHA-256 为 `f085f5079e05f039b800aeb542f5253c26a303211b0c6465d0d9387977855a63`。配套词典、词表及数字规则来自 [sherpa-onnx 语音包](https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-melo-tts-zh_en.tar.bz2)。授权文件放在同一目录。
- 桌面图标采用原始 ICO 内的 256 × 256 透明 PNG，使用 Android 自适应图标配置背景和边距。通知栏使用单色眼镜图标。

## Android Studio / 命令行构建

需要 Android SDK 36、JDK 17 或更高版本及 Python 3.9+。从仓库根目录进入本目录。首次构建前运行以下命令，脚本仅使用 Python 标准库。

```powershell
cd android-native
python prepare_tts.py
python prepare_tts.py --check
```

准备脚本按 `tts-checksums.json` 校验 11 个文件。已通过校验的资源不会重复下载，缺失或不匹配的文件会在校验新文件后替换。`--check` 仅检查本地文件，适合离线验证。

使用 Android Studio 打开 `android-native`，完成 Gradle Sync 后运行 `app`。命令行构建需设置 `JAVA_HOME`，并通过 `ANDROID_HOME` 或本地 `local.properties` 指定 SDK 路径。

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

Linux 和 macOS 使用 `./gradlew`。调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。首次 Gradle 同步需要访问 Google Maven、Maven Central 和 JitPack。

使用 Gradle 9.3.0、AGP 8.13.2、Kotlin 2.2.10；依赖版本在构建脚本中固定。
生成的是开发调试 APK；发布版签名由后续正式发布流程配置。

## 代码入口

- `MainActivity.kt`：原生页面、权限、系统语音识别、照片/WAV 导出。
- `JarvisService.kt`：后台唤醒、通知及与界面共享的蓝牙会话。
- `AppCommands.kt`：解析打开命令，按应用名或别名匹配桌面入口。
- `AnswerReader.kt`：离线语音合成、播放、停止和可选系统音色。
- `SpeechSegmenter.kt`：WebRTC 人声判断、开口前音频保留与停顿检测。
- `LiveTranslation.kt`：眼镜音频解码、顺序转写与双语字幕。
- `GlassesViewModel.kt`：会话、图像解码和旋转、AI 请求取消、录音与回放。
- `BleClient.kt`：扫描、连接、GATT 操作串行队列、超时、CCCD、断连清理。
- `Protocol.kt`：JPEG 分包重组、PCM/μ-law 解码、序号缺口检测、WAV 封装。
- `AiClient.kt`：Ollama 识图、Groq 问答/转写、兼容旧版天气接口。
- `MapQuery.kt`、`AmapClient.kt`、`PhoneLocation.kt`：地图意图解析、高德 MCP 和按需定位。
- `Settings.kt`：配置与 Keystore 加密密钥保存；禁用配置云备份及设备迁移。

BLE UUID 与 `../firmware-espidf` 固件一致。先请求 MTU 247、读取 codec，再订阅照片通知；
用户开始录音或实时翻译时订阅音频。所有 GATT 请求逐个执行，并设有超时保护。
照片接收检查序号、长度上限、JPEG 标记及 Android 解码结果；丢包或无效图像明确报错。
音频支持 codec 1（PCM16LE）和 codec 11（G.711 μ-law），均输出 8 kHz 单声道 WAV。
收到序号缺口时显示丢包计数，不补造丢失音频。

## 验证范围

- JVM 单元测试覆盖音视频分包、音频解码、语音断句、翻译、应用命令、高德 MCP 请求和错误处理。
- 设备测试代码放在 `app/src/androidTest`，可用 `:app:assembleDebugAndroidTest` 单独构建。按需选择用例，音视频测试需要已授权并能连接的眼镜，在线测试会调用配置的服务。
- 既往实机测试覆盖 Android 13、蓝牙连接、照片接收、录音回放、高德天气和真实位置周边查询。后台问答使用模拟唤醒和合成问题验证，真人唤醒率、长时间后台定位及整机续航仍需实测。

测试报告在 `app/build/reports/tests/testDebugUnitTest/index.html`，Lint 报告在
`app/build/reports/lint-results-debug.html`。本地 `captures/` 保存此次验收的 UI 与诊断记录，
不纳入版本控制。Debug APK 会在私有缓存中保留最后一张原始接收图像用于诊断；
清空照片或正常结束会话时清理，不上传。回放的 WAV 同样仅写入应用私有缓存。

参考：[Android BLE 数据传输](https://developer.android.com/develop/connectivity/bluetooth/ble/transfer-ble-data)、
[Groq 模型列表](https://console.groq.com/docs/models)。

## 眼镜视频

连接支持视频的 OpenGlass 固件后，在设备页点击「开启视频流」。手机通过 BLE 接收 320×240 JPEG，以实际到帧时间录制 H.264 无声 MP4。视频沿用开启时保存的照片旋转角度和左右镜像设置。点击「关闭视频流」后选择「保存视频 MP4」和目标位置。当前会话保留最近一次成功结束的片段，录制下一段前可先导出。退出到后台或 BLE 断开也会结束录制。旧固件仍可拍照，视频按钮需升级固件后使用。

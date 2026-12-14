# GlassesMinds — ESP-IDF / XIAO ESP32S3 Sense

由 [Arduino 版固件](../firmware/firmware.ino) 迁移到 ESP-IDF 驱动、FreeRTOS 和 NimBLE。配套手机端见 [Android 客户端](../android-native/README.md)。

## 硬件与环境

- Seeed Studio **XIAO ESP32S3 Sense**，含摄像头/PDM 麦克风扩展板。
  普通 XIAO ESP32S3 主板单独使用时，没有本工程所需的摄像头和麦克风。
- 默认 8 MB Flash、OPI PSRAM 80 MHz、CPU 240 MHz、SVGA 800×600 JPEG。
- 使用 ESP-IDF v6.1，依赖 esp32-camera 和 ESP-SR。
- `main/idf_component.yml` 声明组件依赖；`dependencies.lock` 固定已解析版本。
  首次构建需要联网下载依赖，此后使用 `managed_components` 缓存。

## 构建与烧录

在已激活的 ESP-IDF 6.1 终端中，从仓库根目录运行以下命令。将 COM5 替换为实际串口。使用 `Ctrl+]` 退出串口监视器。

```powershell
cd firmware-espidf
idf.py build
idf.py -p COM5 flash monitor
```

Windows 用户还可以用 `.\idf.ps1 build`。该脚本优先使用已激活的环境，也可加载 Espressif 安装器的 PowerShell 配置。

目标芯片已在 CMake 中设置为 `esp32s3`。ESP-IDF 插件/IDE 应打开或导入此目录，
以根目录 `CMakeLists.txt` 作为工程入口，不要打开原来的 `.ino`。
日志默认通过板载 USB Serial/JTAG 输出，波特率保持 IDF 默认值。
若不能自动进入下载模式，按住 BOOT，短按 RESET，松开 BOOT 后重新选择串口。

默认构建产物：

- `build/glassesminds.bin`：应用固件，**不能单独当作完整 Flash 镜像烧到 0 地址**。
- `build/bootloader/bootloader.bin`、`build/partition_table/partition-table.bin`。
- `build/srmodels/srmodels.bin` 由 ESP-SR 打包。首次升级 Jarvis 需执行完整 `flash`，写入新分区表及地址 `0x310000` 的模型。
- `build/flash_args`：本次构建的烧录偏移和文件列表；推荐由 `idf.py flash` 统一烧录。

分区使用单 factory 应用，预留 3 MB；原固件没有 OTA，本工程也未加入 OTA。

## 音频选项

```powershell
.\idf.ps1 menuconfig
```

在 **GlassesMinds → BLE audio codec** 选择：

| 配置 | Codec ID | BLE 输出 |
| --- | --- | --- |
| PCM（默认） | 1 | 8 kHz、单声道、signed 16-bit little endian |
| μ-law | 11 | 8 kHz、单声道、G.711 μ-law |

默认 PCM 与原仓库启用的 `CODEC_PCM` 一致。原程序虽以 16 kHz 采集，
实际发送前每隔一个样本取样，因此输出是 8 kHz。
新工程两种编码均以 16 kHz PDM 采集后降采样到 8 kHz；μ-law 采集时钟因此与
原 Arduino 的 8 kHz 直接采集不同，需要实机检查音量与噪声。
保留原有 4 倍增益，改为饱和限幅，避免大信号整数溢出。增益可在 menuconfig 修改。
原工程标注“开发中”的 Opus 分支本身缺失有效配置，此次不提供未经验证的 Opus 选项。

要单独构建 μ-law 且保留默认 PCM 配置，在已激活的 IDF 终端运行：

```powershell
idf.py -B build-mulaw -D SDKCONFIG=sdkconfig.mulaw -D "SDKCONFIG_DEFAULTS=sdkconfig.defaults;sdkconfig.mulaw.defaults" build
```

已有 `sdkconfig` 的配置优先于 defaults。日常修改请用 menuconfig。

## BLE 兼容协议

广播名仍为 `OpenGlass`，保持原前端的名称过滤条件。
主服务 UUID 为 `19B10000-E8F2-537E-4F6C-D104768A1214`。
以下 UUID 仅列出第一个字段，后缀均与主服务相同：

| 特征 | UUID 前缀 | 属性 / 数据 |
| --- | --- | --- |
| 音频 | `19B10001` | Read / Notify；`序号低字节、序号高字节、0、音频数据` |
| 音频编码 | `19B10002` | Read；1 或 11 |
| 照片 | `19B10005` | Read / Notify；`分包序号低字节、分包序号高字节、JPEG 数据` |
| 拍照控制 | `19B10006` | Write；恰好 1 字节 |
| 视频 | `19B10007` | Notify，按帧分包发送 QVGA JPEG |
| 语音唤醒 | `19B10008` | Notify，收到单字节 `01` 表示检测到 Jarvis |

订阅语音唤醒通知后，WakeNet9 在板端处理 16 kHz 单声道 PDM 解码音频。模型为 `wn9_jarvis_tts`。手机开始录音或视频时暂停检测，关闭唤醒或断连时停止推理。唤醒通知和音频订阅相互独立。

照片每包最多 200 字节 JPEG 数据，序号从 0 开始；独立的 `FF FF` 包表示结束。
客户端应先订阅照片 Notify，再写入拍照命令：

- `01` 或 `FF`：单次拍照。
- `00`：停止后续定时拍照，正在发送的照片继续发送完成。
- 十进制 `5..254`：定时拍照，秒数向下取整到 5 的倍数，首次立即拍照。
- `2..4` 或错误长度：返回 ATT 错误。

原程序的 `int8_t` 参数使其注释中的“最高 300 秒”无法实现，实际正值只有 5..127。
本工程明确按无符号单字节解释，兼容原有效命令，并允许 128..254；255 保留单拍，
因此实际最大周期为 250 秒，不支持单字节表示 300 秒。

同时保留设备信息服务 `180A` 和电量服务 `180F`。**电量固定为 100%，每分钟更新，
只是沿用原固件的占位值，未实现电池 ADC 测量。**

## 迁移中的运行行为调整

- PDM 使用 IDF 的 `i2s_new_channel` / `i2s_channel_init_pdm_rx_mode`；录音任务持续读取 DMA。
- 上电时将 GPIO10（XCLK）拉低，拍照任务阻塞等待 BLE 命令。单拍或定时拍照到期后才开启 10 MHz XCLK，初始化相机，以单帧缓冲采集 SVGA JPEG。
- 取得 JPEG 后将数据复制到 PSRAM，归还驱动帧缓冲，写入并读回 OV5640 软件待机位，释放驱动，再将 XCLK 拉低。BLE 随后发送照片。模块未接 PWDN，传感器电源轨仍有供电。
- NimBLE 管理 CCCD，仅向已订阅特征的连接发送数据。
- 本地首选 ATT MTU 247，实际包长按协商 MTU 缩小；PCM 分包保持完整的 16-bit 样本。
  小 MTU/低带宽时可能出现音频丢包或较长的照片传输时间，不保证所有客户端都能实时传输。
- 有界 TX 队列在 BLE host 中发送，照片排队失败保留原包重试；音频拥塞时丢包并保留序号缺口。
  队列持续阻塞超过 4 秒或出现无法恢复的发送错误时断开连接，避免错误标记照片完成。
- 断连后重新广播，清空连接状态和旧队列，取消旧连接拍照请求。
- 相机初始化失败会记录错误并将 XCLK 拉低。后续拍照命令会重新尝试。

## 引脚

| 功能 | GPIO |
| --- | --- |
| PDM CLK / DIN | 42 / 41 |
| Camera XCLK | 10 |
| Camera SCCB SDA / SCL | 40 / 39 |
| Camera D0..D7 | 15, 17, 18, 16, 14, 12, 11, 48 |
| Camera VSYNC / HREF / PCLK | 38 / 47 / 13 |
| Camera PWDN / RESET | -1 / -1（不使用） |

## 实机验收

按需拍照曾在 MTU 247 下验证单拍和定时拍照，四张 JPEG 均完整解码为 800×600。串口记录显示相机时钟在传输照片前关闭。该结果未覆盖电流、温度或续航测量。

建议复测以下项目。

1. 烧录后检查 PSRAM 初始化、`Camera idle; XCLK low`、PDM 初始化和 `Advertising as OpenGlass` 日志。
2. BLE 客户端连接 `OpenGlass`，确认设备信息、codec ID、ATT MTU 和照片/音频 CCCD。
3. 订阅照片 Notify，分别发送 `01`、`FF`，按序拼接 JPEG，确认 `FF FF` 结束包及 800×600 解码。
4. 发送十进制 `5`，观察定时拍照；发送 `0` 确认当前照片完成后不再启动新的拍照。
5. 录制音频，按 codec ID 以 8 kHz 解码，检查声音、增益、序号缺口和拍照时的连续性。
6. 分别在照片发送过程中断连、关闭/重开 Notify，再连接/重新请求拍照，检查没有旧图片尾包混入。
7. 用 MTU 23 和较大 MTU 分别测试分包；持续传输观察堆内存、队列拥塞日志和帧缓冲回收。

## 参考

- [Espressif esp32-camera](https://github.com/espressif/esp32-camera)
- [ESP-IDF ESP32-S3 I2S 文档](https://docs.espressif.com/projects/esp-idf/en/stable/esp32s3/api-reference/peripherals/i2s.html)
- 本机 IDF 示例：`examples/bluetooth/nimble/bleprph` 和 `examples/peripherals/i2s/i2s_basic/i2s_pdm`。

## BLE 视频流

Android 开启视频时订阅 `19B10007-E8F2-537E-4F6C-D104768A1214`，取消订阅或断开连接即可停止。视频与照片共用同一个摄像头任务，通过各自独立的特征传输。视频每帧使用与照片相同的小端分包序号及 `FF FF` 结束标记；每张 JPEG 从序号零开始。默认 QVGA、10 MHz XCLK、单帧缓冲，最高 5 fps，实际帧率取决于 BLE 吞吐量。停止视频后，驱动请求 OV5640 待机，释放缓冲并拉低 XCLK。单拍拍摄使用原来的 SVGA 配置。

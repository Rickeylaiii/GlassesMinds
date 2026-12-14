# GlassesMinds

基于 OpenGlass 的智能眼镜。XIAO ESP32S3 Sense 通过 BLE 将照片、视频和声音传到 Android 手机，手机负责显示、保存、问答、翻译和朗读。

## 首版工程

| 目录 | 用途 | 从这里开始 |
| --- | --- | --- |
| [android-native](android-native/README.md) | Kotlin、Jetpack Compose 原生客户端 | 准备离线音色，用 Android Studio 打开此目录 |
| [firmware-espidf](firmware-espidf/README.md) | XIAO ESP32S3 Sense 固件，支持 OV5640、PDM 麦克风和 WakeNet | 用 ESP-IDF 6.1 构建并完整烧录 |
| [firmware](firmware/readme.md)、[sources](sources/) | 原 Arduino 固件和 Expo 应用 | 仅维护旧版时参考下方说明 |

### 快速开始

1. 准备带摄像头和麦克风扩展板的 XIAO ESP32S3 Sense，使用 8 MB Flash 和 OPI PSRAM。在 ESP-IDF 6.1 终端进入 `firmware-espidf`，运行 `idf.py build`。确认串口后执行 `idf.py -p COM5 flash monitor`，将 COM5 换为实际串口。首次使用 Jarvis 需写入分区表和语音模型。
2. 进入 `android-native`，用 Python 3.9 或更高版本运行 `python prepare_tts.py`。脚本从 GitHub 和 Hugging Face 下载语音依赖并核对 SHA-256。用 Android Studio 打开该目录，等待同步后运行 `app`。
3. 打开“眼镜”页，允许蓝牙权限，搜索并连接 **OpenGlass**。可直接拍照、旋转或镜像画面、预览视频、保存无声 MP4，以及录音和回放。
4. 在“设置”页按需填写服务信息。配置 Groq 后可在“助手”页开启 Jarvis，或在“同传”页使用自动断句和流式翻译。开启唤醒后可以切到后台，断开眼镜会停止服务。

### 数据与服务

| 功能 | 数据去向 |
| --- | --- |
| Jarvis 唤醒、中文朗读 | 眼镜本地检测唤醒词，手机使用内置离线音色合成语音 |
| 转写、问答和翻译 | Groq 接收提交的语音片段或问题文本 |
| 画面问答 | 配置的 Ollama 服务接收照片，Groq 接收画面描述和问题 |
| 天气与周边 | 高德 MCP 查询城市或地标。查询当前位置时按需使用手机定位 |
| 打开应用 | 手机本地匹配应用名称，后台打开时点击通知确认 |

服务密钥在 Android 设置中填写并加密保存。请勿提交本地配置、签名文件、录音或测试照片。固件电量特征目前固定返回 100%，不能用作续航依据。

详细说明见 [Android 配置和验证](android-native/README.md) 与 [固件引脚、分区及 BLE 协议](firmware-espidf/README.md)。项目保留 [Based Hardware 的原始许可](LICENSE)。

---

## OpenGlass 旧版参考 · Arduino / Expo

以下为原版装配与开发说明。使用上方原生工程时无需安装 Expo 或 Arduino Core。

<img width="960" alt="e36153d7c1b2b4d038c77925545af70" src="https://github.com/user-attachments/assets/2266bd33-c75e-4bf6-b0ee-28303851ecd1" />
<img width="960" alt="2e30e311aa20bdd607ed80563f54f28" src="https://github.com/user-attachments/assets/7c3f56ff-57f3-4c24-a3dd-41273da11fda" />


https://github.com/user-attachments/assets/0e0ec7c8-bd7d-4293-b472-910b4cd11e29



### Getting Started

Follow these steps to set up OpenGlass:

#### Hardware

1. Gather the required components:
   - [Seeed Studio XIAO ESP32 S3 Sense](https://www.amazon.com/dp/B0C69FFVHH/ref=dp_iou_view_item?ie=UTF8&psc=1)
   - [EEMB LP502030 3.7v 250mAH battery](https://www.amazon.com/EEMB-Battery-Rechargeable-Lithium-Connector/dp/B08VRZTHDL)
   - [3D printed glasses mount case](https://storage.googleapis.com/scott-misc/openglass_case.stl)

2. 3D print the glasses mount case using the provided STL file.

3. Open the [firmware folder](firmware/) and open the `.ino` file in the Arduino IDE.
   - If you don't have the Arduino IDE installed, download and install it from the [official website](https://www.arduino.cc/en/software).
   - Alternatively, follow the steps in the [firmware readme](firmware/readme.md) to build using `arduino-cli`

4. Follow the software preparation steps to set up the Arduino IDE for the XIAO ESP32S3 board:
   - Add ESP32 board package to your Arduino IDE:
     - Navigate to File > Preferences, and fill "Additional Boards Manager URLs" with the URL: `https://raw.githubusercontent.com/espressif/arduino-esp32/gh-pages/package_esp32_index.json`
     - Navigate to Tools > Board > Boards Manager..., type the keyword `esp32` in the search box, select the latest version of `esp32`, and install it.
   - Select your board and port:
     - On top of the Arduino IDE, select the port (likely to be COM3 or higher).
     - Search for `xiao` in the development board on the left and select `XIAO_ESP32S3`.

5. Before you flash go to the "Tools" drop down in the Arduino IDE and make sure you set "PSRAM:" to be "PSRAM: "OPI PSRAM"

![Like this](image.png)

6. Upload the firmware to the XIAO ESP32S3 board.

#### Software

1. Clone the OpenGlass repository and install the dependencies:
   ```
   git clone https://github.com/Rickeylaiii/GlassesMinds.git
   cd GlassesMinds
   npm install
   ```
   You can also use **yarn** to install, by doing
   ```
   yarn install
   ```

3. Add API keys for Groq and OpenAI in the local `sources/keys.ts` file.

4. For Ollama, self-host the REST API from the repository at [https://github.com/ollama/ollama](https://github.com/ollama/ollama) and add the URL to the `keys.ts` file. The URL should be http://localhost:11434/api/chat
5. go to terminal and type "ollama pull moondream:1.8b-v2-fp16"


6. Start the application:
   ```
   npm start
   ```

   If using **yarn** start the application with
   ```
   yarn start
   ```

   Note: This is an Expo project. For now, open the localhost link (this will appear after completing step 5) to access the web version.

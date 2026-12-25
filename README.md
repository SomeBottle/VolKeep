# VolKeep

![Wow](res/mipmap-xxxhdpi/ic_launcher.png)  

针对 **HUAWEI HarmonyOS 4.2.0.121 / Android 12 API 31**，借助安卓无障碍功能绕过蓝牙音量保护功能，AI 辅助构建的简单应用。非纯血鸿蒙系统的华为手机应该都能凑合用（只要不是太旧）。

## 为什么要做这个

**室友打鼾实在是太吵了**！！！咱每晚都要戴着耳塞 + 蓝牙头戴式耳机放着[粉红噪音](https://www.bilibili.com/video/BV1Df42127RL/)才能睡着。结果咱手上的手机竟然大音量播放一段时间后**会自动触发音量保护，降低音量挡位**！！这就导致我大半夜经常因为粉红噪音突然减弱、对鼾声遮蔽不足而被吵醒。  

最难受的是系统没有提供关闭音量保护的入口（似乎是国标要求）。实在没办法，我只能~~折腾~~许愿出这个小应用了...(AI 时代真方便啊，DeepSeek-v4.1-Flash-1214 救我老命)  

以下内容为 AI 生成，有人工修正的部分。

## VolKeep 做了什么

`GuardService` 是一个无障碍服务：

1. 蓝牙 A2DP 连接时记住用户选择的媒体音量（例如 11 档）。
2. 每秒检查一次媒体音量，并监听 `VOLUME_CHANGED_ACTION`。
3. 一旦发现音量从目标档位被静默压到 10 档，就调用 `AudioManager.setStreamVolume()` 请求恢复到目标档位。
4. 系统据此弹出安全音量确认框后，通过无障碍 API 找到该 SystemUI AlertDialog 的确认按钮（`android:id/button1`）并点击。
5. SystemUI 调 `disableSafeMediaVolume()`，音量恢复、计时器清零，下一个 19 小时周期重新开始。用户最多听到不到一秒的音量回落。
6. 如果用户自己把音量从目标档位调到 10 档：第一次会被恢复；20 秒内再次调到 10 档或更低，助手接受该值为新的目标档位，不再反弹。

## 构建

<details>

<summary>展开查看构建步骤</summary>

用脚本直接调用 Android 官方命令行工具完成构建：

```text
aapt2 编译资源 -> javac 编译 Java -> d8 转成 Android 字节码
-> 打包成 APK -> zipalign 对齐 -> apksigner 签名并校验
```

在 Windows 用 `scripts/build.ps1`，在 Linux / macOS / Windows Git Bash 用 `scripts/build.sh`。

* 脚本会自动跑单元测试、编译、打包、签名，一条命令就能得到可安装的 APK。首次准备工具需要联网下载 JDK 和 SDK，之后构建不需要网络。

### 第 1 步：安装 JDK 17 或更新版本

安装任一 LTS JDK，重新打开终端，确认四个命令都能找到：

```powershell
java -version
javac -version
jar --version
keytool -help
```

### 第 2 步：准备 Android SDK

只需要 SDK 里的两个组件：

- **Android SDK Platform 36**（也显示为 Android 16，API 36）：提供 `platforms/android-36/android.jar`；
- **Android SDK Build-Tools 36.0.0**：提供 `build-tools/36.0.0/aapt2.exe`、`d8.bat`、`zipalign.exe`、`apksigner.bat`（Linux/macOS 下没有 `.exe/.bat` 后缀）。

脚本会自动选择 `platforms` 下已安装的最高版本 `android-NN`、`build-tools` 下最新的可用版本，所以装比 36 更新的也可以。

安装 **Android 命令行工具**（不想装 Android Studio）：

1. 从 [Android 命令行工具下载页](https://developer.android.com/studio#command-line-tools-only) 下载对应系统的 Command line tools only，解压到例如 `D:\Android\cmdline-tools\latest\`。
2. 用其中的 `sdkmanager` 安装组件并接受许可：

   ```powershell
   sdkmanager "platforms;android-36" "build-tools;36.0.0" "platform-tools"
   sdkmanager --licenses
   ```

   这会把文件放进 `<SDK路径>/platforms/...`、`<SDK路径>/build-tools/...`。

#### 检查 SDK 是否齐全

最终目录应该至少包含这些文件（路径供参考）：

```text
Android/Sdk/
├─ platforms/android-36/android.jar
├─ build-tools/36.0.0/aapt2.exe     (Linux/macOS: aapt2)
├─ build-tools/36.0.0/d8.bat        (Linux/macOS: d8)
├─ build-tools/36.0.0/zipalign.exe  (Linux/macOS: zipalign)
├─ build-tools/36.0.0/apksigner.bat (Linux/macOS: apksigner)
└─ platform-tools/adb.exe           (可选；Linux/macOS: adb)
```

注意：`ANDROID_HOME` 要指向 **SDK 根目录**：

```powershell
# Windows PowerShell
$env:ANDROID_HOME = "D:\Android"
```

```bash
# Linux / macOS / Git Bash
export ANDROID_HOME="/opt/android-sdk"
```

### 第 3 步：一条命令构建

先把仓库克隆/下载到本地，进入仓库根目录（有 `AndroidManifest.xml`、`src`、`scripts` 的那层）：

```bash
git clone git@github.com:SomeBottle/VolKeep.git
cd VolKeep
```

#### Windows（PowerShell）

```powershell
.\scripts\build.ps1
```

#### Linux / macOS / Windows Git Bash

```bash
bash scripts/build.sh
```

正常输出类似：

```text
[1/6] Running pure-JVM unit tests...
ALL TIMER TESTS PASSED
[2/6] Compiling resources with aapt2...
[3/6] Linking resources + generating R.java...
[4/6] Compiling Java sources...
[5/6] Dexing with d8...
[6/6] Packaging, aligning and signing...

BUILD OK
  package : indi.somebottle.volkeep
  version : 1.1.6
  apk     : ...\build\VolKeep.apk (约 640 KB)
  also    : ...\build\VolKeep-1.1.6.apk
  install : adb install -r build\VolKeep.apk
```

看到 **`BUILD OK`** 即成功。`javac` 提示“使用了过时的 API”只是警告，不影响产物。要跳过测试可加 `-SkipTests`（PowerShell）或设 `VOLKEEP_SKIP_TESTS=1`（bash）。脚本出错时会以非零退出码结束并给出原因。

### 第 4 步：产物在哪里

| 文件 | 说明 |
|---|---|
| `build/VolKeep.apk` | 最终可安装的已签名 APK |
| `build/VolKeep-1.1.6.apk` | 同一 APK 的带版本号副本，方便分享 |
| `build/volkeep.jks` | 首次构建自动生成的本地签名密钥（见下文，不要提交） |
| `build/classes`、`build/gen`、`build/dex` 等 | 中间文件，可随时删除，重新构建会再生 |

`build/` 整目录都在 `.gitignore` 中；仓库里只有源码，新克隆的仓库没有 `build/` 是正常的。

### 关于签名密钥（重要）

Android 只允许用**同一个密钥签名**的 APK 覆盖安装旧版本。第一次在本机构建时，如果没有 `build/volkeep.jks`，脚本会用 `keytool` 自动生成一个本地调试密钥（alias `volkeep`，store/key 口令 `android`，有效期很长）。它只适合自己测试和侧载，不适合发布到应用商店。

- **不要删除或覆盖 `build/volkeep.jks`**，建议把它备份到仓库之外的安全位置。其它中间文件删了没事，但密钥丢了就无法覆盖升级：只能先卸载旧版（会丢失该应用的私有设置）再装新版。
- 别人拿到你的源码，第一次构建会生成**他自己的**密钥，能正常构建和安装，但他的 APK 不能直接覆盖安装你签名的 APK，需要先卸载。这是 Android 的正常机制。
- 想用自己的发布密钥时，两个脚本都会读取以下环境变量（不设置则用上面的本地调试密钥）：

  | 环境变量 | 含义 | 默认 |
  |---|---|---|
  | `VOLKEEP_KEYSTORE` | keystore 文件路径 | `build/volkeep.jks` |
  | `VOLKEEP_STORE_PASS` | keystore / key 口令 | `android` |
  | `VOLKEEP_KEY_ALIAS` | 密钥别名 | `volkeep` |


</details>

## 注意

- 该自动化针对 HarmonyOS 4.2 的 SystemUI 弹窗实现，若系统大版本升级改变了对话框界面，可能需要调整。

## License

MIT Licensed.  
# DarkRoom 暗房 · 松下 LUMIX 相机工作台（Android）

> 完整源码 + 移植资料。给「想把它搬到 iOS / 鸿蒙 / 别的平台」的人或 AI 用。
> 仓库里是 Android 工程本体（无构建产物、无签名材料），附使用教程、协议要点与逐轮交付记录。

这个仓库是给「要把 DarkRoom 搬到别的平台（iOS / HarmonyOS / 其它）」的人或 AI 用的。
里面是 Android 工程的完整源码、可以直接复用的纯 Java 核心、5 个 ONNX 模型、使用教程、
UI 规范、逐轮交付记录，以及一份已经在 HarmonyOS 上跑通同一套相机协议的参考实现。

## 目录

| 路径 | 内容 |
| --- | --- |
| `src/` | 全部 Java 源码（106 个文件，0.5.61） |
| `res/`、`AndroidManifest.xml` | Android 资源与清单（桌面图标是矢量 XML） |
| `assets/fish/*.onnx` | 5 个模型：yunet / selfie_seg / rtmpose_s / face_landmarks / depth_da2 |
| `libs/` | `onnxruntime.jar`、`zxing-core.jar`（Android 依赖） |
| `lib/arm64-v8a/` | Android 原生库（`libonnxruntime.so` 等）—— **换平台时不要用**，见移植指南 |
| `tests/` | 纯 Java 单测 13 个（含 org.json 替身），PC 上直接 `javac` + `java` 就能跑 |
| `tools/` | `check.ps1`（只编译不打包）、图标 / 开屏生成脚本 |
| `docs/01-使用教程.md` | 给使用者看的教程（13 节 + 常见问题） |
| `docs/02-移植指南.md` | **给移植者看**：模块地图、哪些能直接复用、哪些必须重写、建议顺序 |
| `docs/03-协议要点.md` | 相机连接 / 取景 / 参数 协议要点（含取值编码表） |
| `docs/reference-pixelshop/` | 第三方 HarmonyOS 实现 + 协议报告（Pixelshop，供参考对照） |
| `docs/UI规范.md` | 配色 / 间距 / 圆角 / 最小可点尺寸等界面数值规范 |
| `docs/交付说明.md` | 0.5.44 → 0.5.55 逐轮改了什么、验证到什么程度、已知缺口 |
| `docs/04-更新记录-0.5.56至0.5.60.md` | 0.5.56 → 0.5.60 五轮的改动、为什么改、验证到哪一步 |
| `docs/UI预览.html`、`docs/preview-*.png` | 界面预览页，以及图标 / 开屏预览图 |
| `build.ps1`、`build-lh.ps1` | 构建脚本（**已脱敏**，不含任何签名密钥与口令） |
| `THIRD_PARTY_NOTICES.md`、`licenses/` | 第三方组件（ONNX Runtime / ZXing）与模型许可声明、许可证原文 |
| `assets/fish/MODEL_LICENSE.md` | 5 个 ONNX 模型的来源、转换方式与许可 |
| `assets/licenses/` | 许可证原文（随 APK 分发，用户可在 设置 › 关于 › 开源许可 里查看） |
| `LICENSE` | 本项目许可（MIT） |


## 三句话版本

1. 这是一个「松下 LUMIX 相机的遥控 + 实时取景 + 本机修图」App：BLE 配网 → Wi-Fi / Lab 会话 →
   DTLS 1.2 取景流 → 参数读写 → 下载机身照片 → 本机修图（HDR 多帧 / 人像精修 / 调色曲线 / LUT）。
2. 真正难移植的只有三块：**DTLS 1.2 取景客户端**、**相机 HTTP + BLE 协议**、**ONNX 推理**。
   其余（参数解码表、Q0 元数据解析、分片重组、HDR 融合、曲线、磨皮数学）都是纯 Java 数值代码，可以逐行照抄。
3. 界面是纯代码搭的（没有 XML 布局），用自研 `Ui` / `M3` 组件库 —— 移植时按目标平台的布局体系重写，
   但配色、间距、圆角、最小可点尺寸这些**数值规范**在 `docs/UI规范.md` 里，可以照搬。

## 给 AI 的建议顺序

1. 先读 `docs/02-移植指南.md` 的「模块地图」与「可直接复用清单」。
2. 再读 `docs/03-协议要点.md`；需要细节时对照两处实现：
   我们自己的在 `src/com/fish/lumixhub/wifi/`，HarmonyOS 版在 `docs/reference-pixelshop/LumixControlService.ets`。
3. 跑一遍 `tests/` 里的纯 Java 单测，确认你复用的部分行为一致（跑法见移植指南）。
4. 界面按 `docs/01-使用教程.md` 的功能清单逐页实现。

## 重建 Android 包（可选）

```powershell
$env:ANDROID_HOME = <你的 Android SDK 路径>
$env:JAVA_HOME   = <JDK 11 或更高>
$env:LH_KEYSTORE = <你自己的 keystore>
$env:LH_KS_PASS  = <keystore 口令>
$env:LH_KEY_PASS = <key 口令>
$env:LH_KEY_ALIAS= <alias>
powershell -ExecutionPolicy Bypass -File .\build.ps1
```

本包**不含**签名密钥与口令；`build.ps1` 的签名步骤已改成从环境变量读（`apksigner` 的 `env:` 形式，
口令不进进程参数）。没有自己的 keystore 时可以先用 `tools/check.ps1` 只做编译校验。

## 已知限制（照抄自交付说明）

- 开发环境没有相机：参数条读数、触屏对焦四帧节奏都只过了纯 Java 单测（合成数据），**没有真机验证**。
- 对焦模式 / AF 模式 / 驱动模式没有官方标签表，界面显示「未识别」，没有猜。
- 快门 / 光圈的当前读数来自 Q0 元数据（APEX×256），与候选值编码可能不同：读数是准的，但拨杆高亮可能落不到对应项。
- `lib/arm64-v8a/` 是 Android 专用原生库，移植时请换成目标平台的 ONNX 运行时。

## 许可证

MIT（见 [LICENSE](LICENSE)）。可自由使用、修改、二次分发，移植到别的平台不需要额外授权。

## 仓库里没有什么

- 没有构建产物（`build/`、`*.apk`、`*.idsig`）—— 想装自己按下面编译
- 没有签名材料（keystore / 口令）—— 用你自己的
- 没有运行日志与个人数据

`assets/fish/*.onnx` 是 5 个模型（约 70 MB，直接放在仓库里；单个文件都小于 GitHub 100 MB 限制）。

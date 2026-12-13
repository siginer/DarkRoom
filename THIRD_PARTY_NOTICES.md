# 第三方组件与许可声明

DarkRoom（暗房）自身的源码采用 MIT 许可（见仓库根目录 [LICENSE](../LICENSE)）。
本仓库内还包含以下第三方组件，它们**各自保留其原有许可**，不适用本仓库的 MIT 许可。

## 1. ONNX Runtime（Microsoft）

| 位置 | 内容 |
| --- | --- |
| `libs/onnxruntime.jar` | ONNX Runtime Java API |
| `lib/arm64-v8a/libonnxruntime.so` | ONNX Runtime 原生库 |
| `lib/arm64-v8a/libonnxruntime4j_jni.so` | ONNX Runtime JNI 桥接库 |

许可：MIT，© Microsoft Corporation。完整文本见 [licenses/ONNX_RUNTIME_LICENSE.txt](licenses/ONNX_RUNTIME_LICENSE.txt)。

## 2. ZXing Core（Google）

| 位置 | 内容 |
| --- | --- |
| `libs/zxing-core.jar` | 二维码/条码编解码核心库（用于扫相机 Wi-Fi 二维码） |

许可：Apache License 2.0。完整文本见 [licenses/APACHE-2.0.txt](licenses/APACHE-2.0.txt)。
该 jar 内没有附带 LICENSE 文件，此处补上原文以满足 Apache-2.0 的「保留声明」要求。

## 3. AI 模型

5 个 ONNX 模型的来源、转换方式与许可逐个列在 [assets/fish/MODEL_LICENSE.md](assets/fish/MODEL_LICENSE.md)。

## 4. 协议文档的参考来源

`docs/reference-pixelshop/protocol-reports/01-panasonic-lumix-lab.md` 是本项目自己撰写的
LUMIX Lab 协议报告，事实与推断均来自对公开仓库
[PixelStudioforEveryone/Pixelshop](https://github.com/PixelStudioforEveryone/Pixelshop)
的代码阅读与实机抓包，**只引用事实与行号，未复制其源码**。
该报告原为内部对照用途；本仓库只保留报告本身，不包含对方的代码文件。

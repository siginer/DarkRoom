# 模型来源与许可

本目录 5 个模型全部来自公开模型仓库，逐个记录如下（与源码注释中的说明一致）。

| 文件 | 模型 | 出处 | 许可 |
| --- | --- | --- | --- |
| `yunet.onnx` | YuNet 人脸检测 | OpenCV Zoo（OpenCV 4.x 官方模型仓库） | MIT（随 OpenCV 主许可） |
| `selfie_seg.onnx` | MediaPipe Selfie Segmentation | onnx-community/mediapipe_selfie_segmentation（官方已发布 ONNX） | Apache-2.0 |
| `face_landmarks.onnx` | MediaPipe Face Landmarker 的 `face_landmarks_detector.tflite`，478 点 | Google MediaPipe，用 tflite2onnx 0.4.1 转 ONNX（opset 11，float32） | Apache-2.0 |
| `depth_da2.onnx` | Depth Anything V2 **Small**（quant，26 MB） | Depth Anything V2 官方仓库 | Apache-2.0 |
| `rtmpose_s.onnx` | RTMPose-s（17 关键点） | OpenMMLab MMPose 模型库 | Apache-2.0 |

## 注意事项

- **Depth Anything V2 的许可按模型尺寸不同**：Small 为 Apache-2.0，而
  Base / Large / Giant 为 CC-BY-NC-4.0（**非商业**）。本仓库只使用 **Small**，
  因此不涉及非商业限制。替换模型时务必不要换成 Large/Giant。
- MediaPipe 的两个模型为 Apache-2.0；MediaPipe Tasks 本身亦为 Apache-2.0。
- 若后续替换任何模型，请同步更新本文件，并在提交信息里写明来源与版本。

## 转换工具

`tflite2onnx` 0.4.1 — Apache-2.0（仅用于生成 `face_landmarks.onnx`，不随仓库分发）。

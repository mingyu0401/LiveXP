# LiveXP

<p align="center">
  <img src="assets/readme-cover.png" width="960" alt="LiveXP · 让 QQ 实况照片动起来">
</p>

<p align="center">
  <strong>让 QQ 实况照片动起来</strong><br>
  免费开源的第三方 Xposed / LSPosed 模块，适用于 QQ NT。
</p>

<p align="center">
  <a href="https://github.com/mingyu0401/LiveXP/releases/latest"><strong>下载最新版本</strong></a> ·
  <a href="https://modules.lsposed.org/module/io.github.mingyu0401.livexp"><strong>LSPosed 模块页</strong></a> ·
  <a href="https://github.com/mingyu0401/LiveXP">GitHub Star ⭐</a>
</p>

<p align="center">v1.78 (95) · AGPL-3.0 · By 明雨</p>

<details>
<summary><img src="assets/qq-group.svg" alt="QQ群 · 展开复制群号" height="32"></summary>

点击群号右侧的复制按钮。

```text
923820659
```

</details>


## 功能介绍

| 功能 | 体验 |
| --- | --- |
| 实况识别 | 聊天气泡右上角显示点环角标，多图消息逐张识别 |
| 原片播放 | 点开即可播放内嵌视频，播完回到原图，点击点环可重播 |
| 翻页续播 | 左右翻页自动播放下一张实况图，拖动即停播 |
| 实况转 MP4 | 主动勾选后发送原始内嵌视频，不重新编码、不拼接、保持原始时长 |
| 自定义外显 | 转发图片时自定义 QQ 主页会话预览文案，减少奇怪外显带来的尴尬 |

<p align="center">
  <img src="assets/live-badge.jpg" width="28%" alt="实况角标">
  <img src="assets/live-play.gif" width="28%" alt="实况播放">
  <img src="assets/live-to-mp4.jpg" width="28%" alt="实况转 MP4">
</p>
<p align="center"><sub>实况角标　·　原片播放　·　实况转 MP4 发送</sub></p>

## 安装与使用

1. 从 [GitHub Releases](https://github.com/mingyu0401/LiveXP/releases/latest) 或 [LSPosed 模块页](https://modules.lsposed.org/module/io.github.mingyu0401.livexp) 安装 LiveXP。
2. 在已启用的 LSPosed 环境中启用模块，勾选 QQ（`com.tencent.mobileqq`）作用域，然后重启 QQ。
3. 在 QQ 中发送或接收实况照片**原图**，点开带点环角标的图片即可观看动态。
4. 进入 **QQ 设置 → LiveXP 模块** 调整功能开关、检测阈值和外显文字。

> [!IMPORTANT]
> 请在 QQ 内勾选原图发送实况照片，避免压缩，也不要通过系统「分享」发送，以免实况数据丢失。
>
> 因图片属性及 QQ 发送链路差异，苹果、鸿蒙设备的实况照片及 vivo 双文件实况目前暂不支持识别。vivo 单文件仅有本机测试记录，具体兼容性见下文。

模块现用包名为 `io.github.mingyu0401.livexp`。从旧包名 `com.livexp.qq` 迁移时，建议卸载旧版本并重新勾选 QQ 作用域。

## 实况转 MP4

在 QQ 半屏相册的单图预览页，点击底部「原图」右侧的「实况转MP4」，等待转换完成后点击发送。

- 实况图：发送原始内嵌视频，接收方收到标准 MP4。
- 未勾选、非实况图、解析失败或尚未完成：按正常图片发送流程处理。
- 本次选择会话结束后，勾选状态自动复位。

> [!WARNING]
> 建议通过半屏相册面板发送。全屏图库直接发送当前可能仍发出压缩图片，且可能出现不影响实际发送清单的异常选中角标。

## 转发图片外显

默认外显为 `[图片]`，可在 QQ 设置 → LiveXP 模块 → 转发图片外显中修改并保存，例如 `[图test]`。可减少原图出现 `[我喜欢你]` 等奇怪会话预览造成的尴尬。关闭开关即可恢复 QQ 原生转发逻辑。

<p align="center"><img src="coolapk_post/01-forward-summary-poster.png" width="640" alt="转发图片外显示例"></p>

## 模块设置

三个功能开关默认开启：实况图片解析、实况转MP4发送、转发图片外显。

| 检测阈值 | 数值 |
| --- | --- |
| 默认值 | 300KB（推荐） |
| 可调范围 | 100KB–10MB |
| 步进 | 100KB |

文件大小达到阈值才会进入扫描。松手即保存，下次检测立即生效。阈值越低，扫描的文件越多，CPU 占用与耗电也可能增加，建议保持默认值。

独立 App 也可查看激活状态、运行日志并修改阈值与外显。

<p align="center"><img src="assets/livexp-about.gif" width="300" alt="LiveXP 模块设置"></p>

## 兼容性

| 测试情况 | 机型或格式 |
| --- | --- |
| 实机验证通过 | OPPO、小米 |
| 仅本机测试通过 | 荣耀、魅族、三星、vivo 单文件、谷歌原生 |
| 暂不支持识别 | 苹果、鸿蒙（华为）、vivo 双文件实况 |

其他机型与 QQ 版本以实际效果为准。可使用 [OPPO 实况样例](samples/oppo/) 体验。

已验证环境为 KSU + LSPosed 2.2.1 (7925) + Android 17 (arm64)，QQ 9.2.66 / 9.3.70 / 9.3.75 测试通过。

已知问题包括全屏图库发送兼容性，以及部分 HDR 实况图播放初期可能出现亮度变化。

## 反馈与构建

反馈问题时请尽量附上复现步骤、视频或动图，以及模块日志：

```text
/storage/emulated/0/Android/data/com.tencent.mobileqq/LiveXP/livexp.log
```

仅受理 LSPosed 环境下的问题。构建需要 JDK 17+（实测 Android Studio JBR 21）及 Android SDK 36。

## 致谢与开源说明

感谢 Qoder、deepseek-v4.1-flash、glm-5.3-flash、qwen-3.8-flash、[QAuxiliary](https://github.com/cinit/QAuxiliary)、FUNBOX、[LSPosed](https://github.com/LSPosed/LSPosed)、[XposedBridge](https://github.com/rovo89/XposedBridge)、[AndroidX](https://github.com/androidx/androidx) 和群友们。完整清单可见模块关于页。

本项目以 [AGPL-3.0](LICENSE) 协议开源，Copyright (C) 2026 明雨 (mingyu0401)。分发或修改后的版本需遵守协议并提供源码。请遵守法律法规，勿倒卖。

## 赞助

所有功能均免费，自愿赞赏，不影响正常使用。详见 [DONATE.md](DONATE.md)。

<img src="assets/donate-qr.webp" width="240" alt="明雨的赞赏码">

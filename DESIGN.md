# 剪贴匣产品设计

## 主要流程

同一份历史由 NAS 保存，设备可以从中取回内容，也可以向其中添加内容。工作区用于个人常用设备。网页是核心业务入口，包含同步历史、发送、搜索、收藏、删除、设备配对与撤销。Mac 菜单栏处理高频操作，并提供独立的自动上传开关。两台设备同时复制时各自新增记录，服务按接受顺序排列。设备只在用户明确点击记录时才改写系统剪贴板。

## 产品参考

| 产品 | 可借鉴的功能 | 剪贴匣设计 |
| --- | --- | --- |
| [Maccy](https://maccy.at/documentation/) | macOS 菜单栏、历史搜索、隐藏剪贴板类型过滤 | 首版菜单栏、搜索、过滤。下阶段增加全局热键、忽略指定应用、暂停一段时间 |
| [SyncClipboard](https://github.com/Jeric-X/SyncClipboard) | 自托管服务器、桌面客户端、Android 客户端与 iOS 快捷指令 | NAS 部署、统一 Web/API。下一阶段评估协议互通，需独立核对认证、历史、内容类型与密钥模型 |
| [KDE Connect](https://apps.kde.org/kdeconnect/) | 设备间共享剪贴板及主动发送 | 设备识别、单独撤销，后续加入选定设备接收与手机分享入口 |
| [CopyQ](https://copyq.readthedocs.io/en/latest/known-issues.html) | 丰富历史工作流，以及按桌面环境处理 Wayland 限制 | 收藏与搜索先落地，Linux 按环境验收后台监听，再决定是否开放自动同步 |

## 平台矩阵

| 平台 | 首版入口 | 后续原生能力 |
| --- | --- | --- |
| macOS | 菜单栏，纯文本上传与取回，授权后可选择自动上传 | 热键搜索、过滤源应用、离线历史、登录启动。按 Apple 剪贴板权限状态提供反馈。[AppKit 更新](https://developer.apple.com/documentation/updates/appkit) |
| iOS / iPadOS | Safari 网页或添加到主屏幕，主动粘贴与复制 | 快捷指令收发，原生分享扩展和用户主动的粘贴控件。[UIPasteControl](https://developer.apple.com/documentation/uikit/uipastecontrol) |
| Android | 原生应用前台发送、系统分享、历史和复制；兼有 Chrome 网页入口 | 快捷设置入口及实际设备验收。Android 10 起读取剪贴板受前台或默认输入法限制。[Android 兼容定义](https://source.android.com/docs/compatibility/10/android-10-cdd) |
| Windows | 浏览器 | 托盘客户端、主动回填、按用户设置监听剪贴板事件。[Windows 剪贴板监听 API](https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-addclipboardformatlistener) |
| Linux | 浏览器 | 分别验证 X11、Wayland/KDE、Wayland/GNOME。环境缺少合适协议时保留主动收发。[CopyQ 的 Wayland 兼容性](https://copyq.readthedocs.io/en/latest/known-issues.html) |

所有现代浏览器使用 HTTPS 私网入口。浏览器读写需要安全上下文和用户操作，各引擎提示不同。网页在权限受限时使用系统复制、粘贴菜单。[Clipboard API](https://developer.mozilla.org/en-US/docs/Web/API/Clipboard_API)

## 首版实现

- SwiftUI 菜单栏和 AppKit 剪贴板。用剪贴板版本号识别变化和本应用的写入，避免取回后再次上传。自动上传默认关闭。后台采集受 macOS 许可控制。
- NAS 上运行 Flask、Waitress、SQLite 与响应式网页。每个设备由独立随机令牌访问列表和提交；管理员通过网页会话上传、收藏、删除及撤销设备。
- 提交以设备与条目 UUID 作幂等键。网络重试沿用 UUID。删除后的记录在收据有效期内不会被同一重试复活。第一版以 4 秒可见页面轮询刷新完整短历史，易于在新设备和重连时恢复，有条数与内容上限。
- 网页与 NAS 之间可使用私网 HTTPS 或 SSH 加密转发。服务端加密保存正文。正式向更多设备开放之前，评估端到端加密的设备信任、恢复钥匙与撤销后的换钥，并实现客户端解密后搜索。NAS 只应存密文和必要元数据，浏览器也作为独立密钥设备管理。

## 分阶段验收

1. **文本试点**。Mac 发送时间戳文本，网页看见原文。网页粘贴多行 Unicode，Mac 选中后读回完全一致。模拟断网后恢复会补发一次。撤销令牌后设备停止访问。网页断线、浏览器权限拒绝、双端同时提交均有可辨识行为。
2. **私网入口与移动端**。为手机提供同一 HTTPS 地址。分别在 iOS Safari 和 Android Chrome 实测粘贴、复制、访问锁定和恢复。提供 iOS 快捷指令及 Android 分享目标，再验每类入口单独权限和撤销。
3. **桌面与内容类型**。新增 Windows 托盘、Linux 按桌面环境适配。加入图片、富文本前先定义格式、大小、缩略图、恶意内容处理与留存机制。文件作为明确发送的附件。实现相册/文件选择来源，目标设备决定何时下载。
4. **可靠性**。增量游标、离线加密队列、删除事件、推送提示、关键设备端到端加密。按真实历史体量验证备份恢复、加密密钥迁移和低空间告警。

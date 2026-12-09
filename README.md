# 剪贴匣

面向个人设备的自托管剪贴板。一个 NAS 工作区连接 macOS 菜单栏客户端和响应式网页。复制到任一入口的文本加入共享历史，其他设备选中一条即可复制到自己的系统剪贴板。

## 0.1 试用

1. 打开工作区网页，用首次初始化生成的工作区密钥登录。
2. 网页在「发送到剪贴匣」粘贴或输入文本，再点「发送」。在同步历史点「复制」即可取回。历史支持搜索、收藏和删除。
3. 在网页「连接设备」生成 Mac 专用令牌。打开 macOS 菜单栏的剪贴板图标，填工作区地址和令牌，点「连接」。
4. Mac 点「发送当前剪贴板」上传。在历史中点一项将它写入 Mac 剪贴板。可单独开启「自动上传复制的文字」，每次应用重启恢复为关闭。
5. Android 可安装下面的原生客户端，也可和 iPhone/iPad、Windows、Linux 一样使用网页。浏览器不支持剪贴板按钮时，可长按或使用系统菜单粘贴、复制。

菜单栏接收历史，只有用户选择条目才会写入系统剪贴板。客户端跳过带隐藏、临时或文件标记的剪贴板，也能手动关闭自动上传。剪贴板中未标记的敏感文字仍可能被自动上传。第一版支持每条最多 64 KiB UTF-8 文本。断线重试队列保存在应用内存，退出会清除队列。

同一份完整文本再次发送时会刷新原记录的最近复制时间及来源，保留收藏和首次记录时间。网页和 Mac 手动发送会提示合并结果，Mac 自动上传不弹提示。网页按最近复制时间排序，「收藏优先」在收藏和普通记录内各自按最新排序。从 Mac 历史复制内容回系统剪贴板不会再次上传。普通历史的 7 天留存从该条最近复制的时间起算。

## 本机预览与构建

在项目根目录执行，预览数据库放在临时私密目录。

```sh
python3 -m venv .venv
.venv/bin/pip install -r server/requirements.txt
export CLIP_DATA="$(mktemp -d)"
.venv/bin/python server/app.py init
.venv/bin/python server/app.py serve
```

打开 [本机网页](http://127.0.0.1:18792)。另开一个终端运行 `./macos/build.sh`，生成 `dist/剪贴匣.app`。应用支持 macOS 14 起，按当前主机架构构建，使用本机临时签名。正式分发需单独完成签名、公证和目标系统验收。

## NAS

- Docker Compose，独立工作目录与 `data/`。先创建 `data/`，将目录属主设为 UID/GID 10001，权限设为 0700。首次使用 `docker compose build`、`docker compose run --rm clipboard init` 和 `docker compose up -d`。初始化命令只执行一次，并在安全终端中运行。输出是工作区密钥，只保存到凭据库。
- 服务默认映射到宿主机 `127.0.0.1:18792`。SSH 本机转发可使用同一回环 URL。接入内网/VPN 的 HTTPS 反代时，将 `CLIP_ORIGIN` 改为用户实际访问的完整 HTTPS 源（含非默认端口），并重建容器。一个实例使用一个规范源。保留现有 NAS TLS 配置及访问边界，源站端口保持回环。
- 用 `docker compose ps` 和 `curl -fsS http://127.0.0.1:18792/healthz` 检查状态。检查网页登录、Mac 双向文本、撤销令牌、服务重启后的历史。停止试点可用 `docker compose stop`，保留 `data/`。更新前用 SQLite 在线备份，连同独立凭据文件安全保存。恢复时先停止本服务，再恢复相配套的数据和配置。
- 普通历史保留 7 天且最多 300 条，收藏最多 100 条。在查询/提交时执行淘汰。长时间无服务访问的部署可调用容器内 `flask --app app:create_app prune`，应接入 NAS 现有清理机制。重试收据留存 30 天，仅保存设备标识、条目 ID 和时间。令牌可在网页撤销。
- 内容加密落库，SQLite 保留设备名称、时间等索引元数据。加密密钥位于同一私有数据目录，NAS 管理员与同权备份可解密。访问密钥和设备令牌均以高熵随机值生成，服务只存其摘要。客户端设备令牌放在 macOS 钥匙串。网页会话有效 12 小时。

[产品与跨平台设计](DESIGN.md)

## GitHub Actions

打开仓库的 Actions，选择 **Cross-platform build**。推送到默认分支和拉取请求也会触发验证。

| 平台 | 构建或验证 |
| --- | --- |
| macOS 14+ | Apple 芯片和 Intel 的菜单栏应用 ZIP，各附 SHA-256。使用临时签名。 |
| Linux / NAS | amd64、arm64 容器归档，各附 SHA-256。用 `docker load -i <归档路径>` 载入。 |
| Windows、Linux、macOS 网页 | 在相应系统上的 Chromium 或 WebKit 运行网页登录、历史、去重和排序验证。 |
| Android、iPhone 网页 | Chromium 的 Pixel 和 WebKit 的 iPhone 页面配置。实际手机的系统剪贴板行为需要真机验证。 |
| Android 8.0+ 应用 | 独立的 Android client 工作流构建 APK，并在 Android 模拟器验收。签名试用包从 Releases 下载。 |

构建结果在每次运行的 **Artifacts** 下下载。容器打包已有网页，Windows、Linux 和 iOS 可直接浏览器访问。

## Android 原生客户端

在 [GitHub Releases](https://github.com/abxian/clipboard-vault/releases) 下载剪贴匣 Android APK（Android 8.0 或更新版本）。打开网页「连接设备」生成设备令牌，在应用里输入工作区 HTTPS 地址和令牌。

应用提供历史、即时搜索、排序和复制，并可在前台读取剪贴板或通过系统分享接收文字。发送由用户确认，设备令牌由 Android Keystore 加密保存。开启「自动上传剪贴板」后，应用获得焦点时读取当前文字，并监听前台剪贴板变化。选项默认关闭，切换工作区后需要重新启用。系统标记为敏感的内容、图片、以及从剪贴匣历史复制出的文字会跳过自动上传。历史显示最近上传设备，连接时请给每台手机单独命名。搜索即时匹配正文或设备名。Android 10 及以上限制普通应用后台读取剪贴板。

开发构建需要 JDK 17、Gradle 8.13 和 Android SDK 36。从项目根运行 `gradle -p android :app:assembleDebug`，或在 Android Studio 打开 `android/`。独立的 **Android client** Actions 负责构建、Lint 和模拟器验收。

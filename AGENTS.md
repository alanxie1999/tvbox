# TVBox 仓库协作说明（alanxie1999 Fork）

## 仓库与上游

- 本仓库为 [alanxie1999/tvbox](https://github.com/alanxie1999/tvbox)，Fork 自上游 [ZxxXinI/tvbox](https://github.com/ZxxXinI/tvbox)。
- 同步上游更新时先合并上游 `main`，注意保留本仓库的更新链路改动：`AppUpdateRepository.kt` 的 `UPDATE_MANIFEST_URL`、`update.json` 的 `apkUrl`、README 的发行版链接，不要被上游的 Gitee 地址覆盖。

## 更新链路

- 双 flavor 共用代码：`tv`（包名 `com.tvbox.app`，更新清单 `update.json`）与 `mobile`（包名 `com.tvbox.mobile`，版本独立，更新清单 `update-mobile.json`，Release 标签 `mobile-vX.Y.Z`）；清单地址由 flavor 的 `BuildConfig.UPDATE_MANIFEST_URL` 区分，不要串版。构建任务分别为 `assembleTvRelease` / `assembleMobileRelease`。
- App 检查更新的清单地址：TV 版 `https://raw.githubusercontent.com/alanxie1999/tvbox/main/update.json`，手机版 `https://raw.githubusercontent.com/alanxie1999/tvbox/main/update-mobile.json`
- 清单里的 `apkUrl` 指向本仓库 GitHub Releases 的对应版本附件。
- 发布新版顺序：升版本号与 CHANGELOG → 本地构建并用自己的正式证书签名 → 打 tag 并在 GitHub Releases 上传 APK 与 `update.json` → 匿名下载核对大小和 SHA-256 → 最后更新 main 分支的 `update.json` 激活 OTA。
- 签名证书必须始终使用同一份自己的正式证书；与上游作者的包签名不同，不能覆盖安装上游版本，需先卸载。

## 影视源清单更新

- 默认影视源清单从指定 JSON 地址更新，不再使用签名源目录；默认地址为 `AppSettings.kt` 的 `DEFAULT_VIDEO_SOURCE_UPDATE_URL`，用户可在设置里修改。
- JSON 结构为 `{revision, sources: [{id, name, baseUrls}]}`，托管在自己的 Cloudflare Worker 上；改源时直接改 Worker 上的 JSON 即可，App 每 24 小时带 ETag 检查一次，没变化用本地缓存，内容变化才替换；设置里「立即更新影视源」可绕过 24 小时窗口立即拉取并生效，并显示上次检查时间与结果。手改 JSON 可以不改 revision，以内容是否变化为准。
- 内置清单在 `app/src/main/resources/tvbox/default-video-sources.json`，与远程 JSON 保持一致；红牛、魔都、新浪、巨量在代码里过滤，远程清单带回来也会被滤掉。

## 电视源清单更新

- 默认电视直播清单与影视源同一套机制：从 `AppSettings.kt` 的 `DEFAULT_LIVE_SOURCE_UPDATE_URL`（默认 tv.tvv.ddns.ge）拉取 m3u/txt 清单，用户可在设置 → 电视源修改地址；每 24 小时带 ETag 检查，没变化用缓存，「立即更新电视源」绕过窗口并显示状态。拉取/解析失败依次用缓存与 `LiveRepository.kt` 的内置兜底源。
- 影视源默认地址为 mv.tvv.ddns.ge；旧默认（tv.tvv.ddns.ge / cc.cd / workers.dev）自动迁移。

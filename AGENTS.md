# TVBox 仓库协作说明（alanxie1999 Fork）

## 仓库与上游

- 本仓库为 [alanxie1999/tvbox](https://github.com/alanxie1999/tvbox)，Fork 自上游 [ZxxXinI/tvbox](https://github.com/ZxxXinI/tvbox)。
- 同步上游更新时先合并上游 `main`，注意保留本仓库的更新链路改动：`AppUpdateRepository.kt` 的 `UPDATE_MANIFEST_URL`、`update.json` 的 `apkUrl`、README 的发行版链接，不要被上游的 Gitee 地址覆盖。

## 更新链路

- App 检查更新的清单地址：`https://raw.githubusercontent.com/alanxie1999/tvbox/main/update.json`
- 清单里的 `apkUrl` 指向本仓库 GitHub Releases 的对应版本附件。
- 发布新版顺序：升版本号与 CHANGELOG → 本地构建并用自己的正式证书签名 → 打 tag 并在 GitHub Releases 上传 APK 与 `update.json` → 匿名下载核对大小和 SHA-256 → 最后更新 main 分支的 `update.json` 激活 OTA。
- 签名证书必须始终使用同一份自己的正式证书；与上游作者的包签名不同，不能覆盖安装上游版本，需先卸载。

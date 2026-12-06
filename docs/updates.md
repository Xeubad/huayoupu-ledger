# 更新机制

花有谱有三种拿新版本的方式，按"要不要网络"排序：离线导入、联网检查、以及直接把 APK 下到手机。前两种都在应用内完成判断与校验，系统只负责最后一步安装。

## 为什么不是"打开浏览器看看有没有新版"

旧流程把判断交给用户：版本号靠肉眼比、安装包靠手动找、装错了没有解释。这里要补的是**判断**这一环，而不是把浏览器的活儿搬进应用。

判断需要三件东西：当前版本号、线上版本号、以及"这个包是不是花有谱"。前两个来自 `versionCode` 和 `update.json`，最后一个来自 Android 自己的签名校验。

## versionCode 由版号推导

`app/build.gradle.kts` 里不再手写 `versionCode`：

```
versionCode = 次版本号 × 1_000_000 + 补丁号 × 1_000 + 自定义号（三位）
0.5.114-xeu-V1.0.0  →  5 × 1_000_000 + 114 × 1_000 + 100  =  5 114 100
```

手写数字的问题是忘改时**没有任何报错**：安装包照样能构建，线上用户永远收不到更新。推导之后，只要 `officialVersion` 或 `xeuVersion` 动过，`versionCode` 必然单调增长。

## update.json：一个不消耗配额的静态清单

发布时 CI 把清单放在 release 资源里，固定路径：

```
https://github.com/Xeubad/huayoupu-ledger/releases/latest/download/update.json
```

`releases/latest/download/<file>` 会 302 到最新 tag 下的同名资源，所以应用只做一次 GET，不需要 token，也不会碰 `api.github.com` 的限流。清单长这样：

```json
{
  "schema": "huayoupu.update",
  "channel": "stable",
  "package": "net.ankio.ledger",
  "versionCode": 5114100,
  "versionName": "0.5.114-xeu-V1.0.0",
  "tag": "v0.5.114-xeu-V1.0.0",
  "publishedAt": "2026-12-06T02:40:00Z",
  "minSdk": 30,
  "apk": {
    "url": "https://github.com/…/releases/download/v0.5.114-xeu-V1.0.0/Huayoupu-Ledger-0.5.114-xeu-V1.0.0-arm64-v8a.apk",
    "size": 30123456,
    "sha256": "…"
  },
  "notes": ["新增：应用内更新检查（可选联网构建）"]
}
```

生成它的是 `scripts/release-manifest.py`：

```bash
python3 scripts/release-manifest.py \
  --build-info ci-artifacts/build-info.json \
  --notes .github/RELEASE_NOTES.md \
  --out ci-artifacts/update.json
python3 scripts/release-manifest.py --check ci-artifacts/update.json
```

`--build-info` 模式下版本号、文件名、sha256 都从 CI 已有的 `build-info.json` 读，并且**重新计算一遍 APK 的 sha256 与它对账**；不一致就直接失败，避免发布一份指向错误字节的清单。`release.yml` 在发布前还会再核对一次 tag、versionCode、sha256、文件大小与下载地址，四者任一不符都不许发。

## 为什么不签清单

桌面更新器常见做法是用 Ed25519 给安装包签名、把公钥编进 App。Android 上这一步是多余的：系统安装器本来就要求升级包的签名证书与已装版本一致，否则 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。所以清单只需要 `sha256` 保证"下载的字节没被换掉"，真伪由系统兜住。

代价是：从别的证书签的包永远装不上——这正是我们要的。换证书发版会中断升级链，必须在发布说明里写清楚"先导出备份、卸载、再恢复"。

## 离线导入：不联网也能更

`我的 → 关于花有谱 → 导入更新包…`：

1. 选一个 APK。文件先复制进 `cache/updates/`，边复制边算 sha256。
2. 四道检查，全过才允许安装：
   - 包名必须是 `net.ankio.ledger`；
   - 签名证书集合必须与**当前已装版本自己**一致（不硬编码常量，换过证书会被准确拒绝）；
   - `versionCode` 必须高于当前；
   - `minSdk` 不能高于系统版本。
3. 通过后弹一张确认卡（新版本号、包大小、当前版本），确认后交给系统安装器。

拒绝时给的是原因，不是"失败"两个字：`这个包属于 com.example.x，不是花有谱`、`签名与当前版本不一致，系统不允许覆盖安装`、`版本 0.5.115 不高于当前的 0.5.114`。

## 联网检查：默认关闭

花有谱的定位是"不联网也能记账"，所以**本机默认构建不带 `INTERNET` 权限**；发布产物用联网构建，否则用户在自己的手机上永远查不到更新。两条构建的差别只有清单：

```bash
./gradlew :app:assembleDebug -PledgerOnlineUpdate=true
```

这个开关做两件事：把清单换成 `app/src/main/AndroidManifest-online.xml`（多出 `INTERNET` 与 `ACCESS_NETWORK_STATE`），并把 `BuildConfig.ONLINE_UPDATE` 置真——只有它为真时，"检查更新"入口和自动检查才会出现。

联网构建的行为：

- 启动十秒后自动查一次，之后隔 24 小时才再查；失败保持安静。
- 手动检查从「关于」进入，失败会说明是哪一步（`服务器返回 404`、`更新信息格式无效`、`网络请求失败`），并提供「打开发布页」。
- 「跳过这个版本」记住 `versionCode`，同一版不再提示。
- 下载走 `DownloadManager`（断点、通知都由系统管理），下载完**再算一遍 sha256**，与清单不一致就删掉并报错，绝不把未校验的文件递给安装器。

## 相关文件

| 文件 | 作用 |
| --- | --- |
| `app/build.gradle.kts` | versionCode 推导、`ledgerOnlineUpdate` 开关、`UPDATE_FEED` |
| `app/src/main/AndroidManifest.xml` | `REQUEST_INSTALL_PACKAGES`、FileProvider（`${applicationId}.updates`） |
| `app/src/main/AndroidManifest-online.xml` | 联网构建的清单（多 `INTERNET`） |
| `app/src/main/java/net/ankio/ledger/update/UpdateManifest.kt` | 清单解析与校验 |
| `…/UpdatePackage.kt` | 离线包四道检查、sha256、拉起系统安装器 |
| `…/UpdateChecker.kt` | 拉 `update.json`、跳过与节流状态 |
| `…/UpdateInstaller.kt` | `DownloadManager` 下载 + 校验 + 安装 |
| `app/src/main/java/net/ankio/ledger/ui/MainActivity.kt` | 「关于」里的入口、确认弹窗、下载完成回调 |
| `scripts/release-manifest.py` | 生成/校验 `update.json` |
| `scripts/tests/test_release_manifest.py` | 清单生成与 notes 解析的单元测试 |

## 设置行的形态（对齐 myMusic）

「我的」页里的入口按 myMusic 的 `ListRow` 结构排：图标 → 标题 → 灰色小字副标题，右侧箭头。版本号放在副标题位（`0.5.114-xeu-V1.0.0`），不再挤在行尾和箭头抢地方，行高 62px。

点这一行打开的是应用内「版本与更新」页（`MainActivity.showUpdates`），不是系统文件选择器：页内先说明这个构建联不联网，再给动作——

- 默认构建（无 `INTERNET`）：`导入更新包…`（主）/ `在浏览器打开发布页` / `关闭`
- 联网构建（`-PledgerOnlineUpdate=true`）：`检查更新`（主，附带上次检查时间）/ `导入下载好的安装包…` / `在浏览器打开发布页` / `关闭`

动作执行前会先 `dismiss()` 再通过 `onPageDismiss` 触发，避免内嵌页和系统选择器抢焦点。

## 发布产物为什么必须是联网构建

`app/build.gradle.kts` 用 `-PledgerOnlineUpdate=true` 在 `src/main/AndroidManifest-online.xml`（多 `INTERNET` + `ACCESS_NETWORK_STATE`）与默认清单之间切换。`.github/workflows/android.yml` 的 release 构建已固定加了这个参数，所以 Release 里那个 APK 带 `INTERNET`；本机 `./gradlew :app:assembleDebug` 仍是不带网络权限的离线包，方便验证「断网可用」。

两者都满足同一条约束：**只有用户点「检查更新」时才发一次请求**。进程启动与回到前台都不联网（`autoCheckForUpdates()` 已删除，`shouldCheckNow()` 不再被调用），`update.json` 只用于版本号与说明文字，不上传任何账单内容。

## feed 的现状

`https://github.com/Xeubad/huayoupu-ledger/releases/latest/download/update.json` 从 `v0.5.114-xeu-V1.0.0` 起存在（该资产原先缺失，2026-12-06 用 `scripts/release-manifest.py --build-info` 按已发布 APK 的 sha256/size 重新生成并补传）。那个 release 的 APK 是旧构建、`versionCode=120`，所以新构建（`5114100`）检查时会正确判为「已是最新」。

## 镜像与变体校验（2026-12）

- 主地址永远是 `BuildConfig.UPDATE_FEED`（GitHub 的 `releases/latest/download/update.json`）。主地址失败时才按 `BuildConfig.UPDATE_MIRRORS` 里的顺序试镜像，用 `-PledgerUpdateMirrors=https://…,https://…` 传入，默认留空——发布产物里不带任何第三方地址。
- 只保留主地址的错误信息往外抛：镜像挂了不代表官方地址挂了，界面上的提示不该被镜像误导。
- CI 的 `verify` job 新增「Check both manifest variants」：联网变体必须带 `INTERNET`、离线变体必须不带、两者都必须带 `REQUEST_INSTALL_PACKAGES`。清单切换一旦失效，这一步会直接红。

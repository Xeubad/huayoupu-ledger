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

## 源选择与超时（2026-12-07）

之前「检查更新慢、下载卡在准备连接」不是网络问题，是两处结构问题：检查阶段先串行打 `github.com`（3 秒预算烧完），再并发打镜像但用 `awaitAll()` 等最慢的一路；下载阶段按枚举顺序从 `ghfast.top` 开始试，而它在这两条网络下都连不上。设备实测：检查 9802ms 才落到「无法确认」，下载 12.3 秒才有第一个字节。

现在的规则：

- **顺序即健康度**。`UpdateSource` 的尝试顺序是 `gh.3w.pm → gh-proxy.org → gh-proxy.com → cors.isteed.cc → ghfast.top → github.com`，直连排最后（它 302 到 `release-assets.githubusercontent.com`，多一跳就吃掉整个预算）。`cors.isteed.cc` 常回 429，`ghfast.top` 实测连不上，只作兜底。
- **记住上次成功的源**。`SharedPreferences("fork_update").last_source` 存最近一次下载成功的 host，下次先试它；只在下一次下载真正成功后才更新，不会被一次偶然的成功带偏。
- **检查阶段并行竞速**。GitHub 与五个镜像同时发起，第一个「可判定」的结果即采用，其余 `cancel()`，总预算 `CHECK_TIMEOUT_MS = 3000`。判定语义分开：GitHub 能确认「已是最新」，镜像只能确认「有新版本」（缓存可能是旧的），镜像报出的版本不高于当前版本时不算证据，继续等下一个。实测 9802ms → **2740ms**。
- **下载阶段给首字节预算**。`FIRST_BYTE_TIMEOUT_MS = 8000`：8 秒内连不上并拿到第一个字节就换下一个源；拿到 200 后读超时放宽到 `STREAM_IDLE_TIMEOUT_MS = 15000`，整包速度由「20 秒内拿不到 1MB 即换源」兜底。进度面板会写「正在连接 gh.3w.pm…（1/6）」，不再是一句「准备连接…」。
- **每路仍只信自己的域名**。`UpdateSource.allows()` 限定 https、无 userinfo、端口 443、host ∈ {镜像自身, github.com, release-assets.githubusercontent.com, objects.githubusercontent.com}，代理跳转到别处一律拒绝；下载完成后照旧重算 SHA-256、核对包名/签名/versionCode 才交给系统安装器。

回归用 `app/src/test/java/net/ankio/ledger/ui/UpdateSourcesTest.kt` 覆盖：直连判定 Latest、首个镜像即采用（慢源不拖住结果）、镜像不能确认最新、全部挂死 4 秒内收尾、健康源命中即停并记住、记住的源优先、取消立即中止、跳转域名白名单。

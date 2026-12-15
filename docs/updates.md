# 更新机制

## 拾账稳定渠道（`asia.xeu.shizhang`）

从拾账 v2.0.0 首次升级时，从 v2.1.0 固定发行页手动下载安装。用系统文件管理器打开同包名、同 APK 签名的新版，并按系统提示确认覆盖安装。旧花有谱使用 `net.ankio.ledger`，两个应用可并存。拾账在线更新只信任 `shizhang-stable` 上通过内置公钥验签的清单，按清单下载固定标签下的 APK。

| 用途 | 地址 |
| --- | --- |
| 拾账稳定清单 | `https://github.com/Xeubad/huayoupu-ledger/raw/shizhang-stable/update.json` |
| 拾账正式 APK | `https://github.com/Xeubad/huayoupu-ledger/releases/download/<tag>/<asset>` |
| 旧花有谱清单 | `https://github.com/Xeubad/huayoupu-ledger/releases/latest/download/update.json` |
| 旧花有谱构建信息 | `https://github.com/Xeubad/huayoupu-ledger/releases/latest/download/build-info.json` |

拾账清单用独立 P-256 密钥对原始 UTF-8 载荷做 `SHA256withECDSA` 签名。信封的 `payload` 和 DER 格式的 `signature` 都用标准 Base64 编码。内置公钥是 `app/src/main/res/raw/shizhang_update_public.der`，格式为 X.509 SPKI DER。清单验证和 Android 安装签名是两项独立检查。

### 离线预检与本机签发

由 fork 的发布负责人在保管清单密钥的本机登录会话签发。先核对候选提交、正式 ARM64 产物的来源和构建验收记录，再从已核实的发布记录取得 APK SHA-256、版本名和版本码。APK 文件名须与固定版本 Release 的资产名一致。

拾账正式 APK 证书固定为 `039a20c3a707ee08811adabdf3ff989b25b681b1b0e54acee49b7f65f9788be1`。其来源是 fork 正式发布页 `v2.0.0` 的 ARM64 APK。先核对整包 SHA-256 `6deb0a058cb5be50715f467ef0e4a00cbada3b0e89c6961e7062c0b761e24228`，再用 Build Tools 35.0.0 的 `apksigner verify --verbose --print-certs` 验证并取得唯一签名证书。后续 `sign` 和 `dry-run` 都先对账 APK 哈希，再校验 APK 签名、唯一固定证书、包名和版本，拒绝调试与仅测试的 APK。证书轮换需要单独审查客户端升级链路和签发器中的信任配置。

生产入口使用 `/usr/bin/python3 -IB` 和发布机可信安装中的固定工具路径。Android Build Tools 路径是 `/opt/homebrew/share/android-commandlinetools/build-tools/35.0.0`，Java 路径是 `/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home/bin/java`，OpenSSL 路径是 `/opt/homebrew/opt/openssl@3/bin/openssl`。生产入口的 APK 证书、工具及仓库渠道均由代码固定。更换发布机时需审查代码中的工具路径。

`shizhang-stable` 已发布拾账 v2.1.0 的签名清单（序号 `1`，有效期至 `2027-12-15T16:09:45Z`）。在到期前完成续签和渠道回读验签。续签和发新版均使用 `--previous "$SHIZHANG_PREVIOUS"`，并将 `SHIZHANG_SEQUENCE` 设为大于发布记录最高值的整数。`SHIZHANG_PREVIOUS` 指向已核对为渠道当前头的本地清单。渠道暂停时使用最后公开清单的本地留档。基准清单允许过期，签名和载荷仍须验证通过。`SHIZHANG_EXPIRES_AT` 使用晚于当前时间的 UTC 秒精度时间（`YYYY-MM-DDTHH:mm:ssZ`）。沿用既有渠道的发布和交接都不可使用 `--first-release` 重置序号。

在仓库根目录先做离线预检。`SHIZHANG_RELEASE_NOTES` 指向 UTF-8 纯文本文件。其内容作为必填根字段 `releaseNotes` 签入清单，客户端按原文展示。说明须含非空白字符，最多 2000 个 UTF-16 代码单元，允许换行、回车和制表符，拒绝其余 C0/C1 控制字符及 DEL。`dry-run` 离线检查本地 APK、发布说明、序号和基准，输出已检查的字段与正式证书指纹。`assetPath` 由 `sign` 查询，因此离线预检无完整待签载荷。

```bash
/usr/bin/python3 -IB scripts/shizhang-update-manifest.py dry-run \
  --apk "$SHIZHANG_APK" --apk-sha256 "$SHIZHANG_APK_SHA256" \
  --version-name "$SHIZHANG_VERSION_NAME" --version-code "$SHIZHANG_VERSION_CODE" \
  --sequence "$SHIZHANG_SEQUENCE" --expires-at "$SHIZHANG_EXPIRES_AT" \
  --release-notes-file "$SHIZHANG_RELEASE_NOTES" \
  --previous "$SHIZHANG_PREVIOUS"
```

先公开 `v<versionName>` 标签下已核验的同名 APK，并独立对账公开资产的字节。获准签发后，解锁本机登录钥匙串、预检密钥副本，再将同一组发布参数传给 `sign`。输出路径须尚不存在。`SHIZHANG_OPENSSL` 仅供备份检查和离线验签使用。

`sign` 先复核本地 APK，再匿名 HTTPS 直连 `github.com` 请求同一仓库、同一固定标签和同名 APK，要求得到一个 `302` 和唯一的 `Location`。跳转须为 HTTPS，目标域限 `release-assets.githubusercontent.com` 或 `objects.githubusercontent.com`。签发器从跳转中提取原始绝对路径，按 `/github-production-release-asset[-<十六进制后缀>]/<数字仓库 ID>/<对象 ID>` 校验，并作为必填根字段 `assetPath` 签入载荷。完整跳转地址中的域名、查询参数和临时凭证不会进入清单及日志。签发器在收到响应标头后关闭连接，所有检查通过才调用清单密钥。应用直连下载时核对 CDN 跳转的原始路径是否与 `assetPath` 完全一致。

```bash
/usr/bin/python3 -IB scripts/shizhang_update_key.py check-backup \
  --openssl "$SHIZHANG_OPENSSL"

/usr/bin/python3 -IB scripts/shizhang-update-manifest.py sign \
  --apk "$SHIZHANG_APK" --apk-sha256 "$SHIZHANG_APK_SHA256" \
  --version-name "$SHIZHANG_VERSION_NAME" --version-code "$SHIZHANG_VERSION_CODE" \
  --sequence "$SHIZHANG_SEQUENCE" --expires-at "$SHIZHANG_EXPIRES_AT" \
  --release-notes-file "$SHIZHANG_RELEASE_NOTES" \
  --previous "$SHIZHANG_PREVIOUS" --output "$SHIZHANG_MANIFEST"

/usr/bin/python3 -IB scripts/shizhang-update-manifest.py verify "$SHIZHANG_MANIFEST" \
  --openssl "$SHIZHANG_OPENSSL" --previous "$SHIZHANG_PREVIOUS"
```

独立复核输出的标签、序号、版本、固定资产 URL、CDN 对象路径、大小、SHA-256 和发布说明。留档候选提交、正式证书指纹和已签信封。交接时核对渠道当前头、留档的最高已发序号、版本码、载荷 SHA-256 和到期时间，并确认接手人可使用原签名能力。

### 推进渠道与处理问题版本

自有 fork 只保留两种公开发行形态。拾账 `v2.1.0` 是当前唯一正式版，已设为 Latest，发行中已附上旧花有谱的两份兼容 JSON。所有历史发行标为预发行，保留原标签和附件供下载。下一次切换 Latest 时，按以下步骤先保留兼容文件的原字节，再晋升候选版本，并将原 Latest 转为预发行。

1. 获准发布后，将已核验的 APK 作为 `v<versionName>` 的同名资产公开。候选在晋升前标为预发行。已公开的版本标签和 APK 字节固定，修复使用新版本标签和资产。
2. 从固定标签 `v0.5.114-xeu-V1.0.8` 下载原始 [update.json](https://github.com/Xeubad/huayoupu-ledger/releases/download/v0.5.114-xeu-V1.0.8/update.json) 和 [build-info.json](https://github.com/Xeubad/huayoupu-ledger/releases/download/v0.5.114-xeu-V1.0.8/build-info.json)，按原文件名附到即将成为 Latest 的发行。先从候选的固定资产 URL 回读并对账 SHA-256，确认原字节一致，再切换 Latest。两个兼容文件不可重生成，也不可用拾账的同名文件替换。旧 APK、源码和校验文件继续使用旧标签的固定链接。
3. 从固定版本资产 URL 重新下载拾账 APK，独立核对实际字节数、SHA-256、包名、版本和 APK 签名，再生成并验签清单。确认待发布渠道头仍等于签发所用基准。将候选设为唯一正式版和 Latest，将原 Latest 转为预发行，再从两个旧 `releases/latest/download/` URL 回读并核对兼容文件的 SHA-256。
4. 兼容检查通过后，由一名发布负责人更新 `shizhang-stable` 分支根目录的 `update.json`。从固定清单入口回读并离线验签，核对发布记录中的载荷 SHA-256 和序号。真实网络和重定向验收应在获准发布时完成。
5. 发现问题版本时可先暂停提供渠道清单，保留最后公开的清单及最高序号。同版本续期使用原标签、原 CDN 对象路径和原 APK 字节，提高序号并延长有效期。版本有问题时发布更高 `versionCode`、更高序号的新修复包。低版本或低序号会被客户端拒绝，同一序号只接受相同载荷。渠道暂停无法撤回已经安装的版本，已流通的有效清单也可能在到期前继续被缓存。

### 密钥保管、恢复与轮换

生产清单私钥以加密 PKCS#8 保存在 `~/Library/Application Support/ShiZhang Update Signing/`。目录权限为 `0700`，主文件 `manifest-key.encrypted.pem` 和同机副本 `manifest-key.backup.encrypted.pem` 均为 `0600`。随机口令保存在当前用户的本机文件型 `login.keychain-db`。签发工具通过匿名管道传入口令。公开发行材料只包含清单、公钥和已核验的产物，密钥材料留在本机。

主文件损坏时，先保留原件，再以 `0600` 权限把加密副本恢复为主文件。恢复后运行 `check-backup`，确认两份加密文件可用原钥匙串口令解锁、导出同一内置公钥，且副本能完成隔离签名自验。同机副本只覆盖单份文件损坏。磁盘与本机钥匙串一同丢失时，需要用户另行保管的加密恢复副本和可用口令，才能恢复既有签名能力。

发现清单密钥失陷时暂停渠道。更换内置公钥需要用原 APK 正式签名构建新版客户端，通过受信发布位置提供手动覆盖安装，并告知用户核对签名和哈希。已装客户端只认原内置公钥，不能通过仅更换服务端清单完成轮换。恢复前须复核留档的最高发布序号、版本码和候选 APK，安排旧公钥基准向新公钥的交接。当前工具用同一公钥验证基准和候选，因此交接需要单独审查签发流程，禁止用 `--first-release` 重置已有渠道。APK 正式签名证书的保管与轮换另行处理。

合成验收样本位于 `app/src/test/resources/update-manifest/`，由 `scripts/generate-shizhang-update-samples.py` 生成，Python 和原生 JVM 测试共用。合成 APK 测试以 `SHIZHANG_TEST_BUILD_TOOLS`、`SHIZHANG_TEST_JAVA`、`SHIZHANG_TEST_ANDROID_JAR` 指定已有 SDK/JDK，并以 `SHIZHANG_TEST_OPENSSL` 指定已有 OpenSSL 3，再运行 `python3 -B -m unittest discover -s scripts/tests -v`。这些环境变量仅由测试读取，合成载荷使用测试仓库与测试密钥。

## 旧花有谱更新机制（历史说明）

以下记录旧花有谱客户端与旧版构建流程。当前发版按上文保留两个 `latest/download` 兼容文件。旧版 APK 与源码继续从[花有谱 V1.0.8 固定发行页](https://github.com/Xeubad/huayoupu-ledger/releases/tag/v0.5.114-xeu-V1.0.8)下载。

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

旧版 CI 曾将清单放入 Release 附件。旧客户端读取固定入口：

```
https://github.com/Xeubad/huayoupu-ledger/releases/latest/download/update.json
```

`releases/latest/download/<file>` 解析到 GitHub 标记为 Latest 的发行中的同名附件。旧客户端无需访问 `api.github.com`，清单格式如下：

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

## 旧花有谱如何构建联网发布产物

旧版 `app/build.gradle.kts` 用 `-PledgerOnlineUpdate=true` 在 `src/main/AndroidManifest-online.xml`（多 `INTERNET` + `ACCESS_NETWORK_STATE`）与默认清单之间切换。旧版 `.github/workflows/android.yml` 的 release 构建使用该参数，产物带 `INTERNET`。当时本机默认执行 `./gradlew :app:assembleDebug` 则生成离线包，用于验证「断网可用」。

两者都满足同一条约束：**只有用户点「检查更新」时才发一次请求**。进程启动与回到前台都不联网（`autoCheckForUpdates()` 已删除，`shouldCheckNow()` 不再被调用），`update.json` 只用于版本号与说明文字，不上传任何账单内容。

## feed 的历史记录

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

# 拾账统计改版与更新恢复实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan. 按下列复选框执行，并为每项保留红绿证据。

**目标**：实施已批准的 1A+2A。统计提供概览、趋势、结构、分析四栏及按日热力图。正式版恢复以 GitHub 直连优先、按需授权加速的原生更新。

**架构**：Web 管理筛选、展示偏好与钻取。原生账本查询复用已有口径并提供同版本的聚合与分页。更新由 Android 管理权限选择、网络、签名校验和系统安装。离线签发侧与客户端共用一份有版本的清单契约。

**技术栈**：现有 HTML/CSS/JavaScript、离线 Playwright、Kotlin/Android、JUnit/AndroidJUnit4、Python 发布脚本、JCA ECDSA。

**设计依据**：[统计改版与更新恢复设计](../specs/2026-12-15-shizhang-statistics-updates-design.md)。

## 工作区与职责

| 负责人 | 独占文件 | 工作项 |
| --- | --- | --- |
| #49 | `app/src/main/assets/web/`、Web 检查脚本 `scripts/check-*.cjs` | UI01、ST01–07、UP01 |
| #52 | `app/src/main/java/net/ankio/ledger/ui/LedgerWebBridge.kt`、统计相关 `data/` 与测试 | ST02–06 数据、UP01/08 薄桥接 |
| #45 | 其余原生更新 UI 和逻辑（`MainActivity.kt`、`ForkUpdate.kt`、`UpdateSources.kt` 及更新专用类）、相关 Manifest、`app/build.gradle.kts`、更新专属 Android 测试 | UP02–06、UP08 |
| #51 | `scripts/release-manifest.py`、发布专用脚本及其 Python 测试、`app/src/main/res/raw/shizhang_update_public.der` 公钥资源、`docs/updates.md` | UP07 |

- 开始时复核 `git status --short --branch`。起草时位于 `release/shizhang-v2.0.0`，工作区已有设计稿、`tasks/android-backlog.md` 和 `scripts/check-shizhang-statistics-updates.cjs`。合并当前工作，保留并发线程内容。
- #52 与 #49 先确认统计样例。#45 与 #51 先确认清单黄金样例和公钥格式。桥文件由 #52 集中修改，#45 暴露原生状态和操作供薄桥接调用。签名校验、安装和网络行为只在原生实现。
- 本轮授权范围是计划与设计批准记录。以下红绿命令供实现阶段使用。发布、渠道引用写入与正式密钥操作各按原有授权和门禁执行。
- 每行先添加会因该需求当前缺失而失败的合成夹具，执行「红→绿」指定命令并记录断言，再实现并重跑同一命令。设备测试列为后续获许可的验收，统计和更新夹具使用合成数据、测试密钥及假传输。

## 跨线程契约

### Web 与原生

- Web 从 `LedgerNative` 调用 `Android.updateEntry()`，`LedgerWebBridge.updateEntry()` 在主线程调用 `MainActivity.updateEntry()`，由 `ForkUpdate.open()` 打开原生入口。`MainActivity.openUpdateEntry()` 是兼容别名。`updateInfo()` 返回 JSON 字符串 `{ok,version,online,qa,auto}`。`online` 需要构建开关开启、包名为 `asia.xeu.shizhang`、仓库已配置且公钥有效，`qa` 对应 `.deviceqa`。正式离线版显示版本和手动升级提示，指引用户用系统文件管理器打开官方同签名 APK 并确认覆盖安装。QA 仅显示版本及禁用状态，隔离更新请求、正式发行链接和安装流程。两种状态均禁用检查更新并隐藏自动检查行。缺版本信息时隐藏版本入口，缺 `updateEntry()` 时禁用该调用。`setUpdateAuto(boolean)` 只设置自动检查，线路授权由原生管理。
- #52 给 #49 确认字段及测试样例，以 `statisticsRange(from, through, monthly, reimbursement)` 和 `statisticsRevision()` 为兼容基线。两端传本地闭区间 `YYYY-MM-DD`，报销枚举沿用现值，金额按原整数分口径，笔数独立。扩展 `summary` 的 `dailyBuckets`、`merchants`、`accounts`、`hours`、`weekdays`，每项包含稳定标识、显示名以及收支金额与笔数。保持 `totals/buckets/categories/subcategories/top` 的既有契约，普通年趋势使用月桶，月年热力使用日桶。洞察追加有效日和分组范围日数所需信息，由 #52 随样例明确。缺维度给明确的未知组或可用状态。
- `statisticsRange(from, through, monthly, reimbursement)` 成功返回 JSON 字符串 `{ok:true,revision,summary}`，`statisticsRevision()` 单独返回版本令牌。`statisticsDimensionRecords(json)` 接受 `{from,through,direction,reimbursement,drill,cursor,expectedRevision}`。无钻取时 `drill` 为 `null`，有钻取时为 `{type,key}`。`cursor` 首屏为 `null`，续页为 `{occurredAt,id}`。成功响应 `{ok,revision,records,hasMore,nextCursor}`，读前或读后版本失效返回 `{ok:true,reset:true}`。类型为 `categoryTree`（父级全部）、`categoryExact`（精确路径，包括直属）、`merchant`、`account`、`hour`、`weekday` 和 `amountBand`。日期钻取缩小查询区间。`key` 按数据层身份匹配，同名组独立。原生校验日期范围、枚举、维度键和游标。旧桥缺扩展时只展示确有数据的旧能力，失败状态可重试。
- Web 用请求代次与账本版本共同约束当前、同期对比及明细；#52 用同一读快照或读前后 revision 校验交付结果。跨月、跨年、闰日和本地午夜由统一日期语义处理。常规统计和洞察本机计算，主动 AI 保留既有授权与发送预览。

### 拾账稳定渠道签名与路由

- 固定渠道标识 `shizhang-stable`，入口 `https://github.com/Xeubad/huayoupu-ledger/raw/shizhang-stable/update.json`，仓库与现有拾账发行入口一致。资产 `https://github.com/Xeubad/huayoupu-ledger/releases/download/<tag>/<asset>`，`tag` 比对 `v` 加 `versionName` 的明确版本，`asset` 为本次正式 APK 的安全 basename（与发布脚本的实际正式文件名对应）。保持旧 `latest` 及迁移门禁隔离。
- UTF-8 JSON 信封严格为 `{"payload":"<标准 Base64>","signature":"<标准 Base64>"}`，采用 RFC 4648 有填充编码。`signature` 解码为 ASN.1 DER ECDSA 签名，`payload` 解码为原始 UTF-8 JSON 字节。独立离线密钥用 `SHA256withECDSA`、P-256 签原始字节。Android 从 X.509 SPKI DER 公钥构造 `EC` key，校验后才解析载荷。发布端自校验签名输出，拒绝重复字段、非约定字段、编码异常或超长输入。客户端同样严格校验。
- 载荷 `schemaVersion:1`，`channel:"shizhang-stable"`，`packageName:"asia.xeu.shizhang"`，正整数 `sequence`、`versionCode`、`sizeBytes`，字符串 `versionName`、`tag`、`assetUrl`、`sha256`（64 位小写十六进制）、`expiresAt`（UTC RFC 3339，秒精度 `YYYY-MM-DDTHH:mm:ssZ`）。版本号与 tag 对应。资产 URL 校验 HTTPS、精确仓库路径、tag 与安全 APK basename。黄金样例固定载荷字节供 Python 和 Kotlin 共享，签名生成不要求可重复。
- 原生原子保存已验真且有效清单的最高序号、该序号载荷 SHA-256 和最高版本号。相同序号仅接受相同载荷，低序号、低版本号、错误渠道或验签失败直接终止当次检查。安装要求版本号高于当前已安装版本。只有直连的有效清单能确认「已是最新」。加速清单过期、版本不足或时钟导致有效性无法判断时显示「暂无法确认更新」。公钥缺失时关闭在线更新。
- 每跳 HTTPS、精确 host 匹配、限跳、校验用途及固定资源。官方初始 host `github.com`，清单跳转仅 `raw.githubusercontent.com`，APK 跳转仅 `release-assets.githubusercontent.com`、`objects.githubusercontent.com`。授权加速仅额外允许当前选定的白名单域，禁止任意回跳与跨版本。正式接入前核实固定链接和各跳路径，使用假传输覆盖有与无重定向。
- 匿名直连抽检记录（2026-12-15）。固定清单入口返回 `404`，符合尚未部署的预期。公开 `v2.0.0` APK 从 `github.com` 经 `302` 转到 `release-assets.githubusercontent.com`，目标路径符合原生白名单。`Range: bytes=0-3` 与携带首个强 `ETag` 的 `Range: bytes=4-7` 加 `If-Range` 均返回 `206`、相同强 `ETag` 和相应 `Content-Range`，总长为 `26484782` 字节。实读 8 字节，首段为 ZIP 文件头 `504b0304`。开放尾端续传、完整下载验签、清单部署后的跳转及加速线路仍待验收。

## 任务与红绿验收

### 拾账 Web 入口和统计（#49，ST 数据由 #52 提供）

| 工作项与文件 | 先写失败夹具，再实现 | 红→绿 |
| --- | --- | --- |
| UI01 `index.html`、我的页样式 | [ ] 断言「分类管理」在「账户与偏好」内，介于商户知识库和账单与备份之间，点开原页。移动入口到原分组并保留独立的「账单汇总」小票导出流程。 | W、L |
| ST01 `index.html`、`statistics.js/css`、`assistant.js`（仅需要时） | [ ] 四栏共享周/月/年/自定义日期、报销、AI 上下文。测试快切范围丢弃旧结果、切栏保留筛选、钻取返回恢复位置。实现语义导航和加载/失败/重试，保留手动 AI 确认。 | W、S、L |
| ST02 `statistics.js/css`，`LedgerReadView.kt` 与统计测试 | [ ] 0 笔一句话、单侧隐藏、有笔零额、相抵零结余、6 个有效期间、完整周期分别造夹具。按笔数显隐，最近 5 个有效桶可展开，均值按原完整区间分母。 | W、S、D |
| ST03 `statistics.js/css`，`LedgerReadView.kt` 与统计测试 | [ ] 月/年日热力图覆盖闰日、跨月边界、净零、负值、零笔、范围外、并列最高和全无正值。年按月分段。图例随周期标实际金额。点按钻取，长按、显式摘要和键盘提供等效入口。 | W、D |
| ST04 `statistics.js/css` | [ ] 同组夹具切换折线、柱、双柱、累计、表格，核对同标尺、真实时间间隔、一个数据点、稀疏和负结余、年按月及范围起点累计。复用趋势桶；深色、大字、低动效可操作。 | W、S、L |
| ST05 `statistics.js/css`，`LedgerWebBridge.kt`、`LedgerReadView.kt` 与统计测试 | [ ] 同名商家和账户按身份钻取，未知分组可见。验证分类全量和直属精确查询、分页无重漏、变更失效。补商家/账户分组金额与笔数，账户按收支归属计一次。 | W、D |
| ST06 `statistics.js/css`，`LedgerReadView.kt` 与统计测试 | [ ] 用支付、收款、退款冲原账、转账、归档和丢失账单验证聚合与明细同口径。任一侧不足 5 笔或 3 个有效日只陈列事实，达阈值才给洞察，零基数省略百分比。本地时段和周一至周五/周末按实际天数比较，显示依据、样本和期间。 | W、D |
| ST07 `statistics.js/css`、Web 本地偏好存储 | [ ] 逐项切显隐、键盘排序、切模式、重开，重置恢复默认且筛选和账本保持原值。对未知或损坏的偏好项单独回退。 | W、L |

### 原生更新和发行（#45、#51，桥由 #52）

| 工作项与文件 | 先写失败夹具，再实现 | 红→绿 |
| --- | --- | --- |
| UP01 #49 `index.html`/我的页现有更新逻辑，#52 `LedgerWebBridge.kt` | [ ] 正式联网版 Web 入口点一次只调用一次 `Android.updateEntry()`，原生打开更新界面。2.0.0 离线分支打开的是「关于拾账」，应用内 APK 导入入口未曾提供。正式离线版验证版本和提示可见，提示从正式发行页获取官方同签名 APK，再由系统文件管理器打开并确认覆盖安装。QA 验证仅显示版本与禁用状态，手动和后台均零更新请求，且无正式发行跳转或安装入口。 | W、B |
| UP02 #45 `MainActivity.kt`、`ForkUpdate.kt`、相关 Manifest/Gradle | [ ] 用假更新服务证明正式入口进入原生、QA 手动后台均零请求、旧 `latest` 零访问。恢复正式原生入口及渠道开关。v2.0.0 手动同签首跳作为后续系统验收，异签拒绝。 | U、I |
| UP03 #45 `UpdateSources.kt` | [ ] 分别记录清单和 APK 传输轨迹，两阶段均先向 GitHub 发起；覆盖首字节超时、限流、按用途的精确 HTTPS/域名/资源校验、总预算和重定向拒绝。直连清单与加速清单分别标来源。 | U |
| UP04 #45 `UpdateSources.kt`、`ForkUpdate.kt` | [ ] 首次失败前零加速请求、后台未授权和仅直连零探测；获授权后最多并发两路限读探测，取消落选，切网清评分并重试直连。用假时钟覆盖两个 5 秒窗低于 `64 KiB/s` 且有更优线路才切、阈值边界、停滞断流和 `429 Retry-After` 或 10 分钟冷却。 | U |
| UP05 #45 `MainActivity.kt`、更新下载实现与 `UpdateInstallerTest.kt` | [ ] 阶段、进度、错误、手动重试、取消覆盖真实入口，取消停止传输写入。续传绑定同一资产身份、强 `ETag`/`If-Range`、正确的 `206` 与 `Content-Range`。`200` 或错误 Range/校验器从零开始。自动重试计入预算。 | U、I |
| UP06 #45 `ForkUpdate.kt`、独立验签器、`UpdateManifestTest.kt` 与安装测试 | [ ] 用 UP07 共享样例覆盖原字节签名、篡改、到期、同序号异内容、序号/版本回退和无公钥，验签/防回滚失败直接结束。完整下载校验大小、SHA-256、包名、版本号、正式证书，再交系统确认；错误包拒绝，用户取消后仍当前版本。 | U、I、P |
| UP07 #51 发布脚本、公钥原料与 `docs/updates.md` | [ ] 测试密钥黄金样例覆盖创建、签名、校验、严格字段、固定 tag 路径、APK 大小/哈希/包名/版本/正式签名匹配。交付离线签发命令和签发人、公钥轮换与回滚门禁说明，APK 按固定版本 tag 发布，签名材料和独立引用操作遵循原有授权。 | P、U |
| UP08 #45 原生更新设置、#52 薄桥接 | [ ] 点首次失败提示选择「同意加速」或「仅直连」并重开，验证授权持久化、仅直连即时停止加速、自动检查独立、QA 控件禁用。明确告知第三方可见公开资源请求和客户端网络地址。仅直连失败时展示失败与手动重试。 | W、U、I |

UP07 的 `sign` 与 `dry-run` 共用正式 APK 预检。正式证书从整包 SHA-256 已核对的公开拾账 `v2.0.0` APK 提取并固定在签发器，取证记录见 `docs/updates.md`。旧发布工作流中的 `XEUBAD_CERT_SHA256` 与该公开拾账 APK 的证书指纹不同。生产 CLI 固定证书和验收工具，回归覆盖自报匹配指纹的异签 APK 和伪造 APK。合成测试在测试仓库契约下构造载荷，并使用临时测试密钥验签。后续版本的整包 SHA-256 取自已验收的发行产物记录。

凭证路径已做静态核查。`scripts/shizhang_update_key.py` 通过本机登录钥匙串助手获取口令，并用匿名管道把口令传给 OpenSSL。OpenSSL 通过文件描述符读取加密私钥，参数中只传描述符标识。签发脚本检查工具的绝对路径、所有者和文件权限，使用固定的子进程环境、屏蔽子进程 stderr 并禁用 core dump。操作者须使用可信的 SDK、JDK 和 OpenSSL。此次核查限于代码。

## 具体命令与交接

| 代号 | 从仓库根执行的命令 |
| --- | --- |
| W | `node scripts/check-shizhang-statistics-updates.cjs` |
| S | `node scripts/check-shizhang-statistics.cjs` |
| L | `node scripts/check-layout.cjs && node scripts/check-entry-categories.cjs && node scripts/check-fluid-continuity.cjs && node scripts/check-fluid-panels.cjs && node scripts/check-record-motion.cjs && node scripts/check-tab-navigation.cjs` |
| U | `./gradlew --offline :app:testDebugUnitTest --tests '*UpdateSourcesTest' --tests '*UpdateManifestTest' --tests '*UpdateDownloadTest'`（新增更新测试类后运行，也可在红测时仅选当前类） |
| D | `./gradlew --offline -PledgerDeviceSandbox=true :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=net.ankio.ledger.StatisticsPeriodUiTest,net.ankio.ledger.LedgerWebBridgeTest` |
| B | `./gradlew --offline -PledgerDeviceSandbox=true :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=net.ankio.ledger.WebViewUiTest,net.ankio.ledger.LedgerWebBridgeTest` |
| I | `./gradlew --offline -PledgerDeviceSandbox=true :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=net.ankio.ledger.UpdateInstallerTest` |
| P | 配置下列已有本机工具路径后，运行 `python3 -B -m unittest discover -s scripts/tests -v`，覆盖旧发布脚本与新的签发、加密备份和合成 APK 测试。 |

P 使用本机已安装的 Android Build Tools、Android 平台 JAR、JDK 21 和 OpenSSL 3。以下为 macOS 上使用 Build Tools 35.0.0 和 Android 37.0 的命令，按实际安装位置设置路径后从仓库根目录执行。

```sh
export SHIZHANG_TEST_BUILD_TOOLS="${ANDROID_HOME:-$HOME/Library/Android/sdk}/build-tools/35.0.0"
export SHIZHANG_TEST_ANDROID_JAR="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-37.0/android.jar"
export SHIZHANG_TEST_JAVA="$(/usr/libexec/java_home -v 21)/bin/java"
export SHIZHANG_TEST_OPENSSL=/opt/homebrew/opt/openssl@3/bin/openssl
python3 -B -m unittest discover -s scripts/tests -v
```

合成 APK 用例在临时目录生成测试证书并用 `aapt2` 构造测试 APK。SDK 或 JDK 变量缺失会跳过合成 APK 测试，OpenSSL 变量缺失会跳过 OpenSSL 3 加密备份往返测试。记录全套通过前须确认这些用例均已实际执行。

- [ ] #52 给 #49 一份聚合、分页、版本失效和未知分组夹具，用同一组合成账单核对前后端。先跑 W/S/L，再做统计与桥接集成验收。对 320px、深色、大字、低动效以及键盘/读屏可达性交付截图或实测记录。
- [ ] #51 给 #45 同一签名样例与公开证书核验输入，互跑 P/U。使用测试密钥校验升级数据保留、拒绝异签和系统取消，使用 QA 验证禁用更新。正式环境固定链接、真实跳转和加速线路的接入验收另行安排。
- [ ] 复核风险。热力分级、模块默认顺序和账户归属映射需对照设计确定；大区间日粒度、聚合上限、时区边界和变更中的分页需实测。线路参数为可调初值：直连首字节 3 秒、检查总预算 8 秒、每路探测最多 64 KiB、下载停滞 10 秒、最多切换两次，单次下载总预算按 APK 大小与实测定标。历史五路仅作为候选。还需独立确认固定链接、重定向、系统时钟偏差表现及签名权限。
- [ ] 核对 UI01、ST01–07、UP01–08 共 16 项均有负责人、真实入口及红绿记录，并复核同签首跳、旧渠道隔离、QA 零请求、无数据和统计隐私边界。

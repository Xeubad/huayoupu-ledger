# 拾账迁移写入验收、旧 JSON 预览与备份发现 Implementation Plan

> **2026-12-16 用户决策（覆盖本计划原门禁）：** 取消 R11 实际演练（T6 实跑与 T6b QA 硬杀控制入口、全部 `MigrationR11*.kt` 演练用例已删除）。正式包 `asia.xeu.shizhang` 的迁移写入开关改为开启，版本推进到 2.2.0。验收标准改为：交付签名 APK 后，由用户提供真实旧版完整备份 ZIP，能成功导入即算通过。T7/T8 的“演练通过后放行”条款不再适用；保留 T1–T5 的实现与修复，残留风险见本节末尾。
>
> 残留风险（未做设备级取证）：硬杀/断电后的恢复路径、回执重放与 22 次零增量仅在宿主 SQLite 与注入级用例中验证，未在 Android 真机或 AVD 上跑过。若真实导入出现异常，请保留原始 ZIP 与导入后的账本现场。

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 补齐迁移恢复及回执协议，在生产保持禁写时交付旧 JSON 预览与备份发现，并以隔离 Android 演练决定是否放行 ZIP 写入。

**Architecture:** 用户选择后构造一份受限私有快照，内容决定来源类型。历史回执查找与新提交分开，外部资源恢复用批次意图和持久证明。备份发现只产候选元数据，原生负责文件授权、内容校验、确认和结果，Web 只打开原生向导。

**Tech Stack:** Kotlin/JDK 21、SQLite、SharedPreferences、Android SAF/MediaStore、JUnit、Playwright、Gradle 离线构建。

**Spec:** [12-16 修订设计](../specs/2026-12-16-shizhang-migration-import-design.md)；[独立前审](../../../.superpowers/sdd/2026-12-16-migration-import/design-review.md)；[旧包与发现事实](../../../.superpowers/sdd/2026-12-16-migration-import/discovery-facts.md)。前审 FAIL 是修订前的缺口清单；实施以 #51 修订稿为准，前审和既有宿主跑数均不算本次通过证据。

## Global Constraints

- 基线 `master` / `e932a40`。Lead 开工前复核具体 checkout 和未提交差异，不覆盖其他线程文件。**T7 前保持 `MIGRATION_WRITES_ENABLED=false`；R11-01–10 全部通过、GATE-01–03 QA 对照齐备、同一候选树独立复审通过后才可改 `true`。**
- 来源类型为 `ZIP` 或 `LEGACY_JSON_READ_ONLY`。旧 JSON 始终只读预览；原普通恢复中无资产关联 JSON 的明确确认、去重独立保留。任何可疑来源、恢复证据不足或结果不平，按设计拒写或 `LOCKED`。
- 仅查看当前用户现有授权范围。发现每源 150、总 300、展示 30、文件深度最多 3；列表阶段正文及缩略图打开 0 次。不扩大权限、不访问旧应用私有目录、不联网、不使用真实数据或设备。
- Android 取证仅在另获授权的单一空白离线 ARM64 AVD，由 #26 协作；不启动采集，不授无障碍、通知访问、录屏或云服务权限。缺镜像或缓存记为阻断，不替换 ABI 冒充验收。
- 各任务使用合成输入，提交或工作树交接由 Lead 统一管理。每批记录修改、红绿证据与回滚点。仪器用例编译和宿主结果单列，只有实际执行可记通过。

## Review Focus

1. 正式 owners 文件写半途、已删 owner 或已删 JPEG 的二次中断，不能遗留孤立 `assets` 或误删共享附件（T1、T6）。
2. 同计划换字节、换 JSON 或坏回执，不能先查历史、暂停采集或轮换写句柄（T2、T3）。
3. 老分区缺键、版本外资产字段和图片预算超限必须进入对应错误，合法缺原件仍能看无关实体（T3）。
4. 扫描取消、撤权及新扫描交错时，旧结果不能重现，未选文件正文读取次数为零（T5、T3）。
5. 已提交、尚有 pending、坏证明三类保数据覆盖都必须先恢复再进入普通写入；正式包不含测试控制入口（T6、T7）。

---

## 并行分派、文件前缀与命令

| 可开始时机 | 任务 | 所有权与交接 |
| --- | --- | --- |
| 基线确认后 | T1、T4、T5 并行 | T1 拥有恢复和资源文件；T4 拥有 Web 与桥；T5 只写发现模块与主 Manifest。 |
| 契约冻结后 | T3 的 JSON 解码、适配和单测可并行草拟 | T3 暂不动向导和 Activity；先用下文 T2/T5 契约替身验收。 |
| T1 交还后 | T2 | **串行接管 `MigrationCommit.kt`**；只改提交/回执段，保留 T1 恢复协议。`LedgerStore.kt`、`MigrationWiring.kt` 由 T2 接通实际恢复与提交边界。 |
| T2、T5 交还后 | T3 接入 UI，再完成 T4 原生桥 | T3 一次接通 `MainActivity.kt`、`MigrationWizard.kt`；串行接管 `MigrationReview.kt` 的展示段，保留 T2 终审。T4 的 Web 与模拟桥测试可先完成，新增 Kotlin 桥方法接上 T3 的 Boolean 接口后再编译和交付。 |
| 已冻结故障点、源集契约后 | T6 可先写合成夹具和控制器 | T6 不在 T1/T2 持有的生产文件里追加钩子；缺观察点退回文件所有者。真实跑数依赖 T1–T5 集成。 |
| T6 全通过且复审通过 | T7 → T8 串行 | T7 才接管开关和必要文案；T8 只跑最终候选并更新验收记录。未放行时可先跑 T8 关态回归，记录为阶段结果。 |

路径前缀 `K=app/src/main/java/net/ankio/ledger`，`U=app/src/test/java/net/ankio/ledger`，`D=app/src/androidTest/java/net/ankio/ledger`，`Q=app/src/deviceSandbox/java/net/ankio/ledger`，`W=app/src/main/assets/web`。`+` 标记新增文件；花括号展开为同目录文件。构建从仓库根运行。命令里的新测试类由归属任务创建。

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
export PATH="$JAVA_HOME/bin:$PATH"
export PLAYWRIGHT_MODULE="$PWD/tools/ui-checks/node_modules/playwright"
g() { bash ./gradlew --offline -PledgerDeviceSandbox=true -PledgerAbi=arm64-v8a "$@"; }
u() { g :app:testDebugUnitTest --tests "net.ankio.ledger.$1"; }
w() { for t in "$@"; do node "scripts/check-$t.cjs" || return 1; done; }
# 仅 #26 已核对唯一在线目标为授权空白 AVD 后，使用实测序列号
qa() { ANDROID_SERIAL="$QA_SERIAL" g :app:connectedDebugAndroidTest "-Pandroid.testInstrumentationRunnerArguments.class=$1"; }
```

每任务先锁已通过的原行为，再写缺口断言、执行红例、最小实现、用同一命令验绿。编译缺依赖、未发现测试或跳过不算红绿证据。CI 和本地构建沿用仓库锁定工具，不增加网络依赖。交接前 `git diff --check` 并核对实际改动只在自己的 Files；各批回滚单独进行，不清空整棵工作树。

## Task 1 · 迁移引擎与跨库恢复

**Files**：`K/data/{MigrationFiles,ScreenshotStore,MigrationCommit,MigrationSnapshot,MigrationReport}.kt`；新 `+K/data/{MigrationInputCache,MigrationRecoveryProof}.kt`；`U/data/MigrationCommitTest.kt`、`+U/data/MigrationResourceRecoveryTest.kt`。T1 拥有 `MigrationResources` 和恢复段，T2 接手前冻结故障点名与结果。

**Interfaces**：保留 `MigrationCommit.recover(): MigrationReport?`；扩展报告传递 `status,batchId,step,reason,retryable`，`null` 表示无待恢复批次。`MigrationInputCache.capture(input: InputStream, kind: SourceKind): InputLease` 按已嗅探的内容类型选择字节预算；T2 在同一流中用有限前缀缓冲并回放首字节，不重开提供程序，`InputLease(file: File, sha256: String, attemptId: String)` 只暴露已完成快照，`close()` 释放持有，`bind(batchId: String)` 关联 pending，`reap(pendingAttempts: Set<String>)` 启动清理。本项先实现缓存核心，T2 接 `ContentResolver` 和来源识别。`SourceKind` 用下文 T2 固定值，接口类型由 T1 在缓存文件声明并由 T2 复用。

- [ ] **红例** `ownersPublicationIsAtomic`、`rollbackWithoutOwnerStillRemovesOwnedAsset`、`cleanupResumesAfterStageGone`、`orphanInputReapDoesNotTouchLiveLease`。输入独立基线；在回收 owner 后、回收 JPEG 后、暂存已全清而 pending 尚在时模拟中断，断言第二次恢复后正确三态、refs/assets/文件、共享附件、pending 及 input lease 全量一致。坏已发布证明应 `LOCKED`，保留可疑文件。
- [ ] **见红** `u data.MigrationCommitTest`、`u data.MigrationResourceRecoveryTest`。
- [ ] **实现 §1「放行前须完成的恢复改动」**。owners 意图绑定批次、owner、hash、预期归属和内容校验，临时写→文件同步→同目录原子发布→目录同步→才允许改 JPEG/refs。待提交 JPEG 临时名含批次。依据持久 proof 按 owner/hash 定向清理，owner 不在时也继续检查 assets 和文件；有共享或既存 ref 时验行和字节并保留。硬链接按来源归属、哈希、设备号和 inode 核对；目标仍在且证据坏才以该夹具断言 `LOCKED`。
- [ ] **实现两终态可重入清理**。逻辑与媒体验毕后，在清理范围之外同步原子持久化 proof，绑定 pending、终态、回执或前态摘要、owner/hash、原件归属与共享规则；清理后再清 pending，最后回收 proof。恢复重试先校验 proof 与实际终态；无暂存不单独认失败；pending 已清但 proof 尚在时按无批次处理，复验后回收。迁移输入专用缓存和普通恢复分开，活动 lease 与 pending 引用均受保护，清输入也要可重入。
- [ ] **绿验与交接**：重跑两个 JVM 命令，保留 T6 所需检查点清单。回滚点为关态下 T1 单批差异；若测试库已有新待恢复日志，先用支持该格式的版本恢复并保全证据，再切回旧树，不能删 pending 或可疑资源求通过。

## Task 2 · 回执四分支、提交顺序与启动观察

**Files**：`K/data/{ArchiveManifest,MigrationPlanner,MigrationCommit,MigrationWiring,MigrationSql,MigrationReport,LedgerStore}.kt`、`K/LedgerApp.kt`、`K/ui/MigrationReview.kt` 的 `MigrationApproval` 段；新 `+K/data/MigrationSource.kt`；`U/data/{ArchiveManifestTest,MigrationPlannerTest,MigrationCommitTest,MigrationGateTest}.kt`、`+U/data/MigrationReceiptProtocolTest.kt`。`MigrationCommitTest.kt` 亦在 T1 交还后接管。

**Interfaces**：扩展现有 `ImportPreview`，增加 `kind: SourceKind`、`missing: List<PreviewGap>`、`notApplicable: Set<String>`、`mediaCounts: PreviewMediaCounts`，保留 `issues` 表示阻断。`PreviewGap(section: String, affected: Set<MigrationKey>, detail: String)`；`PreviewMediaCounts(historyImages: Int, reimbursementMarks: Int, declaredOriginals: Int, missingOriginals: Int, verifiedOriginals: Int, brokenReferences: Int)`。`MigrationSource.open(uri: Uri): SelectedBackup` 持有 T1 `InputLease` 和内容分类；`SelectedBackup` 提供 `kind,sha256,lease`，ZIP 带由同一文件 `ArchiveManifest.inspectZip` 得出的 `ImportPreview`，JSON 交 T3 适配。原选择 URI 一次开流，向导提交接受同一 `SelectedBackup`；旧方案/直接 URI 入口对当前请求最多开一次并验证 SHA。`ImportPlan.canApply` 必须要求 ZIP 且无阻断。`planImport` 只对 `issues` 短路，缺项附带受影响实体；以 `affected` 标注对应试算结论不可核对，在 T3 的展示层使用同一标记，不以金额默认零替代。

**回执与观察契约**：在保护的只读目标下 `lookupReceipt(source: ImportPreview): ReceiptLookup` 返回 `Pending`、`Invalid`、`Absent`、`Committed(report: MigrationReport)`；历史 `Committed` 与新提交回执使用可辨结果分支。`MigrationRecoveryObservation` 向 QA 提供真实三态、批次/步骤/原因、可重试性、无待恢复批次标志，取自 T1 的真实返回，普通构建不暴露读取入口。T6 消费这些观察点。

- [ ] **红例** `inputBeforeAnyReceipt`：关态与已知 JSON 各层开流 0；开态 ZIP 旧计划配合法异字节 ZIP、实际 JSON 或坏 ZIP 正文最多开流 1，回执/pending 查询和类别恢复、句柄轮换、采集暂停均 0。`receiptStateMatrix` 验 pending、坏、无、匹配四态。匹配恢复启用采集的既有状态不变，新提交批次错误必须拒绝。`recoverObservationBeforeMaintenance` 验三态含 `LOCKED` 均可观察，维护钩子不得先行。
- [ ] **见红** `u data.MigrationReceiptProtocolTest`、`u data.MigrationCommitTest`、`u data.MigrationGateTest`。
- [ ] **实现 §1 回执协议、§2 门禁、§3 拒写顺序**。内容校验与当前 SHA 先于任何恢复/历史读取或暂停；有效 ZIP 在只读连接先查 pending 再查该 SHA 的回执，复用 `MigrationSql` 的绑定、摘要、批次、`COMMITTED` 校验。重选不同合法源查询自身 SHA，无回执经正常预览。已有回执直接返回原批次，不能用新计划批次覆盖或触发新写；UI 接受历史分支须核查真实源。无回执才恢复类别、换句柄、独占，验 `planId`、决策、目标与事务内复验。普通逻辑的 stale ticket 不能在提交后覆盖配置。
- [ ] **保启动恢复顺序**。Store 和 Wiring 各自先判断关态及已知 JSON；失败不把当前输入错误折叠为 `LOCKED`。`onOpen` 在商户回填与媒体维护前取得真实恢复结果，`LedgerApp` 在类别恢复、业务修补、截图清理和采集队列恢复前遵守该结果。暂停落盘持续失败须锁普通账单、采集及配置写，留恢复证据；成功新提交持久暂停。T6 负责隔离 QA 消费，不发布测试桥。
- [ ] **绿验/回滚**：重跑三个红绿命令并补 `u data.MigrationPlannerTest`、`u data.ArchiveManifestTest`，后交 `MigrationReview` 给 T3。回滚仅在关态撤提交/预览接线；保留 T1 日志兼容，存量待恢复数据先取证恢复。

## Task 3 · 旧 JSON 原生只读预览与入口集成

**Files**：`K/data/LedgerBackup.kt`、`+K/data/LegacyJsonPreview.kt`、`K/ui/{MainActivity,MigrationWizard,MigrationReview}.kt`（T2 后接 Review 展示段）；`+U/data/LegacyJsonPreviewTest.kt`、`U/ui/MigrationWizardTest.kt`、`+D/MigrationImportEntryTest.kt`。T3 独占向导和 Activity；T5 不另改这两个文件。

**Interfaces**：`LegacyJsonPreview.inspect(selected: SelectedBackup): ImportPreview`；严格 UTF-8 加原字段资格检查，区分缺项和阻断。保留 `ValidatedBackup.canMergeLegacyJson()` 并在它之前检查原始资产字段。`MigrationWizard.open(initial: SelectedBackup? = null): Boolean` 与 `MainActivity` 恢复入口共享 `MigrationSource.open`；`MainActivity.openMigrationWizard(): Boolean` 向 T4 回报本次向导是否已显示，不把正忙或销毁当成功。发现控制器经 T5 的 `DiscoveryState` 和选择事件接入。`selected` 生命周期绑定本次选择与确认；取消/下一选择释放 lease。目标使用现有只读 `readMigrationTarget(context)`，异常目标只展示来源。

- [ ] **红例** `versionsAndOriginalKeys`（v1、v2–5、v6、v7、v8–9；v1 非空账户、v7 非空转账、v2 缺 accounts、v8 缺 transfers 均拒；空数组对照）；`exactBytesAndMediaLimits`（16,777,216 与 +1、严格 UTF-8、裸 v10、错误 MIME、伪/坏 ZIP、坏 Base64/非图/超预算/断引用）。`oneProviderOpenPerSelection` 二次开流将返回异内容，双入口实际各 1 次，预览 SHA 不漂移。加缺库、pending、版本不支持及仅声明原件的可见性用例。
- [ ] **见红** `u data.LegacyJsonPreviewTest`、`u ui.MigrationWizardTest`；仪器断言由 T6 的 AVD 合并验证。
- [ ] **实现 §3**。JSON 解码器对非法/截断 UTF-8 报错；先验版本资格和实际类型，区分版本不适用、备份未提供、合法空值。v2 起 `accounts`、v8 起 `transfers` 必须为数组，缺键拒绝；v2–5 余额仅展示不能用流水核对，v6 加默认及关联、v7 加渠道默认、v8–9 加转账。以同份快照产 SHA、缺项与适配的规划行，合法缺原件允许无关实体试算，受影响余额标「无法核对」。禁止把 blocker 当缺项或把缺项填零。
- [ ] **实现媒体预算和入口 §3/§4**。Base64 严格校验，文本 ≤7,000,000 字符、每图解码压缩字节 1..5 MiB，只接受实际有效 JPEG/PNG。单边 ≤4,096、每图 ≤4,194,304 像素、累计压缩字节 ≤12 MiB、累计像素 ≤16,777,216；单图像素缓冲 ≤16 MiB、媒体增量峰值 ≤32 MiB，分配前检查，逐图释放，仅留计数/长度/SHA。报销标记/声明/实际原件与内嵌图分别展示，JSON 原件声明标缺失，不写图库。双入口手选用 `ACTION_OPEN_DOCUMENT`、`CATEGORY_OPENABLE`、`EXTRA_LOCAL_ONLY`、`*/*`，去 `EXTRA_MIME_TYPES`；坏 ZIP 拒绝且不回退。普通无资产 JSON 保留确认、取消及去重；有资产 JSON 直接用已选快照进只读向导。接 T5 候选、授权树、失效兜底及原生文案（覆盖 ZIP 开关态和 JSON）。
- [ ] **绿验/回滚**：重跑单测及 `g :app:assembleDebugAndroidTest`；核对 JSON 在两层提交均拒，横跨 §3 的 JSON-03 由 T2/T6 完成。回滚时关态复用原普通 JSON 和 ZIP 手选，撤下新增入口，保留已实现两层拒写与 T1 的缓存回收。

## Task 4 · Web 入口、导出提示和桥响应

**Files**：`W/{app.js,index.html,settings-v30.css}`、`K/ui/LedgerWebBridge.kt#backup`；`scripts/check-migration-wizard.cjs`。具名页和文案从该处接入，Web 不读取发现来源正文。

**Interfaces**：保留 `backup(action: String)` 供旧页面及 `export`/`restore` 使用。新增 `openBackupMigration(requestId: String): Unit`，在主线程调用 T3 的 `openMigrationWizard()` 后以现有 `dispatch` 发 `backupMigrationOpened`，载荷 `{requestId,ok}`。`onMain` 只排队，不能直接报打开成功；Web 只接受当前请求回执，缺新方法时回退 `backup('migration')`。旧桥返回空且无回执、失败或不可用均保留明确兜底；模拟桥同步成功同样只提示向导已打开。候选名单及授权操作由 T3/T5 在原生向导内展示，Web 引导到该列表，避免向 Web 下发候选 URI、文件路径或内容。

- [ ] **红例** `bridgeOpenFeedbackOnly` 用空/失败/`ok` 及桥缺失验证显示，不出现「导入成功」。`alwaysOfferPickerGuide` 验证 JSON 只读说明、候选不可用的手选兜底、无固定目录承诺及原 ZIP 保留说明。
- [ ] **见红** `w migration-wizard`。
- [ ] **实现 §2/§4**。入口小字「选择备份，核对账单与账户余额」，引导从旧版「账单与备份 → 完整备份」存至用户能找到的位置后回拾账选原文件。`Download/花有谱` 是报表线索，不能称完整 ZIP 固定落点；实际旧版菜单可能不同。JSON 明说仅核对。原生确认/失败和成功回执仍由原生显示。
- [ ] **绿验/回滚**：`w migration-wizard layout`，合并 T3 后 `g :app:assembleDebugAndroidTest`，用 T3 的 `MigrationImportEntryTest` 或 `UnifiedControlsUiTest` 从实际桥验证真实导航，旧请求回执不得覆盖新状态。回滚仅撤 Web+桥的导航改动，原生禁写继续有效。T7 不改桥成功语义。

## Task 5 · 原生备份发现与精确包可见性

**Files**：`app/src/main/AndroidManifest.xml`、`+K/data/BackupDiscovery.kt`、`+K/ui/AndroidBackupDiscovery.kt`；`+U/data/BackupDiscoveryTest.kt`、`+D/BackupDiscoveryProviderTest.kt`。不改 `MainActivity`/`MigrationWizard`，Android 实现供 T3 注入。

**Interfaces**：`BackupDiscovery.scan(tree: Uri?, cancel: CancellationSignal): DiscoveryState`；`DiscoveryState(oldAppVisible: Boolean, rows: List<BackupCandidate>, unavailableSources: Set<DiscoverySource>)`；`BackupCandidate(uri: Uri, displayName: String, modifiedAt: Long?, size: Long?, source: DiscoverySource)`。`DiscoverySource` 为 `DOWNLOADS`/`SAF_TREE`。候选只含元数据。T3 持有当前请求 ID、会话 SAF 授权、内容入口；手选 URI 仍经一次正文验证。

- [ ] **红例** `accessLimitsAndDepth` 在每源超过 150 的夹具断言分别 ≤150、合计 ≤300、展示 ≤30；根为深度 0，深度 3 目录不开。`invalidatedSourceIsRemoved` 用查询探针在阻塞后取消、刷新、撤权和出错，各场景断言正文/缩略图打开 0，迟到结果丢弃，失效候选可手选。包查询三态只把可见当发现。
- [ ] **见红** `u data.BackupDiscoveryTest`。
- [ ] **实现 §4**。Manifest 在原 `<queries>` 只增加 `net.ankio.ledger`，`PackageManager.getPackageInfo` 查当前用户可见性。MediaStore 仅现授权可见 Downloads 查询一页，投影 URI/名/MIME/大小/时间/可见相对路径；SAF 每目录一次，限深、限数、根不允许 Download 根和私有目录；目录也计访问数。按 MIME 或扩展名粗筛，URI 去重，时间降序、未知排尾，然后显示名和 URI 稳定排序。取消与撤权停止该来源并删陈旧候选，保留刷新/手选。测试不根据路径绕过授权，也不把媒体集合存在推断为他应用文件可读。
- [ ] **绿验/回滚**：`u data.BackupDiscoveryTest`、`g :app:assembleDebugAndroidTest`；T6 验实际 Manifest 和授权提供程序。坏来源回滚只撤发现模块及唯一新增查询，手选继续可用。T3 不在发现列表内执行内容嗅探。
## Task 6 · 隔离 QA 故障演练与 R11 证据

**Files**：`app/build.gradle.kts`（仅隔离 QA 源集与测试构建参数）、`+Q/MigrationQaProbe.kt`、`+Q/MigrationQaControlActivity.kt`、`app/src/deviceSandbox/AndroidManifest.xml`（仅 QA 控制入口）；`+D/data/MigrationCrashRecoveryTest.kt`、`+D/data/MigrationReceiptReplayTest.kt`、`+D/data/MigrationBackupRoundTripTest.kt`、`+D/MigrationGateUiTest.kt`、`+scripts/check-migration-r11.py`。现有 `D/data/{MigrationRecoveryTest,LedgerArchiveTest,RefundBackupTest,ScreenshotStorageTest,RestoreConsistencyTest}.kt`、`D/UnifiedControlsUiTest.kt` 和 `D/MigrationImportEntryTest.kt` 作回归入口，T6 先不改它们。故障钩子缺失由 T1/T2 所有者补齐，再交接；T6 不另写生产实现。

**Interfaces**：使用 T1 检查点、T2 `MigrationRecoveryObservation` 和 T3/T5 UI/提供程序。`-PledgerMigrationQaWrites=true` 仅可与 `-PledgerDeviceSandbox=true` 同时使用，且只接入 QA Debug；QA 关态用 `false`。`-PledgerMigrationQaVersionCode=<整数>` 只影响该 QA Debug，用于同签同包保数据覆盖。正式 Release 即使传测试属性也不得携带控制入口、故障回调或开态替身。设置、提交、恢复和文件操作使用真正持久层；QA 观察不另建一套恢复逻辑。

- [ ] **先做可证伪的控制器**。独立宿主进程明确绑定 `QA_SERIAL`；核对只有该授权 ARM64 空白 AVD，目标 `asia.xeu.shizhang.deviceqa`、仪器 `asia.xeu.shizhang.deviceqa.test`，实际 instrumentation `targetPackage` 匹配。控制器只经 `adb -s "$QA_SERIAL"` 及 QA 私有 `run-as` 路径提交具名检查点、等待落点、终止进程、确认旧 PID 退出，再启动并确认新 PID。通过 QA 自有数据中只读观察信号在**现有启动维护前**冻结并取证；发出继续信号后才按真实门禁运行。观察 `LOCKED` 不调用写 getter。控制器为每个场景生成独立合成基线并设有等待截止，观察点未命中、PID 未变、前后态缺失都失败。用异常抛出独立测试，不算硬杀。
- [ ] **构建并取证**。记录候选提交和源码树 SHA、系统 API/镜像修订、AVD ABI、两个 APK 的 SHA-256/原生库 ABI 清单（仪器包没有原生库要注明）、包名/签名/版本码/实际测试目标。复用 [`generate.py --check`](../../../scripts/migration-fixtures/generate.py) 所核验的合成夹具，缺场景由测试生成。先用 `g -PledgerMigrationQaWrites=false :app:assembleDebug :app:assembleDebugAndroidTest`，再以 `true` 构建至独立取证位置，不覆盖用于对照的 APK。验证试验在用户另行授权后由 #26 执行；证据包含输入 SHA、故障点、PID、三态/无批次、失败步骤、是否可重试、全量前后态与实际断言计数。
- [ ] **红绿矩阵 §1**。以下每个子场景有独立基线与断言；测试先用缺陷树重现关键窗口，修复后同一脚本重跑。不得把现有 31/31 宿主记录折抵本轮。

| 验收 | 独立检查点、通过证据与测试所有者 |
| --- | --- |
| R11-01 | `MigrationCrashRecoveryTest`：含转账和退款，pending 后、`afterRecordWrite`、`duringReconcile`、`afterReceiptBeforeCommit` 分别硬杀，另注入对账差额。维护前 `ROLLED_BACK`，两端余额、原单/净额、映射、配置、附件回前态，清 pending 后原源可重试。 |
| R11-02 | 同类测试，`Os.link` 前后各硬杀，检查新原件、同哈希既存原件及设备号/inode；本批目标仍在时替换文件/损坏证明，持续 `LOCKED` 且保全。 |
| R11-03 | owners 创建、半写、同步后发布前、发布后写资源前；JPEG 写入中、同步后重命名前、重命名后；截图库事务提交前后；ZIP 快照写中、同步后发布前、发布后及无 pending 冷启分别执行。实查 refs/assets、owners、临时/最终文件、主库商户图标；篡改正式意图锁定。 |
| R11-04 | 固定计划改月预算和弹窗两项，记录实际写入顺序；缺键/已有值下分别第一项后、双项后硬杀。一次性和持续性 commit 失败分别注入，比较键存在性和值，持续补偿失败锁定。成功对照读回两项计划值，并核对采集状态。 |
| R11-05 | `afterCommitBeforeReply` 杀进程，屏蔽合成源 URI 后冷启动，维护前取得真 `COMMITTED` 与匹配回执，核对完整后态、持久暂停和 pending/暂存清理；恢复同字节源再重试原确认。 |
| R11-06 | 恢复再硬杀：owner 已删但 JPEG 在、JPEG 已删而 assets 在、硬链接已解除、偏好正在补偿。回滚/提交各自覆盖 proof 已发布、暂存半清、暂存全清仍 pending、pending 已清 proof 尚在。无源重启复验相应终态；无 pending 时单列无批次。独立坏证明夹具保留目标，反复冷启 `LOCKED`，共享文件保留。 |
| R11-07 | 坏 pending/回执、主库变化却无回执、附件替换、暂停落盘失败，实际触发账单/采集/配置普通写均拒；冷启维护不得抢跑，成功恢复后新写探针可行。目标变更/句柄占用另检。用栅栏先取旧 ticket、后独占迁移、最后投递旧写，断言拒绝及新 ticket 对照可写。 |
| R11-08 | `MigrationReceiptReplayTest`：原方案 11 次与真实向导重选 11 次，两组独立成功基线。前 6 次暂停采集：同名、改名、冷启改名各两次；用户用合成状态主动恢复后，同名两次、改名两次、冷启改名一次，保持启用。每次原批次与全状态零增量；向导只显示「已导入」。旧方案配异字节/JSON、坏回执、pending、新合法异字节源另作对照，不计入 22。 |
| R11-09 | `MigrationBackupRoundTripTest`：v1–9 各跑旧 ZIP→空 A→v10→空 B；另跑完整 v10 全字段。首轮缺项和二轮目标默认分列；比对附件字节、引用归属及源可表达数据。仅主图、部分/全额退款、v7 缺键单测；篡改摘要、截断、缺文件和断引用逐例拒绝且前态不变。 |
| R11-10 | `MigrationGateUiTest`：可用高度 180 dp、系统最大字号，记录 `fontScale`、密度、窗口/Insets，确认、取消可滚到并可操作。余额断言 ¥800 全量、部分未决阻断/确认 ¥720、¥500−¥30=¥470、资产 ¥500→负债 ¥200 转 ¥40 得 ¥460/¥160 且单笔，两端未决阻断、整笔跳过两端不变。取消、方向锁、UUID 冲突、跳退款原单、共享附件、关态预览、云本地指引、独立 v27→v28 冷启和既有偏好齐验。 |

- [ ] **前后态与验收命令**。在观察点核对主库行/笔数、逐账户分值、双边转账、退款三值、商户图标、映射、回执、`migration_pending`；截图库 refs/assets、owners、文件路径/字节、临时和最终文件、报销 link 身份；比较两项偏好键和值、采集运行/持久暂停与锁。校验 SQLite 完整性与关联，允许 WAL 元数据变化。已授权时用 `python3 -B scripts/check-migration-r11.py --serial "$QA_SERIAL" --matrix R11-01:R11-10 --debug-apk <QA_APK> --test-apk <QA_TEST_APK> --evidence <Lead指定证据目录>`；各测试也可用 `qa` 包名+类名定向执行。证据输出保留合成摘要与检查点，不输出来源正文。报告逐子例成功/失败/未执行。
- [ ] **QA 门禁和 JSON/FIND 整合**。在同一候选的关态与 QA 开态跑 GATE-01/02、JSON-01–03 和 FIND-01–03（调用两层提交、真正选件并测开流、验证权限/Manifest 增量）。GATE-03 用**同签、同 QA 包、关态码大于开态码**的包在两个合成基线分别保数据覆盖：已提交保留账务/回执/媒体/偏好/采集；pending 在维护前观察真恢复状态，坏证据保持锁；随后测试普通写、ZIP 可预览且新迁移拒写。不卸载、不清理以模拟关回。
- [ ] **回滚/交接**：留存失败现场证据，关态重建；证据不全不更改生产开关。把 19 条矩阵逐项状态、源码树/包 hash、命中点及独立复审交 Lead。正式 APK 用 `apkanalyzer manifest print` 和 DEX/构建输入检查确认无 QA 控制组件、测试开态及故障钩子实现。

## Task 7 · 生产开关放行与关回交接

**Files**：`K/data/MigrationWiring.kt` 单一常量；只在确有差异时串行接管 `K/data/LedgerStore.kt`、`K/ui/{MainActivity,MigrationWizard}.kt`、`W/app.js` 的门禁或文案段。新增 `+docs/shizhang-migration-rollout.md` 记录操作、风险和关回；不在此任务改验收台账或发布。

**Interfaces**：`MIGRATION_WRITES_ENABLED` 是生产唯一开关；Store/Wiring 都拒已知只读 JSON，Activity 为关态传空 `submit`。已处理回执走独立结果。QA 开态是 T6 的隔离测试覆盖，不构成发布许可。

- [ ] **先验证门禁断言（§2）**：T6 记录 GATE-01 开流/类别恢复/句柄轮换各 0，GATE-02 新提交与快速双击一次、采集持久暂停、各类 JSON/陈旧目标拒绝，GATE-03 同包同签较高码保数据覆盖；三处入口同步并明确只接受校验 ZIP。对照 ZIP 开态「先核对备份、缺项与余额，确认后导入。导入成功后采集暂停」、关态「当前仅开放预览」、JSON「旧 JSON 仅供核对，请从旧版导出完整 ZIP 后迁移」，Web 只说明打开向导。
- [ ] **硬门禁**：同一候选源码树 R11-01–10 所有子例原始、维护前证据齐全，GATE-01–03 QA 全过，且独立复审通过之后才改 `false` 为 `true`。缺一项即保留 `false`，记录具体未验或失败原因。只有开关和与状态相符的文案可在此阶段变化；若改任何业务行为，回 T6 重跑受影响演练并复审。
- [ ] **验收/回滚**：`u data.MigrationGateTest`、`u data.MigrationReceiptProtocolTest`、`u ui.MigrationWizardTest`、`w migration-wizard`；按 T6 模拟器清单对新候选复核开态、只读 JSON、两层拒绝。预先记录关回 commit/差异、同签同包及更高 `versionCode` 的发布条件。发现异常用同一常量改回 `false` 并重建，启动恢复和回执保留，与 GATE-03 验证一致；不删数据库、pending、证明或共享文件，不把降级或卸载当回滚。

## Task 8 · 最终全量回归与验收记录

**Files**：仅 `tasks/shizhang-category-migration-acceptance.md`；发现产品失败退回对应任务修复，本任务不改业务代码。依赖 T1–T6 集成；如果 T7 已放行则针对其最终树重跑并记录开态证据，否则清楚标关态阶段验收。

- [ ] **预先固定通过条件**：记录实际测试数及跳过理由；新增门禁、恢复、JSON 与发现用例均要被执行且通过。出现失败、环境缺项或空测试集，保留红证据、不勾完成。记录图标/渠道/迁移范围外的既有行为所跑回归和报告归属。
- [ ] **最终命令**：JDK 21 / 离线，`g --rerun-tasks --no-build-cache :core:test :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug`；`w migration-wizard entry-categories popup-entry popup-isolation layout`、`npm run checks`、`npm run checks:ui` 及 `.github/workflows/android.yml` 中受影响的其余浏览器套件；`python3 -B scripts/migration-fixtures/generate.py --check`、`python3 -B scripts/check-public-source.py`、`git diff --check`。在已授权 AVD 以同一候选运行 **全量** `ANDROID_SERIAL="$QA_SERIAL" g :app:connectedDebugAndroidTest`，避免把类过滤跑当全量；保留需专门阶段/开关的 R11、GATE 独立结果。有正式构建授权且已缓存 Release 工具时用 `bash ./gradlew --offline -PledgerFork=true -PledgerAbi=arm64-v8a :app:assembleRelease`，核对正式与 QA 的合并 Manifest、命名与 DEX；禁上传、禁签发。若缺工具或用例前提，记录实际阻断与未执行范围，不能以 QA APK 替代正式包隔离证据。
- [ ] **验证写入记录**：验收页列当前开关、证据对应源码树、JVM/仪器/Web/lint 实际计数、APK 和 Manifest 校验、19 项逐项状态、失败/缺项、复审与关回步骤；原宿主 31/31 单列。在 T6/T7 未通过时保留迁移仅预览，失败后定位首个真正错误再回责任任务重跑。
- [ ] **回滚/移交**：撤回验收记录中无证据的勾选，保留原始证据链接；产品修复和关回仍归相应任务。交 Lead 按文件持有顺序分派，下一波任务收到前置接口、源码树和报告再接手。

## 覆盖自审与交接索引

| 设计验收 | 实现与验证责任 |
| --- | --- |
| R11-01–07 | T1 恢复与资源；T2 启动观察、互斥和输入状态；T6 分检查点执行并取证。 |
| R11-08 | T2 回执协议、T3 真实重选接线、T6 两组各 11 次和独立对照。 |
| R11-09 | T1/T2 ZIP 恢复与校验、T6 v1–9/v10 往返。 |
| R11-10 | T2/T3/T4 入口、余额与文案、T6 短屏与旧库升级。 |
| GATE-01–03 | T2/T3/T4 守卫与文案；T6 QA 开关和覆盖对照；T7 放行和关回，T8 重验。 |
| JSON-01–03 | T2 单份快照与拒写、T3 解码/原生集成、T6 双入口取证。 |
| FIND-01–03 | T5 原生发现与精确查询、T3 原生接线、T4 Web 引导、T6 清单和提供程序取证。 |

交 Lead 核对 8 个批次，19 项验收，5 个 Review Focus 均有归属。历史设计引用不可用时按实际代码位置修正任务引用；发现不可复现的候选范围时缩小到真实授权面，不改权限。所有恢复故障点、重放和 Gate 结果均须以本轮运行证明。

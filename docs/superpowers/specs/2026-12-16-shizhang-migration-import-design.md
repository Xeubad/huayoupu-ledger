# 拾账｜迁移写入验收、旧 JSON 预览与备份发现设计

> **2026-12-16 用户决策：** 取消第 1 节的 R11 全量故障演练，不再以演练结果作为放行依据；正式包 `asia.xeu.shizhang` 直接开启迁移写入（`LEDGER_MIGRATION_WRITES=true`，隔离 QA 沙盒仍按参数控制），版本 2.2.0。验收以真实旧版完整备份 ZIP 能成功导入为准。第 1 节的故障用例保留为未执行的风险清单，演练用例已删除。

2026-12-16 · 独立复核后修订，待复审 · 源码基线 `master` / `e932a40`。沿用分类迁移设计的 2C 分流。空账本做完整迁移核对，非空账本做合并、冲突与余额核对。当前写入开关为 `false`。R11 优先验证真实 Android 持久层，带账户旧 JSON 的预览和旧备份发现可在开关关闭时独立实现。本文的故障用例与验收项均待执行。证据见 [分类迁移设计](2026-12-14-shizhang-category-migration-design.md)、[阶段验收:5](../../../tasks/shizhang-category-migration-acceptance.md#L5)、[MigrationWiring.kt:13](../../../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt#L13)。

## 1. R11 全量故障演练

### 现有覆盖与补齐范围

阶段验收已记录宿主 SQLite **31/31**，含 7 个硬中断场景、22 次重复执行零增量和合成旧 ZIP v1–9。这里以 Android 的进程终止、冷启动和真实文件系统结果作为放行依据。证据见 [阶段验收:13](../../../tasks/shizhang-category-migration-acceptance.md#L13)、[阶段验收:18](../../../tasks/shizhang-category-migration-acceptance.md#L18)、[阶段验收:21](../../../tasks/shizhang-category-migration-acceptance.md#L21)。

| `app/src/androidTest` 现有覆盖 | 需新增或补跑的证据 |
| --- | --- |
| `MigrationRecoveryTest` 校验 v7 缺键及退款历史的真实 SQL 编解码，并在内存 SQLite 中检查两端转账、失败回滚、回执重试和损坏。 [MigrationRecoveryTest.kt:12](../../../app/src/androidTest/java/net/ankio/ledger/data/MigrationRecoveryTest.kt#L12)、[MigrationRecoveryTest.kt:98](../../../app/src/androidTest/java/net/ankio/ledger/data/MigrationRecoveryTest.kt#L98) | 当前 `LedgerStore` 接线、文件型 `ledger.db`、真正终止应用进程后的启动恢复。 |
| `LedgerArchiveTest` 覆盖旧引擎的空库复核、去重、暂停失败和对账失败回滚，也覆盖普通 ZIP 往返与损坏输入。 [LedgerArchiveTest.kt:87](../../../app/src/androidTest/java/net/ankio/ledger/data/LedgerArchiveTest.kt#L87)、[LedgerArchiveTest.kt:126](../../../app/src/androidTest/java/net/ankio/ledger/data/LedgerArchiveTest.kt#L126)、[LedgerArchiveTest.kt:180](../../../app/src/androidTest/java/net/ankio/ledger/data/LedgerArchiveTest.kt#L180)、[LedgerArchiveTest.kt:218](../../../app/src/androidTest/java/net/ankio/ledger/data/LedgerArchiveTest.kt#L218)、[LedgerArchiveTest.kt:288](../../../app/src/androidTest/java/net/ankio/ledger/data/LedgerArchiveTest.kt#L288) | v28 提交引擎的前后态、`migration_pending`、回执、跨库补偿、旧 ZIP v1–9 与 v10 往返。 |
| `RefundBackupTest` 覆盖退款历史的中断与截图引用回滚，`ScreenshotStorageTest` 覆盖共享引用和旧 BLOB 回填。 [RefundBackupTest.kt:17](../../../app/src/androidTest/java/net/ankio/ledger/data/RefundBackupTest.kt#L17)、[RefundBackupTest.kt:91](../../../app/src/androidTest/java/net/ankio/ledger/data/RefundBackupTest.kt#L91)、[ScreenshotStorageTest.kt:36](../../../app/src/androidTest/java/net/ankio/ledger/data/ScreenshotStorageTest.kt#L36)、[ScreenshotStorageTest.kt:95](../../../app/src/androidTest/java/net/ankio/ledger/data/ScreenshotStorageTest.kt#L95) | owners 意图、截图文件、截图库引用和报销原件硬链接各自的独立持久化窗口，及对旧共享引用的保护。 |
| `UnifiedControlsUiTest` 覆盖本地入口、选取后取消和云端下载指引，`RestoreConsistencyTest` 覆盖普通本地 ZIP 和内存云端往返。 [UnifiedControlsUiTest.kt:154](../../../app/src/androidTest/java/net/ankio/ledger/UnifiedControlsUiTest.kt#L154)、[UnifiedControlsUiTest.kt:174](../../../app/src/androidTest/java/net/ankio/ledger/UnifiedControlsUiTest.kt#L174)、[UnifiedControlsUiTest.kt:185](../../../app/src/androidTest/java/net/ankio/ledger/UnifiedControlsUiTest.kt#L185)、[RestoreConsistencyTest.kt:113–114](../../../app/src/androidTest/java/net/ankio/ledger/data/RestoreConsistencyTest.kt#L113-L114) | 测试入口驱动新引擎、冷启动前的全局写保护和成功后采集暂停，回归本地普通合并及云备份指引。 |

### 环境与取证

1. 按用户决策，另获演练授权后，用本机 ARM64 镜像新建一台 Android 15 级空白离线 AVD，以可用镜像为准。用已有 SDK、JDK 和依赖运行 `./gradlew --offline -PledgerDeviceSandbox=true -PledgerAbi=arm64-v8a :app:assembleDebug :app:assembleDebugAndroidTest`。记录实际 API、镜像标识与修订号、AVD 运行 ABI、两个 APK 的原生库 ABI 清单（仪器包无原生库时如实记录）、候选提交与源码树 SHA、两个 APK 的 SHA-256、QA 包、仪器包及实际 `targetPackage`。核对 QA 目标为 `asia.xeu.shizhang.deviceqa`。缺镜像或离线依赖时记录阻塞。证据见 [app/build.gradle.kts:20–21](../../../app/build.gradle.kts#L20-L21)、[app/build.gradle.kts:85](../../../app/build.gradle.kts#L85)、[app/build.gradle.kts:112](../../../app/build.gradle.kts#L112)、[app/build.gradle.kts:143](../../../app/build.gradle.kts#L143)。
2. 白名单限这台 AVD、指定 QA/仪器包及其自有数据、合成提供程序与可重建夹具。各例从独立合成基线开始，复用同一 AVD。系统和应用权限保持原状。禁止联网、启用无障碍/通知访问/录屏采集/云服务、挂载个人目录或读取真实数据。用合成偏好和无采集副作用的探针触发采集写路径。测试入口、开态和故障钩子仅编入 QA，正式 APK 的构建产物须核验这些入口均不存在。证据见 [合成夹具说明:3](../../../scripts/migration-fixtures/README.md#L3)、[MigrationFiles.kt:12–14](../../../app/src/main/java/net/ankio/ledger/data/MigrationFiles.kt#L12-L14)。
3. QA 控制端独立于被测应用进程。控制端设置单个具名故障点，等目标线程到点阻塞，硬杀该进程并确认旧 PID 退出，再冷启动并确认新 PID。恢复再中断用同一办法，异常抛出试验单独执行。将真实 `recover` 的结果透传给 QA 观察点。该点须在普通写入及现有启动维护之前冻结，含 `LedgerStore` 的打开后回填、`LedgerApp` 的类别恢复、业务修补、截图清理和采集队列恢复。记录真实 `ROLLED_BACK`、`LOCKED` 或 `COMMITTED`、批次、失败步骤与原因、是否允许再次恢复或重新提交。无待恢复批次时单列无恢复结果。观察口只读取证，`LOCKED` 时同样可用，取证后才允许启动流程按真实门禁继续。当前 Wiring 将结果折叠成 Boolean。证据见 [MigrationWiring.kt:42–52](../../../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt#L42-L52)、[LedgerStore.kt:178–194](../../../app/src/main/java/net/ankio/ledger/data/LedgerStore.kt#L178-L194)、[LedgerApp.kt:24–73](../../../app/src/main/java/net/ankio/ledger/LedgerApp.kt#L24-L73)。
4. 每例保存输入原字节摘要、检查点、故障方式、PID、恢复结果与逻辑差异。对比 `ledger.db` 的业务行和笔数、逐账户整数分、转账双边、退款原单/累计/净额、商户图标、映射、回执、`migration_pending`。对比 `screenshots.db` 的 `refs/assets`、owners 意图、附件路径/字节 SHA-256、临时和最终文件，以及报销原件硬链接的设备号和 inode。比较 `monthly_budget.expense_limit_cents`、`result_popup.snapshot` 的键存在性及值、采集运行与持久暂停状态、写锁。另查 SQLite 完整性和关联，允许 SQLite/WAL 事务元数据变化。证据见 [MigrationSql.kt:16–59](../../../app/src/main/java/net/ankio/ledger/data/MigrationSql.kt#L16-L59)、[MigrationSnapshot.kt:74](../../../app/src/main/java/net/ankio/ledger/data/MigrationSnapshot.kt#L74)、[MigrationFiles.kt:100–145](../../../app/src/main/java/net/ankio/ledger/data/MigrationFiles.kt#L100-L145)。

### 放行前须完成的恢复改动

当前引擎持久化 pending 后暂停采集并暂存资源。主库业务、对账和回执同一事务提交。无回执时校验主库前态再补偿外部资源，有匹配回执时校验提交后态。证据不足进入 `LOCKED`。`originals/` 报销原件用同卷 `Os.link`，截图从 `images/` 解出后经临时 JPEG 重命名落位，再单独提交截图库引用。商户图标进入主库。证据见 [MigrationCommit.kt:105–125](../../../app/src/main/java/net/ankio/ledger/data/MigrationCommit.kt#L105-L125)、[MigrationCommit.kt:154–187](../../../app/src/main/java/net/ankio/ledger/data/MigrationCommit.kt#L154-L187)、[MigrationFiles.kt:77–99](../../../app/src/main/java/net/ankio/ledger/data/MigrationFiles.kt#L77-L99)、[MigrationRelated.kt:63–71](../../../app/src/main/java/net/ankio/ledger/data/MigrationRelated.kt#L63-L71)。

- **原子发布 owners 意图**。当前直接创建正式文件，再写入同步，硬杀可能留下空文件或截断 JSON。改为在本批目录写临时文件，内容绑定批次、owner、媒体哈希和预期归属，自带内容校验。先完成文件同步，再同目录原子改名发布并同步目录，最后才允许改截图文件或引用。恢复仅解析已发布且校验通过的意图。未发布临时文件按本批范围回收。正式意图校验失败时保持 `LOCKED` 并保全可疑文件。迁移 JPEG 临时名也绑定批次，正式资产仍按既有哈希路径管理。证据见 [MigrationFiles.kt:54–57](../../../app/src/main/java/net/ankio/ledger/data/MigrationFiles.kt#L54-L57)、[MigrationFiles.kt:77–89](../../../app/src/main/java/net/ankio/ledger/data/MigrationFiles.kt#L77-L89)、[MigrationFiles.kt:111–130](../../../app/src/main/java/net/ankio/ledger/data/MigrationFiles.kt#L111-L130)、[ScreenshotStore.kt:26–48](../../../app/src/main/java/net/ankio/ledger/data/ScreenshotStore.kt#L26-L48)。
- **按 owner/hash 幂等补偿**。当前删 owner、删 JPEG、删无引用 `assets` 可被硬杀打断。用已校验且持久化的 owner/hash 定向清理。先核对本批 owner 归属，释放后按哈希重新查其他 refs。owner 已不存在时仍完成后续核验。有既存或共享 ref 时保留并验证对应 assets 行和文件。仅在无引用且可证明由本批创建时回收资产与文件。发现归属矛盾或证明不足则锁定。恢复清 pending 前逐一核对本批涉及的 refs、assets、临时和最终文件以及共享附件，覆盖当前可达媒体快照遗漏的孤立资产。证据见 [ScreenshotStore.kt:96–100](../../../app/src/main/java/net/ankio/ledger/data/ScreenshotStore.kt#L96-L100)、[ScreenshotStore.kt:155–162](../../../app/src/main/java/net/ankio/ledger/data/ScreenshotStore.kt#L155-L162)、[MigrationCommit.kt:115–118](../../../app/src/main/java/net/ankio/ledger/data/MigrationCommit.kt#L115-L118)。
- **使清理可重入**。两种终态在完成逻辑和媒体核验后、动暂存前，将绑定 pending 与批次的已校验恢复证明同步原子落盘。证明保存在后续清理范围之外，包含终态、回执绑定或前态摘要、本批受影响的 owner/hash、原件落位身份和共享保留规则。清理途中或清完后再次启动时先校验该证明及实际终态，再继续清理和清 pending，证明保留到 pending 确认清除。另覆盖 pending 已清而证明未回收的窗口。缺暂存单独出现时依实际终态判断。目标硬链接已不存在时当前逻辑会跳过目标，验证 `LOCKED` 的独立夹具必须保留我方目标且故意损坏归属证据。证据见 [MigrationCommit.kt:120–125](../../../app/src/main/java/net/ankio/ledger/data/MigrationCommit.kt#L120-L125)、[MigrationFiles.kt:135–139](../../../app/src/main/java/net/ankio/ledger/data/MigrationFiles.kt#L135-L139)。
- **回收早期输入快照**。当前 ZIP 进入随机缓存时可能尚无 pending。迁移专用输入缓存用独立目录及本次尝试标识，使用中的快照由持有方保护，关联 pending 后纳入本批管理。前台退出和冷启动均可回收已证明无人持有、无待恢复引用的孤立缓存。硬杀覆盖写入中、同步后且发布前、重命名后，以及无 pending 的冷启动和回收再中断。检查不误删普通恢复缓存、仍被引用的快照、用户源或既有文件。证据见 [ArchiveManifest.kt:71–89](../../../app/src/main/java/net/ankio/ledger/data/ArchiveManifest.kt#L71-L89)。

### 回执重放协议

当前 `batchId` 绑定来源、目标与决策。提交后重选会产生不同的目标快照。引擎当前在真实文件预览前按方案摘要查回执，Wiring 又可能据此暂停采集，向导则按新方案批次校验。以下协议用于预览重选与原方案重试。证据见 [MigrationPlanner.kt:25–26](../../../app/src/main/java/net/ankio/ledger/data/MigrationPlanner.kt#L25-L26)、[MigrationCommit.kt:128–146](../../../app/src/main/java/net/ankio/ledger/data/MigrationCommit.kt#L128-L146)、[MigrationWiring.kt:64–73](../../../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt#L64-L73)、[MigrationReview.kt:20–31](../../../app/src/main/java/net/ankio/ledger/ui/MigrationReview.kt#L20-L31)。

1. 从当前 URI 取得单份受限、不可变快照。实际校验 ZIP 外层、版本、内容、摘要和引用，计算原字节 SHA-256。原方案重试须再核对该 SHA 与原确认方案相同。重试时 SHA 不符、迁移提交收到 JSON 或收到损坏 ZIP，均在查看 pending、历史回执和暂停采集之前按输入错误拒绝。向导重新选择字节不同但合法的 ZIP 时，以它自己的 SHA 查询，与旧方案无关。向导选 JSON 走第 3 节的只读路径。
2. 在同一目标的受保护只读状态先检查 pending，再按真实 SHA 只读查历史回执。pending 显示「待恢复」，交既有恢复流程。坏回执显示「回执校验失败」，保留失败证据并禁止提交。无回执才进入新计划。复用现有校验，按来源 SHA 读回执，验证来源与回执正文的绑定摘要、回执格式、批次一致性及 `COMMITTED` 状态。证据见 [MigrationSql.kt:53–59](../../../app/src/main/java/net/ankio/ledger/data/MigrationSql.kt#L53-L59)。
3. 命中有效回执即在原生预览展示「已导入」与原 `COMMITTED` 批次，结束新提交。旧方案直接重试也返回同一历史回执，使用独立的历史回执结果路径。新提交仍核对 `planId`、决策、目标快照及回执批次，实际事务内复验目标。已经暂停的采集继续暂停。用户在成功后主动恢复采集时，两个重放入口均保留该状态和偏好。首次新迁移仍须确认持久暂停。

### 故障矩阵

| 验收项 | 输入、注入点与通过条件 |
| --- | --- |
| [ ] R11-01 · 主库事务 | 用含双边转账和退款的夹具，在 pending 持久化后、`afterRecordWrite`、`duringReconcile`、`afterReceiptBeforeCommit` 分别硬杀，另注入确定的对账差额异常。维护前观察到 `ROLLED_BACK`，主库、两端余额、退款、映射、配置与附件均回到前态，pending 清除，原源重新提交可通过。 |
| [ ] R11-02 · 报销原件 | 同一夹具含新原件与既有同哈希原件。分别在 `Os.link` 前后硬杀，校验 `ROLLED_BACK`、设备号/inode、哈希与归属，既有原件保留。另在我方已落位且目标仍在时替换目标文件，或损坏独立归属证明，须持续 `LOCKED` 并保全可疑及共享文件。 |
| [ ] R11-03 · 截图库与输入缓存 | 新图和共享同哈希图并存。分别在 owners 临时文件刚创建、写到一半、同步后发布前、发布后资源写入前、临时 JPEG 写入中、同步后重命名前、重命名后，以及截图事务提交前后硬杀。迁移 ZIP 快照另测写入中、同步后发布前、发布后和无 pending 冷启动。维护前实查 owners、refs/assets、临时及最终文件、主库商户图标。正常批次中断可回滚，无批次缓存场景无恢复结果且孤立缓存收净。篡改已发布意图须 `LOCKED`，保留归属不明资产。 |
| [ ] R11-04 · 两项偏好 | 固定同一个计划明确接纳有差异的月预算和结果弹窗，探针确认两项实际写入并记下实际顺序。分别用两项缺键、两项已有值的基线，在第一项写后和两项写后终止，再用一次性、持续性 `commit` 失败夹具覆盖写入和补偿。一次性失败在补偿证据齐备时可达 `ROLLED_BACK`，原来无键仍无键，原有值完全相等。持续恢复写入失败保持 `LOCKED`，普通写禁止，记录采集及落盘状态。成功对照两项均读回计划值。 |
| [ ] R11-05 · 已提交未响应 | 在 `afterCommitBeforeReply` 硬杀，冷启动前使源 ZIP 不再可用。维护前须观察真实 `COMMITTED` 和匹配回执，核对账务、附件归属、偏好与持久采集暂停，pending 和暂存均清。再提供相同字节验证原确认方案返回原回执。 |
| [ ] R11-06 · 恢复再中断 | 从独立前态或后态重复故障。分别硬杀于回滚刚删本批 owner 且 JPEG 仍在、JPEG 已删且 assets 行仍在、硬链接已解除和偏好正在补偿。对回滚与已提交两支分别在持久证明发布后、暂存部分清理、暂存全清且 pending 仍在、pending 已清且证明尚在时硬杀。下一次无源冷启动在维护前取证。pending 仍在时须报告对应的真实 `ROLLED_BACK` 或 `COMMITTED`。pending 已清时须确认无待恢复批次、复核相应终态及证明，再回收该证明。两支都保留共享文件，回收本批残留。另用目标仍在且证明确实损坏的夹具验证反复冷启均为 `LOCKED`，并保全文件。 |
| [ ] R11-07 · 损坏与互斥 | 分别注入坏 pending、坏回执、主库已变化而缺回执、替换附件、采集暂停落盘失败。① 当次进程发现异常即锁，实际触发普通账单、采集、配置写，三者均拒绝。② 暂停落盘失败时记录写入返回和键值，确认普通写仍锁，保留可供恢复的持久证据。③ 冷启动先执行真实恢复，维护及普通写禁止先行，证据仍坏则保持 `LOCKED`。④ 仅在恢复及暂停证据齐备后运行新的普通写探针，成功迁移的采集仍暂停。另用目标快照变化、句柄占用分别拒绝陈旧确认。以可控栅栏安排设置写 ticket 先入队、迁移取得排他并提交、解锁后旧 ticket 才执行，验过期被拒、最终值为迁移值，并以新 ticket 对照可写。证据见 [MigrationWiring.kt:24–52](../../../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt#L24-L52)、[MigrationWiring.kt:73–76](../../../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt#L73-L76)、[MigrationGate.kt:9–22](../../../app/src/main/java/net/ankio/ledger/data/MigrationGate.kt#L9-L22)、[LedgerStore.kt:134–145](../../../app/src/main/java/net/ankio/ledger/data/LedgerStore.kt#L134-L145)。 |
| [ ] R11-08 · 22 次零增量 | 两组各从独立的首次提交成功且采集已持久暂停的合成基线开始。第一组用原确认方案重试 **11 次**，第二组经真实向导重新选择 **11 次**。每组前 6 次保持暂停，依次做同名、改名、冷启动后改名重放，各两次。用户主动恢复采集后，以同名两次、改名两次、冷启动后改名一次完成后 5 次，采集全程维持启用。两条入口均取得原 `COMMITTED` 批次，真实向导显示「已导入」且不出现新确认。每次前后断言业务行和笔数、逐账户整数分、两端转账、退款原单/累计/净额、文件路径和字节、`refs/assets`、`monthly_budget.expense_limit_cents` 和 `result_popup.snapshot` 的键存在性和值、采集状态、pending、回执及实体映射均无增量或变化。另跑独立对照，不计入 22 次。旧计划配异字节合法 ZIP 或 JSON URI 须先拒绝且不查回执。坏回执与 pending 分别只读阻断。真实向导重选不同合法 ZIP 只查询其实际 SHA，无回执时进入正常预览。对照也须无迁移写入或采集副作用。宿主重复预期见 [expectations.py:162–176](../../../scripts/migration-fixtures/expectations.py#L162-L176)。 |
| [ ] R11-09 · 旧 ZIP 与 v10 往返 | 每个内层 v1–9 独立跑 `旧 ZIP → 空目标 A → v10 ZIP → 另一空目标 B`，比较源版本可表达的字段、附件字节、引用与归属。首轮标出老包未提供的预算、排序、商户等项，二轮单列 v10 导出时生成的目标默认值。另用完整合成 v10 做全字段往返单测与 Android 对照，覆盖账户、双边转账、渠道、分类排序、预算、商户及图标、模板、退款、附件引用与摘要。分别输入仅旧主图、部分/全额退款、v7 缺键，以及篡改摘要、截断、缺文件、断引用包。前三类按可表达数据核对，坏包逐例拒绝且保留前态。证据见 [ArchiveManifest.kt:159–183](../../../app/src/main/java/net/ankio/ledger/data/ArchiveManifest.kt#L159-L183)、[ArchiveManifest.kt:202–226](../../../app/src/main/java/net/ankio/ledger/data/ArchiveManifest.kt#L202-L226)、[MigrationSnapshot.kt:45–57](../../../app/src/main/java/net/ankio/ledger/data/MigrationSnapshot.kt#L45-L57)、[MigrationSnapshot.kt:235–246](../../../app/src/main/java/net/ankio/ledger/data/MigrationSnapshot.kt#L235-L246)。 |
| [ ] R11-10 · 余额、布局与入口 | 为空账本和非空账本分别准备 2C 合成账户流水及选择脚本。扣除安全区后的可用内容固定为 180 dp 高，使用镜像系统最大字号档，记录实际 `fontScale`、密度、窗口度量和系统栏 Insets。确认、取消均须可滚动到且可操作。源期末 ¥800、流水净额 ¥600，全量后 ¥800。部分跳过无明确期末金额时阻断，确认 ¥720 后为 ¥720。既有账户 ¥500 加确认去重后的 −¥30 为 ¥470。资产 A ¥500 向负债 B ¥200 转 ¥40，两端影响各 −4000 分，期末分别 ¥460 和 ¥160，只新增一笔转账。单端未确认或跳过一端账户时阻断。跳过整笔转账时两端余额均不变。另测取消、方向锁、同 UUID 异内容、退款原单跳过、共享附件、关态只预览及云恢复本地指引。用独立 v27 合成库升级至 v28 冷启动，对比商户手选、品牌解绑、无名档案及分类引用和历史账务。证据见 [分类迁移设计](2026-12-14-shizhang-category-migration-design.md)、[阶段验收:25](../../../tasks/shizhang-category-migration-acceptance.md#L25)、[expectations.py:85–97](../../../scripts/migration-fixtures/expectations.py#L85-L97)、[expectations.py:126–134](../../../scripts/migration-fixtures/expectations.py#L126-L134)。 |

## 2. 迁移写入门禁

### 放行与关回

- 放行须有同一候选源码树的 R11-01 至 R11-10 维护前原始证据、GATE-01 至 GATE-03 的 QA 对照结果，以及独立复审通过。尤其须实证跨库回滚、无输入冷启动、坏证明锁定、22 次零增量及成功后持久暂停。任何一项缺失，`MIGRATION_WRITES_ENABLED` 保持 `false`。通过后只将同一生产常量由 `false` 改为 `true`，复核正式构建只接受已验证的 ZIP。保留一处改回 `false` 并重建的路径。已安装版本通过同签同包、版本码允许覆盖的关态包关回，覆盖保留数据及启动恢复能力。证据见 [MigrationWiring.kt:13](../../../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt#L13)、[MigrationWiring.kt:42–52](../../../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt#L42-L52)。
- **`LedgerStore.applyMigration`** 在开流、类别恢复和句柄轮换前拒绝关态与已知只读 JSON。开态用已校验的同一 ZIP 快照执行只读历史回执分支。仅对需要新提交的计划执行类别恢复、轮换写句柄与排他提交。维护可能改变目标，轮换后仍须复核目标及事务内对账。**`MigrationWiring.submit`** 独立执行同一门禁和来源检查，直接调用也不能绕过。校验失败属于当前输入错误，历史回执及启动恢复走各自的结果分支。**`MainActivity`** 继续由同一开关控制可空 `submit`。向导确认动作要求已验证的 ZIP 与当前方案匹配，历史回执走独立结果，实际新提交 `COMMITTED` 后才通知账本刷新。证据见 [LedgerStore.kt:112–126](../../../app/src/main/java/net/ankio/ledger/data/LedgerStore.kt#L112-L126)、[MigrationWiring.kt:59–76](../../../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt#L59-L76)、[MainActivity.kt:42–46](../../../app/src/main/java/net/ankio/ledger/ui/MainActivity.kt#L42-L46)、[MigrationReview.kt:20–31](../../../app/src/main/java/net/ankio/ledger/ui/MigrationReview.kt#L20-L31)。
- 原生开态 ZIP 文案为「先核对备份、缺项与余额，确认后导入。导入成功后采集暂停」。关态 ZIP 为「当前仅开放预览」。旧 JSON 始终显示「旧 JSON 仅供核对，请从旧版导出完整 ZIP 后迁移」。原生引导、最终确认、本地恢复引导同用该状态。Web 入口的小字改为「选择备份，核对账单与账户余额」，保留桥不可用时的版本提示。桥空返回或失败只提示无法打开，返回 `ok` 只提示已打开原生向导，导入结果由原生展示。证据见 [MigrationWizard.kt:110–122](../../../app/src/main/java/net/ankio/ledger/ui/MigrationWizard.kt#L110-L122)、[MigrationWizard.kt:343](../../../app/src/main/java/net/ankio/ledger/ui/MigrationWizard.kt#L343)、[MainActivity.kt:831–834](../../../app/src/main/java/net/ankio/ledger/ui/MainActivity.kt#L831-L834)、[app.js:1101–1111](../../../app/src/main/assets/web/app.js#L1101-L1111)。

| 验收项 | 输入、操作与通过条件 |
| --- | --- |
| [ ] GATE-01 · 关态与文案 | 同一合成 ZIP 分别经 Web 入口、系统文件选取后的本地恢复、原生向导预览。关态均可核对且无写入动作。直调 Store 和 Wiring，均为 `BLOCKED`、URI 开流 0 次、类别恢复及句柄轮换 0 次。比对 R11 全量前后态。用桥替身分别返回空、失败和 `ok`，逐例核对 Web 反馈，三个原生位置再验关态 ZIP、开态 ZIP、旧 JSON 文案。 |
| [ ] GATE-02 · 开态终审 | 经真实向导提交一个已核对 ZIP，快速双击确认。须只提交一次，原生回执批次与新计划一致，余额、行及媒体与合成预期一致，采集持久暂停。分别让目标变旧、传已知只读 JSON、传 ZIP 旧计划配 JSON URI。逐例核对原生和两层直调拒绝、开流次数及全量前后态，后两者按 JSON-03 取证。重选成功源只展示原回执。 |
| [ ] GATE-03 · 保数据关回 | 准备同签、同 `asia.xeu.shizhang.deviceqa` 包名的开态与关态 APK。核对签名证书、包名、SHA-256 和 `versionCode`，关态码取大于开态，系统以保数据覆盖方式接受。分别从已成功提交和有 pending 的合成基线覆盖。已提交基线保留账务、附件、回执、配置与采集状态。pending 基线在维护前取得真实恢复状态，校验回滚前态或已提交后态，证据不足保持 `LOCKED`。首个正常写探针到达时，恢复和门禁已生效。再次选 ZIP 可预览，新提交关闭。 |

## 3. 带账户旧 JSON 的只读预览

### 入口、身份与版本能力

当前普通恢复按内容嗅探 ZIP。旧 JSON 解码后，带账户、转账、默认账户或流水账户关联时，`canMergeLegacyJson()` 不通过，现分支打开未携带所选 URI 的引导页。普通无资产关联 JSON 经明确确认和普通合并。本次让恢复入口与迁移向导共享一次选件快照和内容分类，再把带关联的旧 JSON 交 `MigrationPlanner` 与 `ImportPreview`／Review 做只读预览。证据见 [MainActivity.kt:740–746](../../../app/src/main/java/net/ankio/ledger/ui/MainActivity.kt#L740-L746)、[MainActivity.kt:848–874](../../../app/src/main/java/net/ankio/ledger/ui/MainActivity.kt#L848-L874)、[MigrationReview.kt:8–10](../../../app/src/main/java/net/ankio/ledger/ui/MigrationReview.kt#L8-L10)。

- 从受限私有暂存取得单一不可变快照。同一选择请求只开提供程序原始流一次，由同一字节得到实际格式、SHA-256、版本、原始分区存在性和解码结果。预览与提交使用同一快照身份。重新选择即按新输入计算身份。文件名、扩展名与 MIME 仅用于展示及自动发现，格式由内容决定。已识别的 ZIP 按 ZIP 完整验证，验证失败报告损坏，停止解析。JSON 继续用 `LedgerBackup.decode` 的 `simple-ledger` 与整数版本 1–9 边界，最多 **16,777,216 字节**。拟在解析前启用严格 UTF-8 解码，非法、截断序列直接拒绝。目前 `toString(Charsets.UTF_8)` 可产生替代字符。裸 v10 JSON 格式拒绝，v10 完整 ZIP 仍走 ZIP 路径。证据见 [LedgerBackup.kt:22](../../../app/src/main/java/net/ankio/ledger/data/LedgerBackup.kt#L22)、[LedgerBackup.kt:253–273](../../../app/src/main/java/net/ankio/ledger/data/LedgerBackup.kt#L253-L273)、[ArchiveManifest.kt:159–167](../../../app/src/main/java/net/ankio/ledger/data/ArchiveManifest.kt#L159-L167)。
- `ZIP` 与 `LEGACY_JSON_READ_ONLY` 是由内容验证得出的来源类型，贯穿快照、`ImportPreview`、方案和 Review。普通恢复中符合原合并约束且通过原始字段检查的旧 JSON 继续走独立的显式确认和去重流程。迁移向导内的 JSON 预览一律标为 `LEGACY_JSON_READ_ONLY`。应用 `canMergeLegacyJson()` 前检查原始分区及资产字段的版本资格。低版本出现超出版本能力且实际声明关联的资产字段时，直接报格式错误。空数组、空对象、`null` 或中性零值只在键所属字段允许对应空值时视为没有关联。错误类型也拒绝。这样 v1 声明非空账户、v7 夹带转账及低版本账单声明账户效应时均不能进入普通合并。
- 已知 `LEGACY_JSON_READ_ONLY` 在 Store 和 Wiring 入口各自返回 `BLOCKED`，早于开 URI、恢复类别、轮转句柄及所有迁移副作用。声明为 ZIP 的计划配实际 JSON URI 或篡改内容，须经实际开流和校验识别，在查询历史回执、暂停采集、轮换数据库句柄或开始写入前拒绝。Store 将真实验证过的同一快照交给 Wiring，Wiring 直调 URI 同样独立验证，无回读第二份流。只读结果不能变成提交确认。证据见 [LedgerStore.kt:112–126](../../../app/src/main/java/net/ankio/ledger/data/LedgerStore.kt#L112-L126)、[MigrationWiring.kt:59–76](../../../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt#L59-L76)、[MigrationReview.kt:20–31](../../../app/src/main/java/net/ankio/ledger/ui/MigrationReview.kt#L20-L31)。

| 旧 JSON 版本 | 可展示及核对的资产数据 |
| --- | --- |
| v1 | 核对该版的账单、金额和可用退款信息。账户、默认账户、账户关联与转账标明该版本不适用。 |
| v2–5 | 可展示来源账户及整数分期末余额。流水与账户未关联，无法用流水验证账户期末余额。默认账户、渠道默认和转账不适用。 |
| v6 | 可核对流水账户、账户效应和默认账户，关联不存在时报告断引用。渠道默认与双边转账不适用。 |
| v7 | 在 v6 基础上核对渠道默认账户。版本允许但文件未提供的可选分区显示「备份未提供」。双边转账不适用。 |
| v8–9 | 在前述基础上核对转出/转入账户、两端分值与方向，区分转账分区为空和有记录。按实际字段展示计入资产标志。 |

v2 起 `accounts` 数组必填，v8 起 `transfers` 数组也必填。两者允许合法空数组，缺键或类型错误按格式错误阻断。仅可选分区的缺失允许继续预览和试算。证据见 [LedgerBackup.kt:321–347](../../../app/src/main/java/net/ankio/ledger/data/LedgerBackup.kt#L321-L347)、[LedgerBackup.kt:348–381](../../../app/src/main/java/net/ankio/ledger/data/LedgerBackup.kt#L348-L381)。

### 媒体预算、缺项与试算

- **历史内嵌图** 来自 `histories[UID][].image`。当前限制为 Base64 文本最多 7,000,000 字符、解码后非空且最多 5 MiB，并通过历史关联校验。拟逐图严格校验 Base64，先检查压缩字节预算，再通过实际内容识别和解码验证 JPEG 或 PNG。拟限单边 4,096 像素、每图 4,194,304 像素、全份解码压缩字节累计 12 MiB、原始像素累计 16,777,216。一次只处理一张，解码像素缓冲最多 16 MiB，媒体增量缓冲峰值（压缩字节、像素及暂存）最多 32 MiB，独立于 16 MiB 的原始文件大小限制。将历史元数据与图片验证分开处理，验证后释放缓冲，预览模型只留计数、长度和摘要。预算在分配和解码前检查，校验失败见下段。整个过程不写正式截图库或截图引用。上述媒体预算为本设计阈值，须在 QA 取证。证据见 [LedgerBackup.kt:57–64](../../../app/src/main/java/net/ankio/ledger/data/LedgerBackup.kt#L57-L64)、[LedgerBackup.kt:405–431](../../../app/src/main/java/net/ankio/ledger/data/LedgerBackup.kt#L405-L431)。
- **报销声明与原件** 分开展示标记笔数、附件声明数和实际核验原件数。旧 JSON 可验证报销元数据、原件声明与账单关系。仅有声明时逐项显示「缺原件」，可核验的历史内嵌图单列，独立于报销原件。只有 ZIP 中验证了正文、长度和摘要的附件才计作已核验原件。证据见 [LedgerBackup.kt:432](../../../app/src/main/java/net/ankio/ledger/data/LedgerBackup.kt#L432)、[ReimbursementStore.kt:66–108](../../../app/src/main/java/net/ankio/ledger/data/ReimbursementStore.kt#L66-L108)、[ArchiveManifest.kt:220–226](../../../app/src/main/java/net/ankio/ledger/data/ArchiveManifest.kt#L220-L226)。
- **阻断错误** 包括不可识别格式、坏 UTF-8、错误字段类型、超输入或图片预算、坏 Base64、内容并非有效支持图片、数据断引用及不满足版本资格。报告具体错误，不生成试算方案。**可预览缺项** 包括版本支持但备份未提供的分区、合法附件声明缺原件。其他合法实体照常查看和试算，受影响实体和余额显示「无法核对」，完整性不得标为完整。**版本不适用** 单列，不计成文件损坏或版本内缺项。目标缺库、存在 pending 或目标版本不支持时只展示来源，无目标试算。预览路径不开写库、不创建或升级数据库、不触发类别维护；pending 仅提示待恢复。
- 目前 `MigrationPlanner` 遇任何 source issue 跳过规划，Review 的附件计数把「引用缺失」固定为 0。拟拆分阻断错误和可预览缺项，保留其传递范围和受影响的实体。JSON 的计划始终不可提交，按来源证据展示完整性、缺项和不可核对的余额，禁止以空列表或默认值当作已核验。附件摘要改用真实的断引用、声明、缺原件和已核验计数。证据见 [MigrationPlanner.kt:25–29](../../../app/src/main/java/net/ankio/ledger/data/MigrationPlanner.kt#L25-L29)、[MigrationPlanner.kt:97–117](../../../app/src/main/java/net/ankio/ledger/data/MigrationPlanner.kt#L97-L117)、[MigrationReview.kt:112–133](../../../app/src/main/java/net/ankio/ledger/ui/MigrationReview.kt#L112-L133)。

| 验收项 | 输入、操作与通过条件 |
| --- | --- |
| [ ] JSON-01 · 版本、入口与目标 | 每个版本组的合成样本分别经两个入口真实选择，核对版本表、方向和带账户只读结果。用二次开流会替换字节的提供程序，确认每个请求只开流 1 次且解析与预览均使用原始 SHA。分别以可读目标、缺库、pending 和不支持版本为目标，核对试算资格及文件和数据库状态。分别用 v1 夹带非空账户、v7 夹带转账、v2 缺 `accounts`、v8 缺 `transfers` 验明确拒绝，以合法空数组作对照。 |
| [ ] JSON-02 · 字节、媒体及缺项 | 用合法结构加无害空白填至 16,777,216 字节，须可读。加 1 字节须拒绝。分别测非法 UTF-8、截断字节序列、裸 v10、合法 JSON 标错 MIME、合法 ZIP 改名、伪 ZIP、截断 ZIP；内容合法可识别，损坏 ZIP 拒绝且不回退。另逐个测错类型 histories、坏 Base64、合法 Base64 的非图片、仅超尺寸、仅超累计预算、账单断引用，均须有具体阻断提示。以合法内嵌图和只有合法报销附件声明的样本对照，确认图库不写、无关实体可见、原件缺失和受影响余额无法核对均可见。 |
| [ ] JSON-03 · 两层拒绝与普通合并 | 开、关态分别直调 Store、Wiring，传已知只读 JSON 与标 ZIP 的确认计划配 JSON URI。关态 0 次开流。开态已知 JSON 0 次，伪装来源 1 次后拒绝。全部 0 次查历史回执、0 次类别恢复或句柄轮换、0 次暂停采集；比对余额、笔数、媒体、配置、采集、pending、回执、映射。另以合法无资产关联 JSON 从普通恢复入口取消、确认和重复确认，验证明确确认、去重及既有合并行为保留。 |

## 4. 旧程序识别、公开备份候选与导出指引

### 可见性与入口

拾账在原生迁移向导的入口页显示「选择备份」、本机候选与旧版导出指引。正式包为 `asia.xeu.shizhang`，独立 QA 包加 `.deviceqa`。拟在现有 `<queries>` 中只新增 `net.ankio.ledger`，以 `PackageManager.getPackageInfo` 查询当前用户下可见的指定包。可见时显示「已发现花有谱」，未查到和系统不可见都提示「未发现可访问的旧应用，可手动选择备份」。包查询无法确定旧程序版本或实际导出能力。两个分支均可手选。比较正式与 QA 的合并 Manifest，新增查询只此一项，现有权限与查询保留。证据见 [AndroidManifest.xml:3–15](../../../app/src/main/AndroidManifest.xml#L3-L15)、[app/build.gradle.kts:67](../../../app/build.gradle.kts#L67)、[app/build.gradle.kts:109–113](../../../app/build.gradle.kts#L109-L113)。

### 扫描范围、限额与授权

- 自动查询只限当前用户、现有授权可见的 `MediaStore.Downloads` 项。仅投影候选 URI、显示名、MIME、大小、修改时间与可见相对路径。Download 或旧版公共导出目录只作为共享候选线索。其他应用创建的下载项使用系统文件选择器或对允许的共享子目录取得 SAF 授权。迁移向导与本地恢复的单文件手选使用 `ACTION_OPEN_DOCUMENT`、`CATEGORY_OPENABLE`、`EXTRA_LOCAL_ONLY` 和 `*/*`。移除现有 `EXTRA_MIME_TYPES` 白名单，使改名 ZIP 仍可选择，最终由备份内容决定是否接受。`EXTRA_LOCAL_ONLY` 用于约束选择器，所选 URI 仍须有有效授权并可实际读取。可选 `ACTION_OPEN_DOCUMENT_TREE` 仅让用户选系统允许的共享子目录，会话内使用授权。Download 根目录和 Android 私有数据目录不可作为树扫描目标。平台查询及 SAF 的行为边界须在实际目标镜像验证。现有选择器证据见 [MigrationWizard.kt:116–123](../../../app/src/main/java/net/ankio/ledger/ui/MigrationWizard.kt#L116-L123)、[MainActivity.kt:740–742](../../../app/src/main/java/net/ankio/ledger/ui/MainActivity.kt#L740-L742)。
- 每轮最多访问 300 项，包括两个来源的文件及目录。MediaStore 与已选 SAF 树各限 150 项。MediaStore 只取一页，SAF 每个目录只发一次子项查询，各来源达到自己的上限立即停止遍历。SAF 树根为深度 0，读取深度 0、1、2 目录的直接子项，文件最深为 3，深度 3 的目录不再打开。候选按 ZIP/JSON MIME 或扩展名发现。在本轮实际访问的项目中按 URI 去重，以已知修改时间倒序、未知时间排尾，后按显示名、URI 稳定排序，最多展示 **30 条**。行只显示名称、时间、大小、位置类型，附件详情在选择后读取。
- 控制端取消、关闭页面或启动新一轮时，取消当前查询和遍历，丢弃迟到结果。授权撤回或提供程序报错立即停止受影响来源，不继续打开或遍历其 URI，移除该来源的陈旧行，保留手选和刷新。候选点击后若已失效，提示重新授权或手选。打开页、刷新、取消、失败均只操作元数据。用户明确选择后才打开一次正文，按第 3 节校验格式、大小和字节。缓存只在应用私有目录，适用第 1 节迁移快照回收规则。
- 沙盒边界限当前应用可见的共享项及用户通过 SAF 授权的文件。应用私有路径如旧应用的 `/data/user/...`、外部 `Android/data`、旧应用数据库和偏好均在范围之外。禁止扩大权限、请求全盘访问、查询全量已安装应用、尝试猜测路径、绕过提供程序授权、扫描其他用户或向网络上传任何候选数据。测试用合成共享数据和提供程序探针取证。

### 旧版导出指引

引导用户在花有谱打开「账单与备份 → 完整备份」，通过系统保存界面将 ZIP 放到自己可找到的共享位置，然后回到拾账选择原文件，保留原应用和原备份。已从本地 Git 的 `v0.5.114-xeu-V1.0.8` 标签核实菜单分支、完整 ZIP 的 writer 调用和写入用户指定 URI。该标签的 `Download/花有谱` 仅能作为账单汇总导出线索，完整 ZIP 落点由用户选择。实际安装的旧版可能没有同名入口，提示用户在旧版核对完整备份能力。只持有旧 JSON 时可在拾账查看缺项和余额信息。证据见本地标签 `v0.5.114-xeu-V1.0.8` 的 `app/src/main/assets/web/app.js:701–704`、`app/src/main/java/net/ankio/ledger/ui/MainActivity.kt:561–577`、`app/src/main/java/net/ankio/ledger/ui/LocalExportFile.kt:17`。

| 验收项 | 输入、操作与通过条件 |
| --- | --- |
| [ ] FIND-01 · 包可见性与合并清单 | 用查询替身分别返回可见、未装、不可见，后两种共用手选兜底。分别检查正式与 QA 的实际合并 Manifest，对基线新增 `net.ankio.ledger` 查询恰好一项，权限和其他查询无变化。另在 ARM64 QA 验证真实未发现分支仍可打开手选、获取 URI 授权并读到所选合成文件。 |
| [ ] FIND-02 · 候选、计数与取消 | 由不同测试包构造公开下载项、授权共享树、深度 3 及之外的带标记文件和超过每源 150 项的目录。验证可见范围、每源 150／总 300／展示 30 上限、排序和深度。MediaStore 与提供程序探针单独记录元数据查询及访问项数、正文和缩略图打开数。打开、刷新、取消均为 0 次正文和缩略图。分别阻塞查询后取消、撤权和制造提供程序错误，迟到结果不得落屏，已失效项须提示并保留手选。点选一个授权项后才开正文 1 次。 |
| [ ] FIND-03 · 按内容识别与导出提示 | 将合法 ZIP 放在非默认目录并改为非 ZIP 扩展名，由系统手选后仍能预览。分别选择假 ZIP（非备份文本）、结构或摘要损坏的 ZIP、CSV、裸 SQLite 数据库，逐例提示具体不支持或损坏，均无迁移写入。再选合法旧 JSON 核对只读标识。无候选时检查导出步骤和手选可达，实际文件授权只覆盖用户所选项。 |

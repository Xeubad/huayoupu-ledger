# 拾账｜商户记忆、分类与旧版迁移 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让同商户下一笔复用最近一次有效手选，保证两级分类变更不丢引用、跨版本迁移不重记资产。

**Architecture:** Kotlin 统一判定分类资格、手选来源和迁移差异，原生与 Web 只提交明确意图。1A 以精确路径映射同步历史，2C 以只读预检和逐账户决策分流完整迁移与智能合并。SQLite 事务配合可恢复日志保护数据库外配置和附件。

**Tech Stack:** Kotlin、Android Views、SQLiteOpenHelper、SharedPreferences、WebView JS/CSS、JUnit 4、Playwright、Python unittest；JDK 21、Node ≥20、Gradle Wrapper 离线缓存。

**Spec:** [docs/superpowers/specs/2026-12-14-shizhang-category-migration-design.md](../specs/2026-12-14-shizhang-category-migration-design.md)；用户已确认设计并补充 MK01–12。下文新增类型、表、字段与版本号为实施契约，不是现有 API。

## Global Constraints

- 先商户核心，再分类，再迁移；30 项 P0，只有 CAT11、BAK07、MK11、MK12 为 P1。P1 不代表允许缺少回滚或授权保护就开放写入。
- 保留当前分支和所有未提交修改。只读基线 `git status --short`、`git diff`、`git diff --cached`，另核对未跟踪文件；禁止重置、清理、覆盖他人改动、暂存、提交、推送、发布。每项以核对差异及交接代替 commit。
- 本轮仅计划。实施与验证限离线合成数据；不接设备、不用真实账本、不新增网络依赖、不触发付款/上传。原 OCR 文本、授权、待核、去重、入账和报销规则不放宽。
- 只支持人民币，金额为有符号 Long 分，运算检查溢出。未知或非人民币显式币种阻断。日期按本地自然日含首尾。旧应用、原 ZIP 只读，不导出回收站实体、恢复期限、凭据或权限。
- 手选、1A 结构同步、独立迁账、导入四种写入分开；仅明确手选可生成新偏好。系统通知、失败提示、摇一摇不可编辑限制及 Debug 隔离不变。

## Review Focus

1. 旧编辑页重放确认或只改备注，不能压过另一渠道刚选的新偏好（T2）。
2. 「出租车」归一后落到封存交通，或显式「其他支出」被渠道默认替换（T1）。
3. 「会员/通讯」误拆、隐藏子项丢序或换父漏掉待核与回收站引用（T6、T8）。
4. 手调余额、部分跳过和跨账户转账并存，不能重复入账或留下单边影响（T12）。
5. 附件已落位而配置写失败，重启重试不能多记一笔或误伤共享附件（T13）。

---

## 文件地图、独占规则与验证约定

从仓库根执行。下文 `K/` 等按以下路径展开；花括号列同目录文件，`+` 表示新建。行号是本轮起点，改动后按函数名定位。新增测试类使用所在目录对应的包名。

```bash
K=app/src/main/java/net/ankio/ledger
U=app/src/test/java/net/ankio/ledger
D=app/src/androidTest/java/net/ankio/ledger
W=app/src/main/assets/web
S=scripts
export PLAYWRIGHT_MODULE="$PWD/tools/ui-checks/node_modules/playwright"
g() { bash ./gradlew --offline -PledgerDeviceSandbox=true "$@"; }  # 沿用项目默认 ABI
u() { g :app:testDebugUnitTest --tests "net.ankio.ledger.$1"; }
w() { for t in "$@"; do node "scripts/check-$t.cjs" || return 1; done; }
```

| 批次 | 独占范围 | 移交条件 |
| --- | --- | --- |
| M · T1–T5 | 商户、识别来源、保存链、知识库页 | 意图、偏好、撤销、来源契约及本批离线结果固定 |
| C · T6–T10 | 目录投影、结果卡、分类管理、结构与独立迁账 | 同方向引用清单、树版本、无学习写入、结构回滚可用 |
| B · T11–T14 | ZIP、账户决策、恢复日志、迁移向导 | 先证明预检零写入与失败恢复，再开放提交 |

**单写者交接**：按任务号串行。每项只写 Files 所列；同文件再次出现代表前项验收交还后接管，不是并写。`LedgerStore.kt` 只交接对应方法，`LedgerWebBridge.kt`、`app.js`、`index.html` 依次交接保存→商户→分类→备份区域；`LedgerApp.kt` 最后接启动恢复。每次接手先读当前差异，发现同段新增改动先保留并重核接口。测试归对应项；不整文件回填旧版本。

**红绿约定**：每项 Step 1 的 `方法名：断言` 是要写入指定测试的最小用例，示例变量由合成夹具给出。Step 2 先执行命令，确认断言因目标行为缺失而红；已有正确行为先锁绿，环境错误不算红。Step 4 重跑 Step 2 原命令，要求目标用例被发现、0 失败/错误/跳过，并记录复用和实跑。Web 只加载本地文件，注入模拟桥，阻断外部请求。`D/` 只编译，不将其计入已运行；Android 行为同时用纯策略或故障替身验证，真 SQLite 与窗口另列待验。

**跨批约定**：`Direction` 用 `EXPENSE/INCOME`；`Key(direction: Direction, path: String)` 为规范路径，不是别名。`rev: Long` 是持久化写入代次，跨进程可校验；同时比对目标行、目录及外部配置摘要，不只依赖 `LedgerApp.revision`。桥以 JSON 传递，Long 与金额跨 JS 使用十进制字符串，统一响应 `{ok,code,rev,data}`；旧版无手选字段按无意图处理。预览绑定操作、来源摘要、目标版本和决策摘要，原生重算，不信任 Web 传来的金额或影响行数。

## M · 商户核心优先

### Task 1: 最后主动优先与封存终检（P0 · MK02、MK05、MK06）

**Files:**
- Create: `K/data/MerchantDecision.kt`。
- Modify: `K/data/CategoryResolver.kt:21–55`、`K/data/LedgerStore.kt#withAutomaticCategory`、`K/LedgerApp.kt:99–115`、`K/ocr/OcrClient.kt#categoryDecision`。
- Test: `U/data/CategoryResolverTest.kt`、`D/data/AutomaticCategoryTest.kt`。

**Interfaces:**
- Consumes: `MerchantNames.key(name: String): String?`、`CategoryCatalog.normalizeLegacy(direction: Direction?, category: String): String`、当前有效目录。
- Produces: `decide(input: DecisionInput): CategoryDecision`；输入含 `direction,merchantKey?,manual?,history,ai?,local?,channelDefault?,validPaths`，输出 `path:String, source:ChoiceSource, explicit:Boolean`，来源 `USER/BRAND/HISTORY/AI/LOCAL/CHANNEL/FALLBACK`。

- [ ] **Step 1 · 红例** `lastExplicitWins`：5 餐饮后手选交通，跨渠道 `assertEquals("交通", next.path)`；`explicitOther` 在渠道默认餐饮时仍为其他支出；`taxiArchived` 断言归一后的交通和子项不入选，反方向与占位不命中。
- [ ] **Step 2 · 见红** `u data.CategoryResolverTest`；复现封存回流或默认覆盖。
- [ ] **Step 3 · 实现** 仅可信归一商户键＋方向匹配，不含渠道。逐来源先解析规范节点、再归一旧名、再验有效集合；有效门店手选优先于经确认品牌、合格历史、既有 AI、本地、渠道补缺及兜底。手选兜底与自动缺省分开。识别后与落库前从同一策略重判，覆盖新建及待核转正，不让 `withAutomaticCategory` 只凭文案覆盖。
- [ ] **Step 4 · 绿验** 重跑并核对历史缺席时不新增模型调用；交接来源字段和封存反例。

### Task 2: 统一手选意图与同事务保存（P0 · MK01、MK03、MK04、MK07）

**Files:**
- Create: `K/data/CategoryIntent.kt`、`K/data/MerchantChoiceStore.kt`。
- Modify: `K/data/LedgerStore.kt#onCreate/onUpgrade/saveEdited/updateBillCategory/ingestNormalized`、`K/data/MerchantProfiles.kt#learn`、`K/ui/LedgerWebBridge.kt#save`、`K/capture/RecognitionBanner.kt#showPicker`、`W/app.js#readDraft/setRecordCategory/selectManualCategory`、`K/LedgerApp.kt`。
- Test: +`U/data/CategoryIntentTest.kt`、`D/data/MerchantEnrichmentTest.kt`、+`S/check-category-intent.cjs`。

**Interfaces:**
- Consumes: T1 决策；`ChoiceIntent(opId:String, recordUid:String?, expectedRev:Long, key:Key, origin:ChoiceOrigin, confirmed:Boolean)`，新建用稳定草稿操作号，原生从最终账单重新计算商户键。
- Produces: `applyChoice(db: SQLiteDatabase, record: LedgerRecord, intent: ChoiceIntent): ChoiceReceipt`，回执 `opId,recordUid,seq,changed,learned`。`saveEdited` 增尾参 `intent: ChoiceIntent? = null`；结果卡调用同一事务服务，不调保存后的独立学习。

- [ ] **Step 1 · 红例** `sameChoiceLearnsOnce`：同项确认两次同 opId，`assertEquals(1, writes)`；`noteOnlyAndDirectReview` 为 0；`lateRetry` 旧请求不覆盖新值；`rollbackBoth` 注入学习写失败，记录、偏好、余额、操作号均回到原值。Web 校验取消、仅展开父级不产生意图。
- [ ] **Step 2 · 见红** `u data.CategoryIntentTest`、`w category-intent`；现桥在 `saveEdited` 后无条件 `rememberMerchant(saved)`，弹窗同项不学习。
- [ ] **Step 3 · 实现** 当前 DB 21，先查并发升级占号；未占用则 22，建 `merchant_choice(key,direction,path,source,seq,mode,forgotThrough)` 联合主键、`choice_receipt(opId PRIMARY KEY,payloadHash,recordUid,seq)`、写入代次表。新建与升级同构，旧档案不伪造手选。事务先查操作号：同载荷返原回执，异载荷拒绝；再校验版本、UID、方向、可编辑性和目标，保存账单及账户影响、更新偏好和回执后一次提交。用成功顺序非账单日期。替换桥尾部无条件学习和自动 `learn` 覆盖；只有主动确认，包括同项，能写偏好。提交后才刷新、结束分享或通知成功。
- [ ] **Step 4 · 绿验** 重跑；`g :app:assembleDebugAndroidTest`。核对 A/B/C 实卡与手记、编辑、待核主动改类使用同一入口，Debug 无调用。

### Task 3: 来源隔离、忘记与知识库操作（P0 · MK09、MK10）

**Files:**
- Create: `K/data/LearningEligibility.kt`、`K/data/MerchantKnowledge.kt`。
- Modify: `K/data/{LedgerStore,MerchantProfiles,MerchantChoiceStore,LedgerCsvImport}.kt`、`K/ui/LedgerWebBridge.kt:74–110`、`W/{index.html,app.js,settings-v30.css}` 商户区。
- Test: +`U/data/LearningEligibilityTest.kt`、`D/MerchantKnowledgeE2ETest.kt`、`S/check-merchant-{rebuild,refresh}.cjs`。

**Interfaces:**
- Consumes: T2 操作、提交序号；`record_origin(recordUid,originalSource,writeKind,eligible,seq)` 与 22 版建表一并登记，增量开发已有 22 库须另增版本，不清库。
- Produces: `eligible(row: Evidence, forgotThrough: Long): Boolean`；`merchantAction(json: String): String`，请求 `action=SET|AUTO|FORGET|RECORDS,key,direction,path?,opId,expectedRev,cursor?`，回 `mode,source,path,lastChosenSeq,records,nextCursor`。

- [ ] **Step 1 · 红例** `importMajorityIgnored`：迁账和导入各 20 笔历史贡献均为 0；`forgetSurvivesRebuild`：忘记后重启、重建、旧包重放均为空，新手选一次恢复，反方向不变。Web 验直接设默认、恢复自动、忘记确认及分页关联账单和来源。
- [ ] **Step 2 · 见红** `u data.LearningEligibilityTest`、`w merchant-rebuild merchant-refresh`。
- [ ] **Step 3 · 实现** `SET` 走 T2 显式偏好事务，不改账；`AUTO` 解除固定，允许合格历史参与，不把旧固定值重新钉住；`FORGET` 清偏好并持久化遗忘界限，屏蔽旧或顺序不明的学习证据，直至新手选。`RECORDS` 按商户键和方向只读分页。`LedgerCsvImport.apply`、普通合并、ZIP、T9 迁账均保留原来源并另标不可学习；历史查询、`onOpen` 回填和手动重建共用过滤器，导入已有偏好走冲突决策而非新学习。
- [ ] **Step 4 · 绿验** 重跑，核对无可信键不建档、只改备注不更改来源、忘记不删除账单。

### Task 4: 用户确认别名和品牌（P1 · MK11）

**Files:** Create: `K/data/MerchantAliases.kt`；Modify: `K/data/{MerchantKnowledge,MerchantChoiceStore}.kt`、`K/LedgerApp.kt`、`W/app.js#drawMerchantProfiles`；Test: +`U/data/MerchantAliasesTest.kt`、+`S/check-merchant-alias.cjs`。

**Interfaces:** Consumes: T1、T3；Produces: `resolveAlias(key: String, direction: Direction): AliasMatch?`，映射 `aliasKey,brandKey,direction,confirmedSeq`，操作 `LINK/UNLINK` 带明确确认与版本，纳入 T2 数据库升级台账。

- [ ] **Step 1 · 红例** `branchesStayIndependent`：未确认不联动，确认后无独立偏好的分店取品牌，`assertEquals("交通", branchOverride.path)`；解绑、同名异向、循环、占位均不串店。
- [ ] **Step 2 · 见红** `u data.MerchantAliasesTest`、`w merchant-alias`。
- [ ] **Step 3 · 实现** 展示双方及影响范围后才关联；拒绝模糊自动归并和环，保留原始商户键。门店独立手选优先，忘记屏障不可由品牌绕过，解绑不重写账单。
- [ ] **Step 4 · 绿验** 重跑并核对来源可区分门店和品牌。

### Task 5: 支付宝来源与 AI 授权（P1 · MK12）

**Files:** Create: `K/ocr/RecognitionOrigin.kt`；Modify: `K/capture/{PaymentRecognitionQueue,CaptureProcessor}.kt`、`K/ocr/{OcrClient,VisionAiSettings}.kt`；Test: +`U/ocr/RecognitionOriginTest.kt`、`D/ocr/LocalRecognitionClientTest.kt`。

**Interfaces:** Consumes: 队列任务来源、包名和已有授权；Produces: `RecognitionOrigin(kind: Kind, packageName: String?, automatic: Boolean)`、`allowRemote(origin: RecognitionOrigin, consent: ConsentSnapshot): Boolean`；来源和授权分离。

- [ ] **Step 1 · 红例** `alipayOriginRoundTrip` 比较新任务和恢复任务；`noNewEgress` 对裸包名、旧前缀、未知、拒绝、撤权及本地命中断言 `assertEquals(0, outboundCalls)`，仅用模拟请求计数。
- [ ] **Step 2 · 见红** `u ocr.RecognitionOriginTest`；覆盖队列传包名而授权检查前缀的不一致。
- [ ] **Step 3 · 实现** 内部传结构化来源，原包名留作渠道判定；绝不靠补 `payment_auto:` 打通上传。自动路径维持本地，不新增默认上传或外发商户档案；已有手动授权范围不扩大，调用前及返回后复核撤权，未知来源拒绝。
- [ ] **Step 4 · 绿验** 重跑及 `u ocr.VisionAiClientTest`；新增出站数必须为 0。

## C · 两级分类与引用安全

### Task 6: 统一分类树与自适应选择器（P0 · CAT01、CAT02、CAT03）

**Files:** Create: `K/data/CategoryTree.kt`、`K/capture/CategoryPickerView.kt`；Modify: `K/data/CategoryCatalog.kt`、`K/capture/{RecognitionBanner,ResultAccountPanel,ResultCardView}.kt`、`K/ui/{PopupPreview,LedgerWebBridge}.kt`、`W/app.js#categoryGroups/renderCategoryPicker`；Test: `U/data/CategoryCatalogTest.kt`、`U/capture/PopupLayoutTest.kt`、`D/{PopupResultTest,CategoryPickerUiTest}.kt`、`S/check-popup-isolation.cjs`。

**Interfaces:** Consumes: T2 确认意图；Produces: `tree(direction: Direction, includeArchived: Boolean): List<CategoryNode>`，节点 `key,parentKey?,label,icon,order,ownDisabled,effectiveDisabled,builtIn,children`；`categoryTree(direction: String): String` 返回 `rev,nodes`。选择器只接节点和确认/取消回调。

- [ ] **Step 1 · 红例** `slashAndArchive`：`assertNull(parent("会员/通讯"))`，话费父为会员/通讯；`shortPicker` 在 180 dp 大字时末项能滚到，操作和错误不重叠。Debug 全内置加合成自定义，真实账本读写计数 0。
- [ ] **Step 2 · 见红** `u data.CategoryCatalogTest`、`u capture.PopupLayoutTest`、`w popup-entry entry-categories`。
- [ ] **Step 3 · 实现** 按显式父关系组树，不拆斜杠；统一同级顺序、别名、图标、有效封存过滤，历史允许显示旧值，默认设置只列一级。A 展开、B/C、Debug 共用原生两级图标视图，父可选「仅本级」，叶子及二级选中待确认。打开暂停、取消不写、成功关闭后重给足时长，失败保留选择，旧 token 失效。短屏单列滚动，Debug 只注入纯合成数据，不放宽源码隔离检查。
- [ ] **Step 4 · 绿验** 重跑并编译 D；对比手记、账单编辑、待核、设置和弹窗同一夹具输出。180 dp 真实触摸另验。

### Task 7: 我的分类管理与排序（P0 · CAT04、CAT05、CAT06、CAT07、CAT08、CAT09、CAT10）

**Files:** Modify: `W/{index.html,app.js,app.css,shizhang.css}` 的 `openCategoryManager/editCategory` 区、`K/ui/LedgerWebBridge.kt:853–937`、`K/data/{CategoryState,CategoryNames,CategoryIcons,LedgerStore}.kt` 分类设置区；Test: `S/check-entry-categories.cjs`、`U/data/CategoryNamesTest.kt`、`D/data/CategoryOrderTest.kt`。

**Interfaces:** Consumes: T6；Produces: `saveCategoryOrder(direction: String, parent: String, pathsJson: String): String` 保持桥签名，原生核对同级全集；`effectiveDisabled = ownDisabled || parentDisabled`，自身位独立。

- [ ] **Step 1 · 红例** `managerActions` 断言 `#category-bulk,#category-order-reset,#category-show-stored` 数量 0，行无编辑/封存按钮；替换旧脚本约 536 行点击旧入口为折叠恢复区测试。`cancelSort` 断言取消零写、完成一次，隐藏项和子序保留。
- [ ] **Step 2 · 见红** `w entry-categories layout`、`u data.CategoryNamesTest`。
- [ ] **Step 3 · 实现** 我的顶部入口用 `#FBF7F0/#3C3028/#C87842`，深色可辨、切收支。名称分别开一级/二级面板；箭头只展开，独立「＋子分类」，底部中央「＋一级分类」。面板改名、图标、启用开关；父恢复不清子自身位。底部已封存默认折叠，标继承原因。两兜底禁止封存、删除、变层，桥和导入同验。长按限同级，一级带子树，取消还原，完成原子保存。
- [ ] **Step 4 · 绿验** 重跑并核对切方向、重开、键盘焦点、展开和创建不串触发。

### Task 8: 1A 同步路径与商户引用（P0 · CAT12、MK08）

**Files:** Create: `K/data/{CategoryChange,ReferenceIndex,ChangeJournal}.kt`；Modify: `K/data/LedgerStore.kt#editCategory`、`K/capture/ChannelSettings.kt`、`K/ui/LedgerWebBridge.kt`、`K/LedgerApp.kt`、`W/app.js#editCategory`；Test: +`U/data/CategoryChangeTest.kt`、+`D/data/CategoryChangeDbTest.kt`。

**Interfaces:** Consumes: T3/T6；Produces: `previewChange(request: ChangeRequest): ChangePlan`、`applyChange(planId: String, expectedRev: Long): ChangeResult`，计划含 `opId,rev,sourceKey,targetKey,mapping,countsByState,references,configHash,blockers`。`ChangeJournal` 提供 `prepare(id: String, before: Snapshot)`, `finish(id: String)`, `recover()`。

- [ ] **Step 1 · 红例** `moveReferences`：普通、待核、回收站、撤销快照、退款、手选偏好各 1 条，父改名覆盖全部子路径，`assertEquals(beforeFinancialHash, afterFinancialHash)`；重名、目录过期、偏好写失败均零残留。
- [ ] **Step 2 · 见红** `u data.CategoryChangeTest`，验证不是前缀替换。
- [ ] **Step 3 · 实现** 自定义规范改名或变层先展示映射与全量引用。按方向和节点逐项改分类字段、树、排序、别名、图标、封存、商户/品牌偏好与渠道默认；仅限一级的引用降级前显式解除或重选。保留来源、遗忘界限、学习资格、顺序及财务标识，别名/图标不改历史。确认时重算摘要；数据库同事务，配置前值持久化后才写，异常回滚，启动恢复完才放开写入。提交后刷新版本。
- [ ] **Step 4 · 绿验** 重跑，断言取消零写、重复确认只一次、另一方向完全不变。

### Task 9: 独立迁账和删除保护（P0 · CAT13、CAT14）

**Files:** Create: `K/data/BillReclassification.kt`；Modify: `K/data/LedgerStore.kt#deleteCategory`、`K/ui/LedgerWebBridge.kt`、`W/app.js#editCategory`；Test: +`U/data/BillReclassificationTest.kt`、+`S/check-category-transfer.cjs`、`D/data/CategoryChangeDbTest.kt`。

**Interfaces:** Consumes: T3 资格、T8 引用索引；Produces: `previewBills(filter: MoveFilter): ChangePlan`，`fromKey,toKey,fromDate?,throughDate?,includeChildren=false,states=[POSTED]`；`deleteBlockers(key: Key): Map<String,Int>`。

- [ ] **Step 1 · 红例** `directOnly`：直属、子、待核、回收站各一笔默认命中 1，含子为 2；`archivedChildBlocksDelete` 即使列表看不到也禁止删除。测试本地跨日边界、目标封存及同名异向。
- [ ] **Step 2 · 见红** `u data.BillReclassificationTest`、`w category-transfer`。
- [ ] **Step 3 · 实现** 全部时间或含首尾日期，预览分项笔数/金额后再次核对再写；仅改命中分类及不可学习来源标记，不改偏好、资产、金额、订单、状态、退款和附件。删除前在事务内重查所有子项及业务引用，返回分类计数；禁止现有级联删除。无引用自定义节点才清本节点排序、别名、图标和封存配置。
- [ ] **Step 4 · 绿验** 重跑；重建后迁账样本贡献 0，对比余额及原始证据摘要。

### Task 10: 升降级及换父入口（P1 · CAT11）

**Files:** Modify: `K/data/CategoryChange.kt`、`K/ui/LedgerWebBridge.kt`、`W/app.js#editCategory`；Test: `U/data/CategoryChangeTest.kt`、`S/check-category-transfer.cjs`。

**Interfaces:** Consumes: T8；Produces: `ChangeRequest.kind=DEMOTE|PROMOTE|REPARENT`，`targetParent: Key?`，升一级时为空。

- [ ] **Step 1 · 红例** `rejectThirdLevel` 测有封存子项、跨方向、循环、同级名/别名冲突、内置变层全部拒绝；合法升、降、换父各一例。
- [ ] **Step 2 · 见红** `u data.CategoryChangeTest`、`w category-transfer`。
- [ ] **Step 3 · 实现** 仅自定义无子一级可降，自定义二级可升或改挂可用一级；内置只允许名称别名，不改变规范身份。复用 1A 预览和事务，禁止拖动隐式变层。
- [ ] **Step 4 · 绿验** 重跑并验证换父后下一笔复用映射后的偏好，确认序号不变。

## B · 旧版迁移与资产防错

### Task 11: 版本、只读预检与资产分析（P0 · BAK02、BAK03、BAK08）

**Files:** Create: `K/data/ArchiveManifest.kt`；Modify: `K/data/{LedgerBackup,LedgerArchive,LegacyMigration}.kt`、`K/data/MonthlyBudget.kt`、`K/capture/ResultPopupConfig.kt`；Test: `U/data/{LegacyMigrationTest,MerchantBackupTest}.kt`、+`U/data/ArchiveManifestTest.kt`、`D/data/LedgerArchiveTest.kt`。

**Interfaces:** Consumes: T3/T4 来源、T6 树；Produces: `inspect(input: InputStream, cacheDir: File): ImportPreview`，字段 `format,version,sourceHash,sections,issues,assets,counts,refunds,transfers,attachmentManifest`。分区状态 `PRESENT/MISSING/CORRUPT/UNSUPPORTED`，缺失不等于空或零。

- [ ] **Step 1 · 红例** `roundTripV10` 核对 15 个模板参数与选中项、目录及来源往返；`rejectBeforeWrite` 对未来版本、坏摘要、重复条目、越界长度、断链、未知币种、空间不足断言 `assertEquals(0, targetWrites)`。
- [ ] **Step 2 · 见红** `u data.ArchiveManifestTest`、`u data.LegacyMigrationTest`；现 `validatedVersion` 只接受 1–9。
- [ ] **Step 3 · 实现** 建议 ZIP 元数据 v10；旧 v1–9 明示预算、排序缺项，v1 余额缺、v8 前转账缺，其余按实际分区。新格式白名单含层级、两级排序、自身封存、别名图标、预算、商户及手选来源/遗忘界限、确认品牌映射、弹窗配置、资产、退款、转账和附件长度/SHA-256；不含权限、凭据、回收站实体与期限，报告说明排除。只读目标不得触发 `onOpen` 回填。检查 ZIP 路径和解压限额、必需引用与附件；按状态/方向统计笔数金额、负债、原付款/累计退/净额、转账两侧、附件体积及重复，旧缺项不伪造。
- [ ] **Step 4 · 绿验** 重跑及 `u data.MerchantBackupTest`；导出清单无敏感配置、预检前后目标摘要一致。

### Task 12: 2C 模式、逐项冲突和余额决策（P0 · BAK04、BAK05、BAK06）

**Files:** Create: `K/data/{MigrationPlanner,MigrationBalance}.kt`；Modify: `K/data/{LegacyMigration,AccountPostings,AccountTransfers}.kt` 中纯校验与影响计算；Test: +`U/data/{MigrationPlannerTest,MigrationBalanceTest}.kt`、`D/data/{AccountPostingTest,RefundPersistenceTest}.kt`。

**Interfaces:** Consumes: T11；Produces: `planImport(source: ImportPreview, target: TargetSnapshot, decisions: List<Resolution>): ImportPlan`。计划字段 `batchId,sourceHash,targetRev,targetHash,decisionHash,mode,entities,accountPlans,blockers`；实体 `kind,sourceUid,targetUid?,contentHash,action`；账户 `uid,kind,beforeCents,deltaCents,afterCents,basis,confirmed`，基础 `SNAPSHOT/MANUAL/DELTA/SKIP`。

- [ ] **Step 1 · 红例** `adjustedBalance`：源快照 80000、流水净额 60000，全量结果 80000；部分跳过未确认时阻断，确认 72000 后为 72000，跳组不建账户。`existingDelta`：50000−3000=47000，重放仍 47000；`transferAtomic` 单边接受不可提交。再测负债、退款原单、同 UUID 异内容及本地已删。
- [ ] **Step 2 · 见红** `u data.MigrationPlannerTest`、`u data.MigrationBalanceTest`。
- [ ] **Step 3 · 实现** 只读判空覆盖正常、待核、回收站、资产、转账及保护配置；空库完整恢复，缺关键快照不能报完整。非空逐条列新增、完全重复、疑重、冲突、不可导入；仅同 ID 同内容可自动跳过。异 ID 相似、同名账户、分类和偏好冲突逐条确认保留、映射或跳过，已删标记禁止自动复活。未决、断链、溢出均阻断，不调用普通 `mergeRestored` 代替规划。
- [ ] **Step 4 · 余额关卡** 完整新账户仅用已确认快照，不叠加历史；部分导入必须明确期末余额或跳组，不能反推。既有账户仅确认新增净影响，按 `AccountPostings.effect` 和 `AccountTransfers.effect` 处理资产负债方向；退款核对原单，只计净变化。转账两侧原子，跳过一端重算另一端及快照资格，任何决策变化撤销旧确认。
- [ ] **Step 5 · 绿验** 重跑并核对所有预期值及未决时 `canApply=false`；本项只产计划，不写账。

### Task 13: 故障恢复、幂等提交与对账（P1 · BAK07，写入开放前强制）

**Files:** Create: `K/data/{MigrationCommit,MigrationReport}.kt`；Modify: `K/data/{ChangeJournal,LedgerStore,LedgerArchive,ScreenshotStore,ReimbursementStore}.kt`、`K/LedgerApp.kt` 启动恢复；Test: +`U/data/MigrationCommitTest.kt`、+`D/data/MigrationRecoveryTest.kt`、`D/data/RefundBackupTest.kt`。

**Interfaces:** Consumes: T8 日志、T12 计划；Produces: `applyImport(planId: String, decisionHash: String): MigrationReport`；`batchId,mode,missing,inserted,skipped,conflicts,accountDiffs,recordTotals,refunds,transfers,mediaChecks,status,reason`。保存批次回执与逐实体映射，唯一约束覆盖来源身份和已接受内容，不能只靠 ZIP 文件名。

- [ ] **Step 1 · 红例** `crashAtEveryPhase` 用内存文件/配置/数据库替身，在写账、附件落位、配置、对账和提交后未回显分别中断；恢复两次仍一致。`replayZip` 验双击、换文件名、同包重试新增笔数/余额增量/新附件均 0，共享附件摘要不变。
- [ ] **Step 2 · 见红** `u data.MigrationCommitTest`；断言任一分项不平不得返回成功。
- [ ] **Step 3 · 实现** 独占写锁内先查已提交回执，再核验源、目标、决策与空间；过期重预览。暂停采集，持久化可恢复快照、前值和附件清单，暂存验签摘要后启动数据库事务。按计划应用已确认实体、账户和来源隔离，校验逐单、逐账户及转账双边；切换本批附件和配置，复读核对，通过后在同一数据库事务写完成标记并提交。不得自动恢复权限。
- [ ] **Step 4 · 恢复关卡** 启动先看持久化标记；未提交则恢复数据库前态、配置及本批新增附件引用，保留共享原件；已提交则核对并返回原报告，不二次过账。恢复不明时封锁继续写入，不把故障当成功。报告列缺项、冲突、前后余额、笔数/分项、退款、转账和附件差异。
- [ ] **Step 5 · 绿验** 重跑、编译 D。故障替身不能证明 Android 文件与 SQLite 原子性；未通过独立空白环境恢复验证前，真实账本提交保持禁用。

### Task 14: 旧版向导首行与最终交接（P0 · BAK01）

**Files:** Modify: `W/app.js#showDataTools`、`K/ui/LedgerWebBridge.kt#backup`、`K/ui/MainActivity.kt#chooseLocalRestore/restoreLocal/confirmLocalRestore`；Create: `K/ui/MigrationWizard.kt`；Test: +`S/check-migration-wizard.cjs`、+`D/MigrationWizardTest.kt`。

**Interfaces:** Consumes: T11–T13；Produces: `backup("migration")` 只打开向导，原生状态 `GUIDE → INSPECT → RESOLVE → CONFIRM → REPORT`，取消丢弃预览，Web 不持有原始 ZIP 或写账能力。

- [ ] **Step 1 · 红例** `wizardFirstRow`：首行「从旧版迁移」，点击仅触发一次 `migration`；`unresolvedStops` 未决、源变动或取消时提交调用数 0，普通恢复不被误触发。
- [ ] **Step 2 · 见红** `w migration-wizard`；当前 `showDataTools` 首行为导入账单。
- [ ] **Step 3 · 实现** 指引原包导出完整 ZIP、保留原应用和备份、拾账选原 ZIP，不解压、不先卸载。拒绝 CSV、截图和裸数据库；显示覆盖/缺项、模式、逐条冲突、逐账户净影响、确认及报告。普通合并不得作为绕过资产关卡的后门；T13 未启用时只开放预览。
- [ ] **Step 4 · 绿验** 重跑并完成以下离线总验，按证据交接，不提交。

## 离线总验与自审交接

```bash
g :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest
npm run checks
npm run checks:ui
w category-intent merchant-rebuild merchant-refresh merchant-alias popup-entry entry-categories category-transfer migration-wizard
w record-motion refund-entry assistant-statistics shizhang-statistics
git diff --check
git status --short
```

逐条记录退出码、用例总数、复用/实际执行、跳过和 lint 告警。仅用本地缓存；缺依赖停止，不下载补齐。核对所有新文件行尾、实际改动与原始未提交边界。原设计的 67 项 JVM 通过及临时 SQLite 适配 24 条合成记录只是旧基线，不能计作本轮结果。

**待独立授权的空白模拟器**：仅合成库、匹配 ABI 的隔离 QA 包；验旧库升级、同项确认和并发回滚、180 dp 大字与倒计时、Debug 零读写、两级排序重启、1A 全引用及配置恢复、2C 两模式断电重试和对账。未接设备时只报编译与纯策略结果，禁止声称真机或资产迁移已验收。

**覆盖自审**：M 负责 MK01–07、MK09–12，C 负责 CAT01–14 及 MK08，B 负责 BAK01–08，共 34 项。五个 Review Focus 分别落在 T2、T1、T6/T8、T12、T13。交接附每项红绿证据、剩余风险和未执行原因；任何余额差异、隐式学习、未授权出站或回滚不明均为阻断项。

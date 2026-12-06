# 基于 huayoupu-ledger 的重构方案

状态为设计草案，Android 基线构建与功能实现待开始。2026-11-29 按本地工作副本复核后修订：实施顺序改为「口径内核先行」，并补充迁移、索引与界面契约的约束。

## 底座与目标

以 [`Xeubad/huayoupu-ledger`](https://github.com/Xeubad/huayoupu-ledger) 的 Kotlin/Android + SQLite 工程作为唯一运行底座。旧 `Ledger` 的 Next.js / Drizzle 工程留作业务参考，迁移范围集中在记账规则、统计口径和必要的数据结构。复用目标项目的离线记账、OCR、分类、退款与报销、账户过账、转账、预算以及导入导出。

分析基线为目标仓库 `master` 上的 `ea07c243198887b5c1131d29268c8ed0f7c0c13e`。该版本的 SQLite 数据库版本为 `14`。目标仓库采用 GPL-3.0-only，分发衍生版本前按原许可证核查源码提供和许可声明要求。

## 第 0 步 · 建立本地开发基线

本地 Android 开发工作副本位于 `/Users/xeu/Desktop/Work/Project/tmp/huayoupu-ledger`。该目录已检出目标仓库，可以直接进入。旧工程、真实账本和归档资料留在原目录。已核对：该副本 HEAD 为 `ea07c24`，与下面的分析基线一致。

开始账本功能开发时，从分析基线创建功能分支。

```bash
cd /Users/xeu/Desktop/Work/Project/tmp/huayoupu-ledger
git switch -c feat/book-scoped-ledger ea07c243198887b5c1131d29268c8ed0f7c0c13e
```

按目标仓库的 `README.md` 和 `.github/workflows/android.yml` 准备 JDK 21、Android SDK 与构建所需依赖。在功能分支首次改动前运行基线命令，并记录结果。

```bash
bash ./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug
```

基线通过后，在模拟器或真机安装 debug APK，确认手动记账、列表、月统计和账户余额可用。

数据库版本号上调是单向迁移，装过新版后无法用旧版读取同一份数据。功能分支首次改库前先导出一份账本数据副本，并确认恢复链路可用，作为降级兜底。

## 首个功能 · 按账本分开记账与统计

拟在目标交易记录中新增 `book` 字段。普通账本用 `main`，生活账本用 `living`，合计视图查询两个账本。`book` 是记账和统计维度，分类、标签与支付账户各自独立。

| 来源 | 目标行为 |
| --- | --- |
| 旧 `record` 入口 / `poolTag = shark` | `book = main`，保留收入和支出方向 |
| 旧 `living` 入口 / `poolTag = living` | `book = living`，首版拟支持支出 |
| 目标库升级前的记录，以及缺少账本字段的旧 CSV | 默认归入 `main` |
| 目标自动记账记录 | 首版建议默认 `main`，沿用现有识别逻辑 |
| 目标账户转账 | 沿用独立转账流程，收入与支出汇总排除转账 |

旧 `resolveBook()` 会把生活账本收入改存为支出。新实现建议在保存时明确校验交易方向，退款与报销优先沿用目标已有机制。生活账本是否开放收入、以及退款和报销的归属与汇总规则，需在实现写入校验前确认。

### 实施顺序

1. **口径内核。** 现有 `LedgerReadView.records()` 与 `summary()` 各自拼接 SQL，同一套统计口径散落在列表 WHERE、两组 totals、categories、days 和 postedCount 中。先抽出唯一的账本过滤构造与聚合入口，把所有读路径收拢到它上面；在此之前不要动界面。用合成数据测试锁死五件事：全部 / main / living 三种视图、转账不进收支、退款报销的净额算法、方向为空的历史记录、以及账本字段缺失时的兜底。
2. **业务样例。** 用合成数据覆盖主账本收入和支出、生活账本支出、同日多笔、转账、退款或报销、老记录升级。
3. **数据库与读写。** 新增 `book TEXT NOT NULL DEFAULT 'main' CHECK(book IN ('main','living'))`，升级时回填 `main`。读取侧同时兼容 `book IS NULL`（旧路径或漏填的写入），按 `main` 处理，不让这类记录掉出统计。`record_deletions` 的软删除与恢复只改删除状态，不触碰账本归属。新增复合索引 `records(book, occurred_at DESC, id DESC)`，配合现有 `records_time` 使用。仅修改账本时，验证账户余额前后一致。
4. **界面。** 本项目界面由 WebView 资产和桥接契约组成：`app/src/main/assets/web/` 下的 `app.js`、`record-experience.js`、`bill-report.js` 等，以及 `ui/LedgerWebBridge.kt` 的 `recordPage`、`snapshotView`、`statistics`、`statisticsRecords`、`categoryRecords`、`save`。先定桥接参数的形态（给现有方法加账本视图参数，还是新增方法），再改界面：手动新增与编辑提供账本选择，列表和月统计提供全部 / 普通 / 生活三视图。契约变更与 Web 资产在同一提交内完成，避免桥接和页面版本错配。
5. **导入、导出与备份。** 扩展项目自身 CSV 格式以保留 `book`，验证旧格式和钱迹 CSV 的兼容性。保留既有去重机制，核对完整备份恢复后的账本归属。

### 源码落点

| 职责 | 旧 `Ledger` 参考 | 目标仓库入口 |
| --- | --- | --- |
| 口径内核 | `app/src/lib/db/queries/transactions.ts` | `data/LedgerReadView.kt` 的 `records()` 与 `summary()`，以及 `ReimbursementStore.statisticalAmountSql()` |
| 账本归属与选择 | `app/src/lib/actions/transactions.ts` | `data/LedgerStore.kt`、`ui/LedgerWebBridge.kt`、`app/src/main/assets/web/` |
| 迁移、约束与索引 | 历史数据转换放到独立阶段 | `data/LedgerStore.kt` 的建表与 `onUpgrade`（原生 SQLite，无 Room） |
| 账户余额回归 | 旧普通和生活记账入口不绑定账户 | `data/AccountPostings.kt`、`data/AccountTransfers.kt`；转账独立成表，不进 `records` 收支 |
| CSV 兼容 | 历史数据转换放到独立阶段 | `data/LedgerCsvImport.kt`、`data/LedgerCsvExport.kt`，以及目标仓库现有备份恢复链路 |

表中目标 Kotlin 路径相对于 `app/src/main/java/net/ankio/ledger/`。

### 首阶段验收

- 旧目标库升级后，账本归属为 `main`，原金额、发生时间和账户余额保持一致。
- 例如，同月普通支出 ¥120、生活支出 ¥30、另有转账 ¥200 时，两个账本的支出分别是 ¥120 和 ¥30，合计是 ¥150。切换分类名称不会改变账本归属。
- 新增、换账本、删除和恢复后，列表与统计同步，单独移动账本归属不会改变账户余额。
- `book` 缺失或为 NULL 的记录按 `main` 参与统计；未知取值被 CHECK 拒绝。
- 列表与月统计由同一套过滤与聚合入口产出，不存在各自拼接的第二套口径。
- 退款和报销按确认后的规则统计。CSV 往返及备份恢复保留 `book`，旧 CSV 可读，重复导入结果一致。
- Android 测试与 debug 构建通过。口径内核的测试先于界面改动提交。首阶段范围聚焦账本维度，OCR、房租、电信、资产和旧库导入另行安排。

## 后续迁移

| 模块 | 迁移方向 |
| --- | --- |
| 房租 | 独立保留账单类型、明细、折扣、结算金额和实际付款日。若付款同时进入普通现金流，通过交易 UID 关联，避免双计。 |
| 电信 | 独立保留充值日期、金额和充值后余额。原口径下电信记录独立于普通收支。 |
| 资产净值 | 按账户和月份保存余额快照。比较账户集合一致的最近历史月份，并标明实际比较月份。快照只参与净值统计，账户流水负责更新当前余额。 |
| 伙食预算 | 优先复用目标已有的月度预算。旧伙食页已下线的预算入口暂缓迁移。 |
| 历史数据 | 经确认后单独迁移。保留稳定的来源记录 ID，用十进制规则将元转换为整数分，保留原账本和本地记账日期。先用合成数据验证去重，再按月份、账本、收入与支出逐项对账。旧流水只有在明确账户映射和余额计算方案后才可参与目标账户过账。 |

旧数据库、Excel 和含真实数据的报告留在本地旧工程。开发、测试和迁移演练使用合成数据。

## 开工前待确认

- 是否以普通账本和生活账本作为首个功能切片。
- 生活账本是否允许收入，以及退款、报销如何归属和汇总。这两项与 `statisticalAmountSql()` / `repaymentAmountSql()` 的净额算法叠加，需在写入校验前定稿。
- 转账是否需要账本归属：合计视图在什么情况下把转账算进某个账本。当前转账独立存放于 `account_transfers`，不计入 `records` 的收支统计，首版建议维持这一口径。
- 合成数据的验收落点：单元测试还是独立脚本。口径内核的测试必须先于界面提交。
- 真实历史数据是否进入首个可用版本的验收范围。

旧设计材料保存在本地 `_archive/docs-legacy/`，可用于核对旧工程的业务口径。

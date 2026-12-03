# Ledger 第六轮增量设计（存量 / 流量分离）

> 作者：高见远（架构师） · 基准代码：`app/`（Next.js 16.4 App Router + React 19 + TS strict + Tailwind v4 + shadcn/ui + Drizzle ORM + better-sqlite3 13）
> 性质：**纯增量设计**，不改业务代码；本文 + `docs/sequence-diagram.mermaid` + `docs/class-diagram.mermaid` 为交付物。
> 所有代码事实均来自实地阅读（schema / queries / actions / pages / components / scripts / 运行中的 `data/ledger.db`）。

---

## 0. 结论速览（R1–R6 一句话方案）

| 需求 | 最终方案（关键取舍） |
|------|----------------------|
| **R1 总览=资产存量** | 总览改为「月份可切换的资产视角」：总资产卡 + 近 N 月变化图（纯 SVG，无第三方依赖）+ 当月账户余额明细。③「每月存款」录入迁到新页 `/savings`（导航新增「存款」）。保留 `getNetWorthWithChange` 的**同口径环比**逻辑，改为支持传入目标月份。 |
| **R2 记账页分类可新增** | 新增 `actions/categories.ts`：`createCategory`（sortOrder 递增）+ `setCategoryActive`（停用/归档）。网格下方挂一个 `<details>` 折叠的「管理分类」区（新增表单 + 归档/恢复列表）。 |
| **R3 记账页各月合计** | 新增 `getSharkMonthTotals()`（`poolTag='shark' AND type='expense'`），照伙食页 `BarList + 分页` 加卡。**口径 = 记账账本（非伙食）**，且**记账页三块（月度汇总 / 当月记录 / 各月合计）统一为 shark 口径**，与统计页（全量支出）刻意区分。 |
| **R4 伙食页** | 删预算卡与开关（保留后端代码）。`TransactionForm` 支出分类网格**两账本都显示**；新增隐藏字段 `book`（`record`/`living`）交给 Server Action 定 poolTag：`living` → 一律 `living`，`record` → 仅「餐饮」为 living。统计口径（living+expense）不变。 |
| **R5 房租电信** | 房租**去账期**（`bill_records` 删 `period`/`cap_remainder`，一条=一次缴费，不覆盖）；类型改为**全局可配置**新表 `bill_types`；删额度结余与 2000 预算。电信建**独立台账** `telecom_records`，彻底不写 `transactions`。删除 4 笔问题数据。 |
| **R6 存量/流量分离** | 总览=资产（总资产/月份切换/变化图/账户明细，去掉收支卡）；统计=流量（保持现状）。两页数据零重合。 |

**核心口径定义（贯穿全站）**
- `poolTag='living'` ⇒ **伙食账本**；`poolTag='shark'` ⇒ **记账账本**。二者是"一个人的两个账本"。
- 记账页「各月合计」只统计 `shark`；伙食页「各月合计」只统计 `living`；统计页「各月支出」统计**全部**支出 → 三者互不重合。

---

## 1. 实现方案与取舍（逐条）

### R1 总览页 = 资产存量视角
- **控件**：总览标题栏右侧放 `MonthSelect`（复用现有客户端组件，`paramName="month"`，GET 表单，无需 router）。选项来自 `getSnapshotPeriods()`（有快照的月份）。默认选中最新月份。URL：`/?month=YYYY-MM`。
- **总资产卡**：显示所选月份总资产 + 环比（`getNetWorthWithChange(period)`，见 §2）。
- **数据图**：新增 `AssetTrendChart`（**纯 SVG**，零依赖；`package.json` 里的 Recharts 不启用，保持"无第三方图表库"以贴合全站轻量约束）。展示所选月份往前 N 期（可选 6/12/24）总资产柱，柱色按环比涨跌：**涨红跌绿**（`text-red-600 / emerald-600`，与现有 收入=红 一致）。顶部 `每页/近 N 期` 选择器消化"不滚动"约束。
- **账户余额明细**：`getBalancesByPeriod(period)` 列出该月各账户余额（join `accounts`）。
- **迁移**：`BalanceForm` 从 `page.tsx` 移出，放到新页 `src/app/savings/page.tsx`；`AppShell` 导航新增「存款」（`PiggyBank` 图标，已确认 lucide 可用）。
- **取舍**：总览不再渲染 BalanceForm 卡 → 空出的 2 栏位置给「变化图（跨 2 栏）」与「账户余额明细」。
- **保留**：`getSnapshotAccountSets` / 指纹比对逻辑**原样保留**，只是把"当前月"从"series 末项"改为"传入月份"。

### R2 记账页分类可新增
- **Action**：`createCategory`（写 `categories`，`kind=expense|income`，`sortOrder = max(同 kind)+1`，`active=true`；按 `(kind,name)` 去重）+ `setCategoryActive(id, active)`（停用/归档，字段已存在）。
- **UI**：`TransactionForm` 增加可选 prop `categoryManager?: ReactNode`（服务端预渲染节点，跨 RSC 安全）。记账页传入 `<CategoryManager expense={...} income={...} />`：
  - `<details>` 折叠（沿用 bills 页 `<details>` 录入风格，项目只有 5 个 ui 原语、无 Dialog）；
  - 内嵌 `CategoryAddForm`（客户端，`useActionState`，支出/收入切换 + 名称输入）；
  - 下方列出**全部**分类（含归档），每个带「归档 / 启用」表单（服务端 `form action={setCategoryActive.bind(null,id,!active)}`），滚动区消化溢出。
- **新增分类立即出现在网格**：`createCategory` 走 `safeRevalidate("/record", "/living", "/bills", "/stats")`。

### R3 记账页「各月合计」
- **查询**：`getSharkMonthTotals(limit = 24)`：`poolTag='shark' AND type='expense'` 按 `substr(date,1,7)` 分组倒序。
- **UI**：记账页右侧新增 `BarList` 卡（`sizeOptions=[6,12,24]`、`barClassName="bg-primary/70"`），照伙食页样式。
- **口径取舍**：**仅 shark**。理由：`shark` 与 `living` 是两本账；统计页「各月支出」已覆盖全量，若记账页也取全量就会与统计页重合（违反 R6）。

### R4 伙食页
- **删预算**：`living/page.tsx` 移除预算卡 + `启用/关闭预算` 按钮与 `setLivingBudgetActive` 引用。**保留** `budgets` 表、`getLivingBudget`、`actions/living.ts`（未来统计页"预算执行"可能复用；团队约定见 §7）。
- **分类可选**：`TransactionForm` 的 `mode="food"` 由"隐藏网格 + 固定餐饮"改为"**显示支出分类网格 + 默认选中餐饮**"。
- **两套口径的落点**（关键设计）：新增隐藏字段 **`book`**（`"record"` | `"living"`，由 `TransactionForm` 依据 `mode` 自动写入，**客户端不可伪造效果以外的语义**）。Server Action 据此判定：
  - `book="living"` ⇒ `type` 强制 `expense`、`poolTag="living"`（**无论选哪个类别** → 满足"都归入伙食"）；
  - `book="record"` ⇒ `poolTag = (category 名称 == 餐饮 ? "living" : "shark")`（保持现有自动归口）。
- **伙食页统计口径不变**：`各月合计`/`伙食明细`/`本月伙食` 仍为 `poolTag='living' AND type='expense'`（现有查询不动）。
- **表单文案**：food 模式把"记入「餐饮」，自动归入伙食"改为"选任意类别都归入伙食；默认餐饮"。

### R5 房租电信页
1. **房租去账期**
   - `bill_records` 删除 `period`、`cap_remainder` 两列；`paid_at` 置为 `notNull`；索引由 `(bill_id, period)` 改为 `(bill_id, paid_at)`。
   - **覆盖/归属**：一条记录 = 一次缴费（`paidAt` 唯一业务事实），**不再做同期覆盖**；如需归属月，展示时由 `paidAt.slice(0,7)` 派生（不落库）。纠错 = 行内删除（已有）或重录。取舍：最贴合"纯记账"语义，且避免"哪条是当前期"的歧义。
   - `upsertRentRecord` → 重写为 `createRentRecord`：读 `paidAt`、`discount` 与**每个启用类型**的 `amount_<typeId>`；`components = [{name,amount}…]`（非零项）+ 优惠（>0 时存为负项，保证 `sum(components) === settledAmount`）；`settled = sum`；**无 cap / 无 capRemainder**。
2. **类型全局可配置**：新表 `bill_types(id, user_id, kind, name, sort_order, active, created_at)`；`kind ∈ {rent, telecom}`。种子导入 6 个 rent 类型（租金/押金/水费/电费/热水费/公共设施区域服务费）。`createBillType`（`sortOrder=max+1`）+ `setBillTypeActive`。`RentForm` 改为按启用类型**动态渲染**金额输入（替代硬编码 `RENT_COMPONENTS`）。
3. **删除额度结余**：去掉 `cap`/`capRemainder`/`额度 2000/月` 徽标/`额度结余` 列与统计卡。`recurring_bills.cap`/`due_day` 列**保留不动**（rent 的 cap 停用；`due_day` 留给未来提醒），仅代码不再读取 `cap`。
4. **电信完全独立**：新表 `telecom_records(id, user_id, date, amount, balance_after, note, created_at)`（索引 `(user_id, date)`）。新 Action `addTelecomRecord` / `deleteTelecomRecord`；**不写 `transactions`**。移除 `addTelecomRecharge` 与 `getTelecomTransactions`。bills 页电信卡读 `telecom_records`，自带统计（充值笔数 / 累计充值 / 折合套餐 = 累计/232 / 最新余额）。因不再写 `transactions`，电信自动退出记账页流水、统计页、总览。
5. **删问题数据**：删除 `transactions` 中 4 笔电信（id `a605ec7b…`/`7ec274f1…`/`83b1c98a…`/`7b4f936a…`）。**默认电信台账清空**（见 §8 待明确；可选从源表补 3 条干净行）。

### R6 总览 ≠ 统计
- **总览**：只留资产类（总资产 + 月份切换 + 变化图 + 账户余额明细），**移除 收入/支出 两张卡**。
- **统计**：保持现状（当月 支出/收入/净额 三卡 + 分类占比 + 各月支出）。
- 两页数据源不同（快照 vs 交易），零重合；记账页「各月合计」用 shark 口径进一步与统计页（全量）区分。

---

## 2. 数据模型变更

### 2.1 Schema 增改（`app/src/lib/db/schema.ts`）

**新增 `bill_types`**
```ts
export const billTypes = sqliteTable("bill_types", {
  id: text("id").primaryKey(),
  userId: text("user_id").notNull().default("local"),
  kind: text("kind").notNull(),            // rent | telecom
  name: text("name").notNull(),
  sortOrder: integer("sort_order").notNull().default(0),
  active: integer("active", { mode: "boolean" }).notNull().default(true),
  createdAt: text("created_at").notNull().default(sql`(current_timestamp)`),
}, (t) => [index("bill_types_user_kind_idx").on(t.userId, t.kind)]);
```

**新增 `telecom_records`**
```ts
export const telecomRecords = sqliteTable("telecom_records", {
  id: text("id").primaryKey(),
  userId: text("user_id").notNull().default("local"),
  date: text("date").notNull(),            // YYYY-MM-DD（充值日）
  amount: real("amount").notNull(),         // 充值金额
  balanceAfter: real("balance_after"),      // 充值后余额（可空）
  note: text("note"),
  createdAt: text("created_at").notNull().default(sql`(current_timestamp)`),
}, (t) => [index("telecom_records_user_date_idx").on(t.userId, t.date)]);
```

**修改 `bill_records`**：删除 `period`、`capRemainder`；`paidAt` 改 `notNull`；索引改为 `bill_records_bill_paidat_idx` on `(billId, paidAt)`。保留 `billId`(FK)、`settledAmount`、`components`(JSON)、`note`。

**不动**：`accounts`、`categories`、`transactions`、`balanceSnapshots`、`budgets`、`recurringBills`（`cap`/`dueDay` 列保留但 rent 不再使用）。

**新增类型导出**：`BillType` / `NewBillType` / `TelecomRecord` / `NewTelecomRecord`。

### 2.2 迁移步骤（两条路径，互不冲突）

**A. 结构变更 → drizzle-kit 版本化迁移**
1. 改完 `schema.ts` 后执行 `npm run db:generate` → 生成 `src/lib/db/migrations/0001_*.sql`（新建 `bill_types`/`telecom_records` + 索引；`ALTER TABLE bill_records DROP COLUMN period`/`cap_remainder`；重建索引）。
2. `npm run db:migrate` 应用（**版本表跟踪，天然只跑一次**，fresh / existing 都适用）。
   - SQLite ≥3.35 支持 `DROP COLUMN`（better-sqlite3 13 内置新版 SQLite）。
   - **兜底（若 drizzle-kit 生成出 recreate 或 DROP COLUMN 报错）**：在数据脚本里用「建新表→拷数据→drop→rename」重建 `bill_records`（见 B，脚本已含 pragma 守卫）。

**B. 数据回填 → 幂等脚本 `app/scripts/migrate-round6.ts`（新增，`npm run db:migrate:round6`）**
> 风格对齐 `scripts/fixup.ts`：可重复执行、只做差量、结束打印复核。
1. `CREATE TABLE IF NOT EXISTS bill_types / telecom_records` + `CREATE INDEX IF NOT EXISTS`（对未跑 0001 的库兜底）。
2. **守卫式重建** `bill_records`：读 `pragma table_info(bill_records)`，若含 `period` 或 `cap_remainder` 才重建（拷行时 `paid_at = coalesce(paid_at, period||'-01')`）。
3. 删除 4 笔电信交易（参数化 `DELETE ... WHERE id IN (…)`；不存在则 no-op，幂等）。
4. `bill_types` 为空时插入 6 个 rent 类型（sortOrder 0..5）。
5. 打印 `bill_records` 行数、删除笔数、类型数，供人工核对。
- 幂等依据：全部操作为 `IF NOT EXISTS` / pragma 守卫 / `DELETE`/`INSERT … WHERE NOT EXISTS`。

### 2.3 对「同口径环比」的影响
- **不受影响**：`balance_snapshots` 结构不变，`getSnapshotAccountSets` 指纹逻辑与 `getNetWorthWithChange` 判定不变。
- **仅扩展**：`getNetWorthWithChange(period?)` 增加可选月份参数——`current` 取该月（缺省=末月），仍向更早月份找**指纹相同**的基准；找不到则 `comparable=false`。历史缺账户月（2026-01..04 为 7 账户、05 为 8 账户）行为与现在一致。

### 2.4 当前数据现状（核实，供迁移）
- `bill_records` 5 期（2026-01..05），`paid_at` 齐全，`settled_amount` 1941.71/1745.91/1799.16/1781.45/1788.93，`cap_remainder` 58.29/254.09/200.84/218.55/211.07 —— 迁移后**保留 settled/components/paid_at，丢弃 period/cap_remainder**。
- `recurring_bills`：rent(cap=2000,due_day=23)、telecom(cap=null)。
- `balance_snapshots`：01..04 各 7 账户、05 为 8 账户。
- expense active 20 / archived 8；income 6。4 笔电信交易日期 01-20/03-20/06-30/07-20，金额 500/300/50/300。

---

## 3. 文件清单

### 3.1 新增
| 路径 | 职责 |
|------|------|
| `app/src/lib/db/queries/bills.ts` | 账单类型 / 电信台账查询（`getBillTypes`/`getActiveBillTypes`/`getTelecomRecords`/`getLatestTelecomBalance`），并把 `getRecurringBills`/`getBillRecords` 迁入 |
| `app/src/lib/actions/categories.ts` | `createCategory` / `setCategoryActive` |
| `app/src/components/asset-trend-chart.tsx` | 纯 SVG 资产变化柱图（涨红跌绿 + 近 N 期选择） |
| `app/src/components/category-form.tsx` | 新增分类表单（客户端，支出/收入切换） |
| `app/src/components/category-manager.tsx` | 分类管理折叠区（新增 + 归档/恢复列表），服务端组件 |
| `app/src/components/bills/bill-type-form.tsx` | 新增房租/电信类型表单（客户端） |
| `app/src/app/savings/page.tsx` | 「存款」页：每月存款录入 |
| `app/scripts/migrate-round6.ts` | 第六轮幂等数据迁移 |
| `docs/system_design-round6.md` / `docs/sequence-diagram.mermaid` / `docs/class-diagram.mermaid` | 本设计文档与图 |

### 3.2 修改
| 路径 | 改动 |
|------|------|
| `app/src/lib/db/schema.ts` | 加 `bill_types`/`telecom_records`；`bill_records` 去 `period`/`cap_remainder`、`paidAt` notNull、换索引 |
| `app/src/lib/db/queries/index.ts` | 追加 `export * from "./bills"` |
| `app/src/lib/db/queries/snapshots.ts` | `getNetWorthWithChange(period?)`；新增 `getBalancesByPeriod`；移除 `getRecurringBills`/`getBillRecords`（迁到 bills.ts） |
| `app/src/lib/db/queries/transactions.ts` | 新增 `getSharkMonthTotals`；删除 `getTelecomTransactions` |
| `app/src/lib/actions/transactions.ts` | `create/updateTransaction` 读取 `book`，重定义 poolTag |
| `app/src/lib/actions/bills.ts` | `upsertRentRecord`→`createRentRecord`（动态类型、无 cap）；`addTelecomRecharge`→`addTelecomRecord`；新增 `deleteTelecomRecord`/`createBillType`/`setBillTypeActive`；删 `RENT_COMPONENTS` |
| `app/src/components/transaction-form.tsx` | 网格两模式都显示；加 `book` 隐藏域；food 模式默认餐饮 |
| `app/src/components/bills/rent-form.tsx` | 动态类型字段、去 cap/结余预览 |
| `app/src/components/bills/telecom-form.tsx` | 改调 `addTelecomRecord`（无"通讯分类"语义） |
| `app/src/components/bills/bills-panel.tsx` | 房租卡去额度/账期、加类型管理入口；电信卡读 `telecom_records` + `deleteTelecomRecord` |
| `app/src/components/app-shell.tsx` | 导航加「存款」`/savings` |
| `app/src/app/page.tsx` | 总览改资产存量（月份切换 + 变化图 + 账户明细），去收支卡与存款表单 |
| `app/src/app/record/page.tsx` | 加「各月合计」卡 + `CategoryManager` |
| `app/src/app/living/page.tsx` | 删预算卡；给 `TransactionForm` 传分类 + `mode="food"` |
| `app/src/app/layout.tsx`（可选） | metadata description 文案微调（非必须） |
| `app/scripts/seed.ts` | 适配新 schema：建 `bill_types`、写 `telecom_records`、`bill_records` 去 period/capRemainder、不再把电信写交易 |
| `app/scripts/fixup.ts` | 移除 `capRemainder` 规范化（列已删），保留金额规范化与收入分类回填 |
| `app/scripts/render-check.ts` | 更新断言（见 §6.5） |
| `app/scripts/smoke-test.ts` | 更新用例（见 §6.5） |
| `app/package.json` | 加 `"db:migrate:round6": "tsx scripts/migrate-round6.ts"`，`start.sh` 的 reset 流程补充该脚本 |

### 3.3 删除
无（保留 `budgets`/`actions/living.ts` 代码；只移除页面引用与 `RENT_COMPONENTS` 常量）。

---

## 4. 接口定义

### 4.1 查询（`lib/db/queries/*`）
```ts
// snapshots.ts
getNetWorthSeries(): NetWorthPoint[]                         // 不变
getSnapshotAccountSets(): Map<string,string>                 // 不变（指纹）
getSnapshotPeriods(): string[]                               // 不变（月份切换选项）
getNetWorthWithChange(period?: string): NetWorthChange       // ★新增可选参数（缺省=最新月）
getBalancesByPeriod(period: string):                       // ★新增
  Array<{ accountId: string; name: string; type: string; balance: number }>

// transactions.ts
getSharkMonthTotals(limit?: number):                         // ★新增（R3，shark 口径）
  Array<{ period: string; total: number; count: number }>
// 删除：getTelecomTransactions

// bills.ts（新）
getRecurringBills(): RecurringBill[]                         // 由 snapshots 迁入
getBillRecords(billId: string): BillRecord[]                 // 迁入；orderBy paidAt
getBillTypes(kind?: "rent"|"telecom"): BillType[]            // ★新增
getActiveBillTypes(kind: "rent"|"telecom"): BillType[]       // ★新增
getTelecomRecords(): TelecomRecord[]                         // ★新增，orderBy date desc
getLatestTelecomBalance(): number | null                     // ★新增
```

### 4.2 Server Actions
```ts
// actions/transactions.ts（签名不变，formData 增 book）
type RecordFormState = { ok; message; savedAt?; fieldErrors? }   // 不变
createTransaction(prev: RecordFormState, fd: FormData): Promise<RecordFormState>
updateTransaction(prev: RecordFormState, fd: FormData): Promise<RecordFormState>
deleteTransaction(id: string): Promise<void>
// fd 新增字段：book: "record" | "living"（缺省按 "record"）
// poolTag 规则：
//   book="living" → type 强制 expense，poolTag="living"
//   book="record" → poolTag = (category.name==="餐饮" ? "living" : "shark")

// actions/categories.ts（新）
type CategoryFormState = { ok: boolean; message: string; savedAt?: number; fieldErrors?: { name?: string } }
createCategory(prev: CategoryFormState, fd: FormData): Promise<CategoryFormState>  // fd: name, kind("expense"|"income")
setCategoryActive(id: string, active: boolean): Promise<void>

// actions/bills.ts（改）
type BillFormState = { ok; message; savedAt?; fieldErrors? }     // 不变
type BillTypeFormState = { ok; message; savedAt?; fieldErrors? }
createRentRecord(prev: BillFormState, fd: FormData): Promise<BillFormState>
   // fd: paidAt(YYYY-MM-DD), discount?,以及每个启用类型 amount_<typeId>
deleteBillRecord(id: string): Promise<void>                      // 不变
addTelecomRecord(prev: BillFormState, fd: FormData): Promise<BillFormState>
   // fd: date(YYYY-MM-DD), amount(>0), balanceAfter?, note?
deleteTelecomRecord(id: string): Promise<void>
createBillType(prev: BillTypeFormState, fd: FormData): Promise<BillTypeFormState>  // fd: name, kind("rent"|"telecom")
setBillTypeActive(id: string, active: boolean): Promise<void>
// 删除：upsertRentRecord / addTelecomRecharge / RENT_COMPONENTS

// actions/balances.ts — 不变
saveMonthlyBalances(prev: BalanceFormState, fd: FormData): Promise<BalanceFormState>
```

### 4.3 组件 props 契约

**`TransactionForm`（`components/transaction-form.tsx`）** —— 两账本共用的核心
```ts
type Props = {
  categories: { id: string; name: string }[];          // 启用的支出分类（两模式都用）
  incomeCategories?: { id: string; name: string }[];   // 仅 record 模式用
  today: string;
  mode?: "record" | "food";                            // ★默认 "record"（原 "full" 更名）
  fixedCategoryId?: string;                            // food 模式默认选中（餐饮）
  fixedCategoryName?: string;
  initial?: TransactionInitial;                        // 编辑回填
  cancelHref?: string;
  categoryManager?: ReactNode;                         // ★服务端预渲染节点（记账页传入）
};
// 行为：
//  - 两种模式都渲染支出分类网格；food 模式隐藏 支出/收入 切换、type 固定 expense
//  - food 模式 categoryId 初值 = fixedCategoryId，legend 文案改「选任意类别都归入伙食」
//  - 隐藏域：type、categoryId、book(= mode==="food" ? "living" : "record")、id(编辑时)
//  - record 模式保留「选到餐饮将归入伙食」提示
```

**`AssetTrendChart`（新）**
```ts
type AssetTrendChartProps = {
  points: { period: string; total: number }[];   // 时间升序
  sizeOptions?: number[];                         // 默认 [6,12,24]
  initialSize?: number;                           // 默认 12
};
// 纯 SVG 柱图；柱色：环比涨=红(text-red-500)、跌=绿(emerald-500)、首期/持平=muted
```

**`CategoryManager` / `CategoryForm`（新）**
```ts
CategoryManagerProps = { categories: { id; name; kind; active }[] };   // 服务端组件
CategoryFormProps    = { defaultKind?: "expense" | "income" };         // 客户端
```

**`RentForm`（改）**
```ts
type RentFormProps = { billTypes: { id: string; name: string }[]; today: string };
// 动态渲染 billTypes 金额输入（name="amount_<id>"）+ 优惠；实时预览「合计」（无结余）
```

**`TelecomForm`（改）**：`{ today: string }`；字段 date/amount/balanceAfter/note。

**`CategoryAddForm` / `bill-type-form`**：均为客户端 `useActionState` 表单。

---

## 5. 调用流程（Mermaid）

### 5.1 伙食记一笔（两账本口径分离）
```mermaid
sequenceDiagram
  autonumber
  actor U as 用户
  participant LP as /living (RSC)
  participant TF as TransactionForm(mode=food)
  participant SA as createTransaction (Server Action)
  participant DB as SQLite
  U->>LP: 打开伙食页
  LP->>DB: getExpenseCategories() / getLivingMonthly / getLivingMonthTotals
  LP-->>TF: categories + fixedCategoryId(餐饮)
  U->>TF: 选类别(默认餐饮) + 填金额/日期/备注 → 提交
  Note over TF: 隐藏域 book="living", type="expense"
  TF->>SA: FormData{book:living, categoryId, amount, date, note}
  SA->>SA: book==="living" → poolTag="living"
  SA->>DB: INSERT transactions(pool_tag=living)
  SA->>SA: safeRevalidate("/","/record","/living","/bills","/stats")
  SA-->>TF: {ok:true,message:"已记一笔（伙食）",savedAt}
  TF->>TF: 清空金额/备注(便于连记)
```

### 5.2 新增分类
```mermaid
sequenceDiagram
  autonumber
  actor U as 用户
  participant RP as /record (RSC)
  participant CM as CategoryManager(<details>)
  participant CF as CategoryForm(client)
  participant SA as createCategory
  participant DB as SQLite
  U->>RP: 打开记账页 → 展开「管理分类」
  RP-->>CM: categories(含归档)
  U->>CF: 选 kind=expense + 输入名称 → 提交
  CF->>SA: FormData{name, kind}
  SA->>DB: SELECT max(sort_order)+1 (同 kind)
  SA->>DB: INSERT categories(active=true)
  SA->>SA: safeRevalidate("/record","/living","/bills","/stats")
  SA-->>CF: {ok:true,message}
  Note over RP: 重新渲染 → 网格出现新分类
  U->>CM: （可选）对某分类点「归档」
  CM->>SA: setCategoryActive(id, false) [form action]
  SA->>DB: UPDATE categories SET active=0
```

### 5.3 电信记账（独立台账，不写交易）
```mermaid
sequenceDiagram
  autonumber
  actor U as 用户
  participant BP as /bills (RSC)
  participant TC as TelecomForm(client)
  participant SA as addTelecomRecord
  participant DB as SQLite
  U->>BP: 打开房租电信页
  BP->>DB: getTelecomRecords() / getActiveBillTypes("rent")
  U->>TC: 填 充值日/金额/充值后余额/备注 → 提交
  TC->>SA: FormData{date, amount, balanceAfter, note}
  SA->>DB: INSERT telecom_records
  SA->>SA: safeRevalidate("/bills")
  SA-->>TC: {ok:true}
  Note over BP: 电信卡刷新台账+统计；transactions 无任何写入
```

### 5.4 总览月份切换（资产存量）
```mermaid
sequenceDiagram
  autonumber
  actor U as 用户
  participant OV as /?month=YYYY-MM (RSC)
  participant MS as MonthSelect(client,GET)
  participant Q as queries
  participant DB as SQLite
  U->>OV: 打开总览
  OV->>Q: getSnapshotPeriods() / getNetWorthSeries()
  OV-->>MS: months + 当前所选
  U->>MS: 选择历史月份 → 表单提交
  MS->>OV: GET /?month=2026-03
  OV->>Q: getNetWorthWithChange("2026-03") (指纹同口径找基准)
  OV->>Q: getBalancesByPeriod("2026-03")
  Q->>DB: SELECT balance_snapshots JOIN accounts WHERE period=?
  Q-->>OV: 总资产/环比/账户明细
  OV-->>U: 总资产卡 + SVG 变化图 + 账户余额明细
```

### 5.5 房租记一次缴费
```mermaid
sequenceDiagram
  autonumber
  actor U as 用户
  participant RF as RentForm(client)
  participant SA as createRentRecord
  participant DB as SQLite
  U->>RF: 填缴费日 + 各类型金额 + 优惠 → 提交
  RF->>SA: FormData{paidAt, discount, amount_<typeId>…}
  SA->>DB: 读取 active bill_types("rent")
  SA->>SA: components=非零类型 + 优惠负项; settled=Σ
  SA->>DB: INSERT bill_records(paid_at, settled_amount, components)
  SA->>SA: safeRevalidate("/bills")
  SA-->>RF: {ok:true,message:"已保存房租：合计 ¥…"}
```

---

## 6. 任务列表（有序，可直接交付工程师）

> 硬约束：≤ 5 个任务；每个 ≥ 3 文件；T01 为"数据/基础设施"；依赖以 T01 为中心、尽量短链。

### T01 · 数据模型 + 迁移 + 仓库层（P0，无依赖）
- **源文件**：`app/src/lib/db/schema.ts`（加表/删列）、`app/src/lib/db/queries/bills.ts`(新)、`app/src/lib/db/queries/index.ts`、`app/src/lib/db/queries/snapshots.ts`、`app/src/lib/db/queries/transactions.ts`、`app/scripts/migrate-round6.ts`(新)、`app/scripts/seed.ts`、`app/scripts/fixup.ts`、`app/package.json`
- **要点**：schema 增 `bill_types`/`telecom_records`；`bill_records` 去 `period`/`cap_remainder`；`npm run db:generate` 出 `0001`；幂等脚本删 4 笔电信 + 种 `bill_types` + 守卫重建；`getNetWorthWithChange(period?)`、`getBalancesByPeriod`、`getSharkMonthTotals`；seed/fixup 适配；加 `db:migrate:round6` 并接入 `start.sh reset`。
- **依赖**：无

### T02 · 服务端动作层（P0，依赖 T01）
- **源文件**：`app/src/lib/actions/transactions.ts`、`app/src/lib/actions/categories.ts`(新)、`app/src/lib/actions/bills.ts`
- **要点**：`book` 口径；`createCategory`/`setCategoryActive`；`createRentRecord`（动态类型、无 cap）、`addTelecomRecord`/`deleteTelecomRecord`、`createBillType`/`setBillTypeActive`；全部走 `safeRevalidate`；金额 `round2`。
- **依赖**：T01

### T03 · 组件层（P0，依赖 T02）
- **源文件**：`app/src/components/transaction-form.tsx`、`app/src/components/asset-trend-chart.tsx`(新)、`app/src/components/category-form.tsx`(新)、`app/src/components/category-manager.tsx`(新)、`app/src/components/bills/rent-form.tsx`、`app/src/components/bills/telecom-form.tsx`、`app/src/components/bills/bill-type-form.tsx`(新)、`app/src/components/bills/bills-panel.tsx`、`app/src/components/app-shell.tsx`
- **要点**：网格两模式都显示 + `book` 隐藏域；SVG 变化图（涨红跌绿）；分类/类型管理折叠区；房租去账期/额度、动态类型；电信独立台账；导航加「存款」。
- **依赖**：T02

### T04 · 页面层（P0，依赖 T03）
- **源文件**：`app/src/app/page.tsx`、`app/src/app/record/page.tsx`、`app/src/app/living/page.tsx`、`app/src/app/savings/page.tsx`(新)、`app/src/app/bills/page.tsx`(如需微调)
- **要点**：总览改资产存量（月份切换 + 变化图 + 账户明细，去收支卡/存款表单）；记账页加「各月合计」+ `CategoryManager`；伙食页删预算、传分类；新建存款页；保持 `flex h-full min-h-0 flex-col` 与 `h-screen overflow-hidden`（不滚动）。
- **依赖**：T03

### T05 · 验证与文档（P0，依赖 T01–T04）
- **源文件**：`app/scripts/render-check.ts`、`app/scripts/smoke-test.ts`、`docs/system_design-round6.md`(+两张 mermaid)
- **要点**：见 §6.5 断言增删；跑 `typecheck / lint / build / db:seed / db:fixups / db:migrate:round6 / smoke / render:check` 全绿。
- **依赖**：T01–T04

#### 6.5 验证脚本改动清单（关键，避免返工）

**`scripts/render-check.ts`（改断言）**
- 记账页：**新增** `支出分类`/`餐饮`（已有）；新增「各月合计」；新增「管理分类 / 新增类别」入口标志（如 `新增类别`）。
- 总览：**删除** `收入 · `/`支出 · `/`每月存款（账户余额）`/`存款表单字段`；**新增** `账户余额明细`、`总资产趋势`（或新图名）、月份切换 `aria-label="选择月份"`、无 `>收入<`/`>支出<` 卡。
- 伙食页：**删除** `伙食页-预算开关`；**改** `伙食页-无分类网格按钮` → 期望**存在** `aria-label="支出分类"`；保留 `记一笔伙食`。
- 账单页：**删除** `额度结余`；**新增** 类型/动态字段标志、电信台账标志；分页断言保留。
- **新增** 存款页断言（标题 `存款`、`name="balance_`）。

**`scripts/smoke-test.ts`（改用例）**
- **删** 预算开关段（§3）——函数已不在页面，且避免依赖。
- 房租段：改调 `createRentRecord`，断言 `settled=1968`（含优惠 -8 情形改按新组件和），**不再断言 capRemainder**；覆盖语义改为"追加新记录"。
- 电信段：改调 `addTelecomRecord` → 断言写入 `telecom_records`（非 `transactions`）、`balanceAfter` 落库；删除用 `deleteTelecomRecord`。
- **新增** 用例：`createCategory`（写入并 sortOrder 递增、网格可查）、`createBillType`、`setCategoryActive`。
- 保留不变量段（全部交易无账户）。

---

## 7. 共享知识 / 跨文件约定

- **两账本口径**：`poolTag='living'`=伙食账本，`'shark'`=记账账本；两页各自统计自己的池，绝不混。
- **`book` 字段**：`"record"` | `"living"`；仅 `TransactionForm` 写入；服务端据此定 poolTag（不信任其它来源）。
- **金额**：一律 `round2 = Math.round(n*100)/100`；聚合用 `sum2`。建议把 `round2` 收敛到 `lib/utils.ts` 统一导出（当前散落在多个 action 里，可顺带去重）。
- **颜色语义**：收入 / 上涨 = **红**（`text-red-600 dark:text-red-400` 或 `text-red-500`）；支出 / 下跌 = **绿**（`emerald`）。全站一致，含新变化图。
- **不滚动**：页面根 `flex h-full min-h-0 flex-col`；外壳 `h-screen overflow-hidden`；内容区 `min-h-0`；溢出用 `DataList`/`BarList`/图表的**每页/近 N 期**选择器消化，禁止整页滚动。
- **分页尺寸**：明细类 `DataList` 默认 `[5,10,20,50]` initial 10；汇总类 `BarList` 默认 `[6,12,24]` initial 12；图表默认 `[6,12,24]` initial 12。
- **跨 RSC 边界**：客户端分页/列表组件只接收 `ReactNode` 操作节点（`RowDelete action={serverAction.bind(null,id)}`）与纯数据，**禁止传函数 prop**。
- **revalidate**：交易类 → `["/","/record","/living","/bills","/stats"]`；分类类 → `["/record","/living","/bills","/stats"]`；账单/类型/电信 → `["/bills"]`；存款 → `["/","/savings"]`（`/savings` 为新页，需一并失效）。全部经 `safeRevalidate()`。
- **命名**：新表用 snake_case（SQLite），TS 字段 camelCase（Drizzle 映射）；`bill_types.kind ∈ {rent,telecom}`；`poolTag ∈ {shark,living}`。
- **类型库初值**：仅种 rent 的 6 类型；`kind='telecom'` 预留（暂不使用，见 §8）。
- **无新增第三方依赖**：图表纯 SVG；不启用 Recharts。

---

## 8. 待明确事项（含默认假设）

| # | 事项 | 默认假设（未确认即按此实现） |
|---|------|----------------------------|
| 1 | 记账页「各月合计」是否含伙食？ | **不含**（仅 `shark`），以与统计页区分。 |
| 2 | 房租同日是否允许多条？ | **允许**，不做同期覆盖；纠错用行内删除。 |
| 3 | 电信历史是否回填？ | **清空**（4 笔标为问题数据已删）；如需回填，可从源表补 3 条干净行：01/500/余额508.25、03-24/300/291.45、07-28/300/291.87。 |
| 4 | `bill_types.kind='telecom'` 是否启用？ | 表结构支持，**暂不种数据、UI 只加 rent 类型**；电信仍为扁平台账。 |
| 5 | 从记账页编辑"伙食页建的、类别≠餐饮"的 living 记录 | 会被判为 `shark`（口径随表单）。**默认接受**；若要避免，可让记账页「当月记录」过滤掉 living 行，或该行只允许在伙食页改。 |
| 6 | 记账页「月度汇总」是否也改 shark 口径？ | ~~**保持全量**（仅新增的「各月合计」用 shark）。~~ **【已修正】** 记账页三块区域口径统一为「记账账本（不含伙食）」：`月度汇总`、`当月记录`、`各月合计` 全部只算 `poolTag='shark'`（收入仍为全部收入，因收入无 living）。理由：否则记账页会与统计页（全量）数字重合且对不上，用户会当成 bug。三页零重合：记账页只 shark、伙食页只 living、统计页全量。 |
| 7 | `/savings` 是否展示历史月份余额明细？ | **仅放录入表单 + 账户清单**（不复制总览的明细，保持简洁）。 |
| 8 | `budgets`/`getLivingBudget`/`setLivingBudgetActive` | **保留代码**（表与 action 不动），页面不再引用。 |
| 9 | 存款页 revalidate 是否含 `/`？ | 含（总资产会变）；列表见 §7。 |

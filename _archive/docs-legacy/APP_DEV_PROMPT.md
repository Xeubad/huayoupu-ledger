# Ledger 手机 APP 重写 · 完整开发提示词（v1）

> 用途：把本文件整段投喂给编码 Agent，作为唯一需求来源。文件自包含，不依赖会话上下文。
> 基准代码：`app/`（Next.js 16 + React 19 + Drizzle + SQLite），数据快照 `app/data/ledger.db`。
> 目标：在**不改业务口径**的前提下，把它重做成一个手机 APP（Android / iOS）。

---

## 1. 角色与任务

你是一名资深全栈工程师 + 产品工程师。任务：基于现有 Web 记账平台 Ledger 的业务模型，交付一个**可运行、可验证的手机 APP**，并为其提供 HTTP API。

你有权做技术选型，但**业务语义（第 4 章的口径表）不可改动**，**第 10 章的验收数字必须逐条跑通**。

---

## 2. 背景与现状（已核实的代码事实）

### 2.1 现有系统

- 形态：Next.js 16 全栈单体（App Router + RSC + Server Actions），**没有 HTTP API 层**，写操作全部是 `"use server"` 函数。
- 数据：better-sqlite3 单文件 `data/ledger.db`（WAL），无认证，`user_id` 全部硬编码 `"local"`。
- 查询层：`app/src/lib/db/queries/{transactions,snapshots,accounts,bills}.ts`，全部是同步 Drizzle 调用，**业务规则集中在 SQL 与这些函数里**。
- 写操作：`app/src/lib/actions/{transactions,categories,bills,balances,accounts,living}.ts`，用 zod 校验 + `randomUUID()` 主键 + 成功后 `revalidatePath`。
- 页面：`/`（总览）、`/record`（记账）、`/living`（伙食）、`/bills`（房租电信）、`/savings`（存款）、`/stats`（统计）。
- 设计原则（来自 `docs/system_design-round6.md`）：
  - **存量 / 流量分离**：总览=资产存量，统计=收支流量，两页数据零重合。
  - **双账本**：`pool_tag='shark'`（记账账本）与 `pool_tag='living'`（伙食账本）是「一个人的两本账」。
  - **记账与账户彻底解耦**：`transactions.account_id` 全站恒为 `null`，账户余额只通过「每月快照」录入。
  - **页面恒不滚动**：靠分页 / 每页条数 / 卡片内部滚动消化溢出（Web 端约定，APP 端见 §8.4 的例外说明）。
- 已有工程设施：`./start.sh`（dev/prod/reset/check/stop/docker）、Docker Compose（只绑 127.0.0.1）、`npm run smoke`（写入链路冒烟）、`npm run render:check`（页面渲染校验）。

### 2.2 现有数据量（真实库快照，用于校验）

| 表 | 行数 | 备注 |
|---|---|---|
| `accounts` | 8 | 微信 / 支付宝 / 建设 / 招商 / 农业 / 中银 / 京东金融 / 现金 |
| `categories` | 38 | 支出 28 + 收入 6 + 伙食 4 |
| `transactions` | 221 | 日期 2026-01-04 ~ 2026-09-24 |
| `balance_snapshots` | 36 | 覆盖 2026-01 ~ 2026-05 |
| `recurring_bills` | 2 | 房租、电信套餐 |
| `bill_records` | 5 | 2026-01-23 ~ 2026-05-23 |
| `bill_types` | 6 | 全部 kind=rent |
| `telecom_records` | 12 | 累计充值 5,100，最新 2026-07-29 |
| `budgets` | 1 | 生活费 2000，`active=false`（已停用，不要做入口） |

---

## 3. 产品定义

个人单用户记账工具，手机为主、月度盘点为辅。四条主线：

1. **记账**：日常支出 / 收入，按分类记，**不选支付账户**。
2. **伙食**：吃饭的独立账本，高频，默认分类「餐饮」，一进去就能记。
3. **房租与电信**：房租按「类型拆项 + 优惠」一次性缴费记录；电信是独立的预付费充值台账。
4. **资产**：每月给每个账户录一次余额快照，看总资产与环比；统计页看收支流量。

产品性格：数字优先、信息密度高、无动画噪音、不弹窗打断、每笔操作后立刻看到结果并可连续录入。

---

## 4. 业务口径（最高优先级，逐条实现，不得"优化"）

| # | 规则 | 说明 |
|---|---|---|
| B1 | 两本账 | `pool_tag ∈ {shark, living}`。shark=记账账本，living=伙食账本。二者互不混算。 |
| B2 | 归口只由来源决定 | 记账页写入 ⇒ `pool_tag='shark'`；伙食页写入 ⇒ 强制 `type='expense'` 且 `pool_tag='living'`。**绝不按分类名判断**（记账页选「餐饮」也算 shark）。 |
| B3 | 三页口径零重合 | 记账页=仅 shark 的支出（收入也按 shark 落库，故收入同样只算 shark 记录）；伙食页=仅 living 的支出；统计页=**全量**支出/收入。 |
| B4 | 记账不碰账户 | 新增/修改交易时 `account_id` 永远为 `null`，表单不出现账户字段。 |
| B5 | 金额精度 | 一切金额落库与聚合前 `round2 = Math.round(n*100)/100`。禁止直接用浮点累加结果展示。 |
| B6 | 日期是文本 | `date / paid_at / period` 都是文本：`YYYY-MM-DD` / `YYYY-MM`。月份过滤用 `between(date, 'YYYY-MM-01', 'YYYY-MM-31')` 或 `substr(date,1,7)`。 |
| B7 | 今天用本地时区 | `todayISO()` = 本地年月日拼接，**禁止** `new Date().toISOString().slice(0,10)`（UTC 偏移会串日）。 |
| B8 | 环比只在同口径间比较 | 用「该月参与快照的账户 id 集合」做指纹（排序后 join `|`）；只有指纹完全相同的相邻月份才计算环比，否则显示「账户口径与往月不一致，本期不计环比」并列出被跳过的月份。 |
| B9 | 快照覆盖语义 | 同 `(account_id, period)` 唯一。保存时先 delete 再 insert；**留空的账户 = 本月不改动**，不写 0。至少填一个才允许提交。 |
| B10 | 房租无账期 | 一条 `bill_records` = 一次缴费，不去重、不覆盖、不推导"当前期"。归属月只在展示时由 `paid_at.slice(0,7)` 派生。 |
| B11 | 房租组件守恒 | `components` 是 JSON 数组 `[{name, amount}]`；优惠存为**负项**，恒有 `Σcomponents === settled_amount`（round2 后）。0 金额项不入库。至少一项非零。 |
| B12 | 房租类型可配置 | 金额输入框按 `bill_types(kind='rent', active=true)` 动态渲染，`sort_order` 升序；新增类型后立即出现；归档（`active=false`）不删除数据。 |
| B13 | 电信独立 | `telecom_records` 不写 `transactions`，因此不出现在记账/统计/总览。 |
| B14 | 归档不删除 | 分类 / 账户 / 账单类型一律 `active`/`archived` 软删除。归档项在选择态不可见，管理模式可见并可恢复。 |
| B15 | `user_id` 保留 | 每条记录都要写 `user_id`，APP 阶段默认 `"local"`，为多用户/多端预留。 |
| B16 | 颜色语义（反直觉，必须遵守） | 收入/上涨 = **红**（`#dc2626`）；支出/下跌 = **绿**（`#059669`）；净额按正负用中性色。 |
| B17 | 空态文案要指路 | 记账页空态：「当月暂无记账账本记录；餐饮等伙食记录请在「伙食」页查看」。禁止只写「暂无数据」。 |

---

## 5. 数据模型（完整 DDL，照抄，不得删字段）

```sql
-- 账户
CREATE TABLE accounts (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL DEFAULT 'local',
  name TEXT NOT NULL,
  type TEXT NOT NULL,                       -- wallet | bank | finance | cash
  include_in_net_worth INTEGER NOT NULL DEFAULT 1,  -- bool
  sort_order INTEGER NOT NULL DEFAULT 0,
  archived INTEGER NOT NULL DEFAULT 0,      -- bool
  created_at TEXT NOT NULL DEFAULT (current_timestamp)
);
CREATE INDEX accounts_user_idx ON accounts(user_id);

-- 分类
CREATE TABLE categories (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL DEFAULT 'local',
  name TEXT NOT NULL,
  kind TEXT NOT NULL,                       -- expense | income | living
  "group" TEXT,                             -- 预留
  icon TEXT,
  sort_order INTEGER NOT NULL DEFAULT 0,
  active INTEGER NOT NULL DEFAULT 1,        -- bool
  created_at TEXT NOT NULL DEFAULT (current_timestamp)
);
CREATE INDEX categories_user_kind_idx ON categories(user_id, kind);

-- 交易（记账主实体）
CREATE TABLE transactions (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL DEFAULT 'local',
  date TEXT NOT NULL,                       -- YYYY-MM-DD
  amount REAL NOT NULL,
  type TEXT NOT NULL,                       -- expense | income | transfer
  account_id TEXT REFERENCES accounts(id),  -- 恒为 NULL（见 B4）
  category_id TEXT REFERENCES categories(id),
  transfer_to_account_id TEXT REFERENCES accounts(id),
  pool_tag TEXT NOT NULL DEFAULT 'shark',   -- shark | living
  source TEXT NOT NULL DEFAULT 'manual',    -- manual | import | template
  note TEXT,
  created_at TEXT NOT NULL DEFAULT (current_timestamp)
);
CREATE INDEX tx_user_date_idx ON transactions(user_id, date);
CREATE INDEX tx_user_type_idx ON transactions(user_id, type);
CREATE INDEX tx_category_idx ON transactions(category_id);
CREATE INDEX tx_account_idx ON transactions(account_id);

-- 余额快照
CREATE TABLE balance_snapshots (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL DEFAULT 'local',
  account_id TEXT NOT NULL REFERENCES accounts(id),
  period TEXT NOT NULL,                     -- YYYY-MM
  balance REAL NOT NULL,
  source TEXT NOT NULL DEFAULT 'manual',    -- manual | import
  created_at TEXT NOT NULL DEFAULT (current_timestamp)
);
CREATE UNIQUE INDEX snapshot_account_period_idx
  ON balance_snapshots(user_id, account_id, period);

-- 周期账单模板
CREATE TABLE recurring_bills (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL DEFAULT 'local',
  name TEXT NOT NULL,
  kind TEXT NOT NULL,                       -- rent | telecom
  cap REAL,                                 -- 历史字段，已停用，仅保留
  due_day INTEGER,                          -- 历史字段，留给未来提醒
  note TEXT,
  active INTEGER NOT NULL DEFAULT 1,
  created_at TEXT NOT NULL DEFAULT (current_timestamp)
);

-- 账单执行记录（一条 = 一次缴费）
CREATE TABLE bill_records (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL DEFAULT 'local',
  bill_id TEXT NOT NULL REFERENCES recurring_bills(id),
  paid_at TEXT NOT NULL,                    -- YYYY-MM-DD
  settled_amount REAL NOT NULL,
  components TEXT,                          -- JSON [{name, amount}]
  note TEXT,
  created_at TEXT NOT NULL DEFAULT (current_timestamp)
);
CREATE INDEX bill_records_bill_paidat_idx ON bill_records(bill_id, paid_at);

-- 账单类型（全局可配置）
CREATE TABLE bill_types (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL DEFAULT 'local',
  kind TEXT NOT NULL,                       -- rent | telecom
  name TEXT NOT NULL,
  sort_order INTEGER NOT NULL DEFAULT 0,
  active INTEGER NOT NULL DEFAULT 1,
  created_at TEXT NOT NULL DEFAULT (current_timestamp)
);
CREATE INDEX bill_types_user_kind_idx ON bill_types(user_id, kind);

-- 电信充值台账（完全独立）
CREATE TABLE telecom_records (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL DEFAULT 'local',
  date TEXT NOT NULL,
  amount REAL NOT NULL,
  balance_after REAL,
  note TEXT,
  created_at TEXT NOT NULL DEFAULT (current_timestamp)
);
CREATE INDEX telecom_records_user_date_idx ON telecom_records(user_id, date);

-- 预算（停用，只建表不建入口）
CREATE TABLE budgets (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL DEFAULT 'local',
  name TEXT NOT NULL,
  period_type TEXT NOT NULL DEFAULT 'month',
  amount REAL NOT NULL,
  scope_category_ids TEXT,
  cycle TEXT NOT NULL DEFAULT 'calendar',   -- calendar | day22
  rollover INTEGER NOT NULL DEFAULT 0,
  active INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL DEFAULT (current_timestamp)
);
```

---

## 6. 种子数据与黄金基线（验收必须复现）

### 6.1 账户（`sort_order` 0..7）

| 顺序 | 名称 | type |
|---|---|---|
| 0 | 微信 | wallet |
| 1 | 支付宝 | wallet |
| 2 | 建设 | bank |
| 3 | 招商 | bank |
| 4 | 农业 | bank |
| 5 | 中银 | bank |
| 6 | 京东金融 | finance |
| 7 | 现金 | cash |

### 6.2 分类

- 支出 `kind='expense'`，`sort_order` 0..27，依次：咖啡、烟酒、餐饮、花呗*、数码、日用、居家、娱乐、交通、饮料、零食、水果*、礼物、亲友、高铁、汽车*、bt、彩票*、会员*、学习、服饰*、快递、通讯、医疗、长辈*、礼金、办公、宝宝*
  （带 `*` 的 8 类 `active=false`，归档但保留：花呗 / 水果 / 汽车 / 彩票 / 会员 / 服饰 / 长辈 / 宝宝）
- 收入 `kind='income'`，0..5：工资、报销、投资收益、礼金、退款、其他（全部启用）
- 伙食 `kind='living'`，0..3：早餐*、午餐*、晚餐*、餐饮（`sort_order=3`，唯一启用）

### 6.3 账单模板与类型

- `recurring_bills`：`{name:"房租（当月交下月）", kind:"rent", cap:2000, due_day:23}`、`{name:"电信套餐", kind:"telecom"}`
- `bill_types(kind='rent')`：租金、押金、水费、电费、热水费、公共设施区域服务费（`sort_order` 0..5，全部启用）

### 6.4 黄金数值（任何一项对不上就是实现错误）

交易口径（按 `substr(date,1,7)` 分组）：

| 月份 | shark 支出 | shark 收入 | living 支出 |
|---|---|---|---|
| 2026-01 | 1870.00 | 4848.00 | 839.00 |
| 2026-02 | 2891.00 | 4450.00 | 533.00 |
| 2026-03 | 2331.00 | 4078.00 | 579.00 |
| 2026-04 | 1386.00 | 1248.00 | 317.00 |
| 2026-05 | 2270.00 | 0.00 | 753.00 |
| 2026-06 | 15101.00 | 2000.00 | 380.00 |
| 2026-07 | 2041.00 | 1160.00 | 103.00 |
| 2026-08 | 1822.00 | 300.00 | 110.00 |
| 2026-09 | 0.00 | 0.00 | 471.00 |
| **合计** | **29712.00**（99 笔） | **18084.00**（7 笔） | **4085.00**（115 笔） |

快照与资产：

| period | 账户数 | 总资产 |
|---|---|---|
| 2026-01 | 7 | 42404.00 |
| 2026-02 | 7 | 47659.00 |
| 2026-03 | 7 | 47743.00 |
| 2026-04 | 7 | 57114.00 |
| 2026-05 | 8 | 59744.00 |

- 2026-05 比 2026-04 多出「京东金融」→ **账户指纹不同 → 2026-05 必须显示"不可比"**，不允许算成 +2630。
- 2026-01~04 账户集合完全一致，环比依次为 +5255 / +84 / +9371。

其他：

- 分类支出 Top（shark 全期）：娱乐 7672 / 学习 7289 / 餐饮 4320 / 居家 2519 / 交通 1976 / 高铁 930 / bt 836 / 亲友 808。
- 伙食全期只有「餐饮」一个分类，合计 4085。
- 房租 5 条记录：1941.71 / 1745.91 / 1799.16 / 1781.45 / 1788.93，合计 **9057.16**；其中 2026-02 含负项优惠 `{name:"押金", amount:-147.15}`。
- 电信 12 笔，累计 **5100**，`折合套餐 ≈ (5100/232).toFixed(1) = 22.0 月`。

---

## 7. 功能规格（逐页、逐交互）

### 7.1 总览 / 资产（对应 `/`）

数据源：`balance_snapshots` + `accounts`。

**顶部**：标题「总览」+ 月份选择器（只列**有快照的月份**，默认最新月）。

**三张统计卡**：
1. 总资产（所选月）：`¥42,404` 形式；下方环比行：
   - 可比：`▲ 环比 +5,255 元`（涨红）或 `▼ 环比 -120 元`（跌绿）；若跳过月份，追加「（较 2026-04，跳过 1 个口径不一致月份）」。
   - 不可比：`账户口径与往月不一致，本期不计环比`。
2. 参与快照账户：该月快照条数。
3. 快照覆盖：月份总数 + 「2026-01 ~ 2026-05」。

**资产变化图**：纯 SVG/Canvas 柱状图，**不引入图表库**（现有实现是零依赖 SVG，宽 640、高 220、上边距 28、下边距 30、左右 12、柱间距 8）。
- 柱色按环比：涨红 / 跌绿 / 首期或持平灰。
- 期数选择器自适应：候选 `[3,6,12,24]` 中只保留 `< 总期数` 的项，并始终追加「全部 N 期」；默认选最大可用值。5 期 ⇒ 选项为「近 3 期 / 全部 5 期」。
- 顶部不出现数字表格，柱子下方标 `YYYY-MM`。

**账户余额明细列表**：列 = 账户 / 类型（电子钱包·银行卡·金融平台·现金）/ 余额。按 `accounts.sort_order` 排序。空态「该月暂无账户余额快照」。

**必须没有的东西**：收入卡、支出卡、净额卡（统计页才有）。总览不出现任何 `transactions` 数据。

### 7.2 记账（对应 `/record`）

三块内容：记一笔 / 各月合计 / 记账账本（汇总 + 当月记录）。

**A. 记一笔（表单）**
- 支出 / 收入 切换（分段控件，默认支出；切换时清空已选分类）。
- 分类网格：仅显示 `active=true` 的分类，`sort_order` 升序，自适应列宽（最少 4.5rem 宽，多则等宽换行）。选中态：主色边框 + 主色 10% 底 + 主色文字。
- 网格下方固定操作行：`+ 新增`（内联输入框，Enter 提交 / Esc 取消）、`⚙ 管理`（切换模式；管理模式下列出**全部**分类含归档，点击即归档/恢复，归档项虚线边框 + 删除线 + 弱化色；管理模式有提示文案「点击分类可归档 / 恢复（已归档显示为虚线删除线）」）。
- 金额：大号输入（高 56、字号 30、左侧固定 `¥`），`inputMode=decimal`，String 输入，服务端 `round2`。
- 日期：默认今天（本地时区），可改。
- 备注：选填，maxLength 200，占位「如：地铁、日用品」。
- 提交按钮文案：`记一笔` / `记收入` / `保存中…`；编辑态 `保存修改`。
- 成功反馈（`aria-live`）：新增模式显示「已记一笔 ¥12.5」+ 灰色小字「可继续记下一笔」，并**清空金额与备注、分类回到未选**，便于连续录入；编辑模式不清空。
- 校验（zod 同款）：`amount` 必须是 >0 且 ≤ 9999999 的数字（错误文案：金额必须是数字 / 金额必须大于 0 / 金额过大）；`date` 必须 `^\d{4}-\d{2}-\d{2}$`；必须选分类（错误文案：支出需要选择分类 / 收入需要选择分类）；`note` ≤200。
- 编辑模式：顶部虚线提示条「正在修改一条已录入的记录」+「取消修改」；隐藏字段携带 id，走 update。

**B. 各月合计 · 记账账本（仅 shark）**
- 顶部三格：年度合计 / 月均 / 最高月。月均 = 年度支出 ÷ **有支出的月份数**（不是 12）。
- 12 行固定列出该年 1..12 月，每行：`M 月 | 支出占比条 | 支出 | 收入 | 笔数`；无数据月份支出/收入显示 `—`。
- 当前选中月（`?month`）对应行高亮：主色 5% 底 + 左侧 2px 主色竖条 + 文字加重。
- 底部粘底行「全年收支合计」。
- 数据源口径：`pool_tag='shark'`，支出与收入都算 shark；按年 `between('YYYY-01-01','YYYY-12-31')`。

**C. 记账账本（月份汇总 + 当月记录）**
- 标题行：标题「记账账本」+ 月份选择器（只列**有交易的月份**，倒序；默认落在最近有 shark 支出的月份）。
- 月度汇总：收入 `+xxx`（红）/ 支出 `−xxx`（绿）/ 净额（正数带 `+`，负数带 `−`，上方有分隔线）。净额 = 收入 − 支出。
- 当月记录：列 `日期(MM-DD) / 分类·备注 / 金额`；金额带符号与颜色（收入 `+` 红、支出 `−` 绿）。每行右侧有「修改」「删除」。
- 空态：「当月暂无记账账本记录；餐饮等伙食记录请在「伙食」页查看」。
- 分页：每页 5/10/20，默认 10。

### 7.3 伙食（对应 `/living`）

- 顶部两张卡：本月伙食（最新有交易月份，`¥4085` 形式，副文案 `N 笔 · M 天`）、日均（= 本月合计 ÷ **有记录的天数**，无记录时 0，副文案「按有记录的天数折算」）。
- **记一笔伙食**：
  - 无支出/收入切换（强制支出）。
  - 分类网格 = `kind='living'`，**默认选中「餐饮」**，选任意类别都归入 living。
  - 文案：「选任意类别都归入伙食账本（默认「餐饮」）」。
  - 金额/日期/备注同上，备注占位「如：午饭、食堂」。
  - 按钮「记一笔伙食」；成功文案「已记一笔（伙食）¥x」。
- **各月合计**：横向条列表（`BarList`），每行 月份 / 条 / 天数；条色 emerald 60%；每页 6/12/24，默认 12。
- **伙食明细**：列 `日期 / 类别 / 备注 / 金额(负号+tabular)`，取最近 120 条，每页 5/10/20/50，默认 10；行内可修改 / 删除。
- 没有预算卡、没有预算开关（`budgets` 表存在但永不读取）。

### 7.4 房租与电信（对应 `/bills`）

**房租（左）**
- 统计两格：已录 `N 次`、累计结算 `¥9057.16`。
- 「记一次缴费」折叠区：
  - 缴费日（默认今天）
  - 优惠（减免）输入，默认空=0
  - 金额输入：按 `bill_types(kind='rent', active=true)` 动态渲染，每项一个输入（可空=0）
  - 实时预览合计 = `Σ金额 − 优惠`（round2），必须与最终落库的 `settled_amount` 一致
  - 类型网格末位内联 `+ 新增类型`（输入名称，Enter/保存提交，`sort_order=max+1`，按 `(kind,name)` 去重）
  - 提交成功：「已保存房租：合计 ¥1788.93」，并清空所有金额与优惠
  - 校验：至少一项非零（否则「请至少填写一项金额」）；无启用类型时「请先添加至少一个房租类型」；非法数字「「水费」金额不是有效数字」
- 记录列表：列 `缴费日 / 组件明细 / 结算`；组件明细格式 `租金 1618.68 · 水费 4.5 · 公共设施区域服务费 99`，负项显示 `押金 −147.15`；每页 5/10/20，默认 5；可删除。

**电信（右）**
- 四格统计：充值笔数 / 累计充值 / 折合套餐（`累计/232` 保留 1 位小数 + ` 月`）/ 最新余额（无则 `—`）。
- 「记录一次充值」折叠区：充值日、充值金额（>0，≤999999）、充值后余额（可空，≥0）、备注（≤100）。
- 记录列表：列 `日期 / 备注 / 余额 / 金额`；备注列截断但可悬停/长按看全文；每页 5/10/20，默认 5；可删除。
- 卡片副标题固定：「预付费 · 独立台账（不进记账 / 统计）」。

### 7.5 存款（对应 `/savings`）

- 页面标题「存款」，一张大卡「每月存款（账户余额）」，副标题「支付账户按月记录余额，留空视为不改动」。
- 月份选择器（默认本月），可切到任意月份补录。
- 账户按 `type` 分组渲染（电子钱包 / 银行卡 / 金融平台 / 现金），每组小标题 + 「已填余额小计」，空组不渲染。
- 每个账户：名称 + 输入框（受控，初始值取该账户**最新一条**快照余额；留空 = 不改动）。
- 顶部「本次录入合计」条随输入实时更新（只统计留空以外的项）。
- 提交按钮：`保存 N 个账户余额`；至少填一个才可提交（否则「请至少填写一个账户余额」）。
- 成功：「已保存 2026-10 的 3 个账户存款」。
- `+ 新增账户`：名称（1..20，去重）+ 类型下拉（电子钱包/银行卡/金融平台/现金），`sort_order=max+1`，默认 `archived=false`。
- `⚙ 管理账户`：列出全部账户（含归档），每块右上角「归档 / 恢复」；归档态整块虚线边框 + 删除线 + 弱化；提示「点账户右上角可归档 / 恢复（删除即归档，历史快照保留）」。管理模式下输入框全部 disabled。
- 归档只改 `archived`，绝不删行、不删快照。

### 7.6 统计（对应 `/stats`）

- 月份 = 最近有交易的月份（无月份选择器，与总览/记账的区别要保留）。
- 三卡：支出（绿 `−x`，副文案 `N 笔`）、收入（红 `+x`，`N 笔`）、净额（正 `+` 负 `−`，副文案「收入 − 支出」）。
- 分类占比：横向条列表，标签=分类名，数值=金额，提示=`(金额/合计*100).toFixed(0)%`，标题旁显示「合计 ¥x」；每页 6/12/24，默认 12；空态「本月还没有支出记录」。
- 各月支出：横向条列表，提示=`N 笔`；每页 6/12/24，默认 12；空态「暂无支出记录」。
- **口径 = 全量**（不分 pool_tag），与记账页刻意区分。

---

## 8. 设计规范

### 8.1 视觉

- 风格：中性灰底 + 白卡 + 1px 边框 + 8px 圆角；不要渐变、阴影堆叠、玻璃拟态。
- 间距：页面 16（移动端）/ 24（平板）；卡片内 16；栅格 gap 16。
- 字体：系统字体；所有数字 `font-variant-numeric: tabular-nums`。
- 金额格式：`toLocaleString('zh-CN', { minimumFractionDigits: 整数?0:2, maximumFractionDigits: 2 })` ⇒ `42,404` / `1,788.93`。
- 颜色：
  - 收入/上涨 `#dc2626`（红），支出/下跌 `#059669`（绿），中性 `#6b7280`，主色沿用 shadcn 默认 `oklch` 主色或 `#2563eb`。
  - 归档态：虚线边框 + 删除线 + 40~60% 透明度。
- 卡片标题：14~16px 半粗；统计数字 24~30px 半粗。

### 8.2 交互约定

- 任何写操作：即时禁用按钮 + 文案变「保存中…」，成功后就地反馈（不弹 toast 打断连续录入）。
- 删除必须二次确认（原生 Alert / ActionSheet 均可），文案含日期 + 分类 + 金额，例：`删除 2026-05-23 房租记录？`。
- 归档类操作给轻提示，例：`已归档账户「招商」` / `已恢复分类「水果」`。
- 错误就近显示在字段下方，红色 12px；同时顶部保留一句总结（如「请检查表单填写」）。
- 空态必须指路（见 B17）。

### 8.3 导航

6 个入口：总览 / 记账 / 伙食 / 房租电信 / 存款 / 统计。手机端用**底部 TabBar**（记账与伙食是高频，放中间或第 1、2 位），TabBar 用图标 + 文字。

### 8.4 与 Web 端唯一允许的差异

Web 端「页面恒不滚动」是桌面视口约束。APP 端允许**纵向自然滚动**，但必须保留：分页/每页条数控件、卡片内独立滚动、统计条列表的期数/类数选择器。除此之外的交互不得删减。

---

## 9. 技术栈与架构要求

### 9.1 后端（必须独立成 HTTP 服务）

- 复用现有业务逻辑：优先把 `app/src/lib/db/queries/*` 与 `app/src/lib/actions/*` 的**校验与业务规则**迁到一个可被 API 调用的服务层，禁止在 API 里重新发明口径。
- 数据库：默认沿用 SQLite（文件 + WAL）；若选 Postgres 必须提供迁移脚本与等价 SQL（`substr` ⇒ `to_char` / `substring`）。
- 必须提供的端点（REST 或 JSON-RPC 均可，风格统一）：

| 方法 | 路径 | 语义 |
|---|---|---|
| GET | `/api/health` | 健康检查 |
| GET | `/api/categories?kind=` | 分类（含归档标记） |
| POST | `/api/categories` | 新增分类 |
| PATCH | `/api/categories/:id` | `{active}` 归档/恢复 |
| GET | `/api/transactions?month=&pool=` | 某月明细（含分类名） |
| GET | `/api/transactions/periods` | 有交易的月份列表 |
| GET | `/api/transactions/:id` | 单笔（编辑回填） |
| POST | `/api/transactions` | 新增（`book: record\|living` 决定 pool_tag） |
| PUT | `/api/transactions/:id` | 修改 |
| DELETE | `/api/transactions/:id` | 删除 |
| GET | `/api/summary?month=&scope=shark\|all\|living` | 月度收支（三口径） |
| GET | `/api/summary/year-breakdown?year=` | 某年 12 个月 **shark** 收支（固定 12 条，缺月补 0；记账页中列数据源） |
| GET | `/api/summary/month-totals?pool=&limit=` | 各月合计 |
| GET | `/api/summary/categories?month=` | 分类占比（全量支出） |
| GET | `/api/accounts?includeArchived=` | 账户 |
| POST | `/api/accounts` | 新增账户 |
| PATCH | `/api/accounts/:id` | `{archived}` |
| GET | `/api/snapshots?period=` | 某月余额明细 |
| GET | `/api/snapshots/periods` | 有快照的月份 |
| GET | `/api/networth?period=` | 总资产 + 环比（含 `comparable`、`skippedPeriods`） |
| GET | `/api/networth/series` | 总资产序列（升序） |
| POST | `/api/snapshots` | 批量保存某月余额（`{period, balances:{accountId:number}}`，留空=不改动） |
| GET | `/api/bills` | 模板 + 记录 + 类型 + 电信（可按 kind 拆） |
| POST | `/api/bills/rent-records` | 一次房租缴费 |
| DELETE | `/api/bills/rent-records/:id` | 删除 |
| POST | `/api/bills/types` | 新增账单类型 |
| PATCH | `/api/bills/types/:id` | 归档/恢复 |
| GET | `/api/telecom` | 充值记录 + 累计 + 最新余额 |
| POST | `/api/telecom` | 新增充值 |
| DELETE | `/api/telecom/:id` | 删除 |

- 响应约定：成功 `{ ok: true, data }`；失败 4xx/5xx + `{ ok:false, message, fieldErrors?: {field: msg} }`，`message` 中文、可直接展示。
- 认证：本阶段单用户。用静态 `API_TOKEN`（Header `Authorization: Bearer`）保护所有写接口，读接口同样要求，禁止裸奔；`user_id` 仍写 `"local"`。
- 服务端必须做：`round2`、zod 同款校验、`randomUUID()` 主键、`user_id` 赋值、月过滤。
- 时区固定 `Asia/Shanghai`。

### 9.2 移动端

- 默认方案：**React Native + Expo（TypeScript）+ expo-router**。备选（需在决策日志说明理由）：Flutter、uni-app（若同步要出微信小程序，选它）。
- 状态与请求：TanStack Query（或等价），所有写操作后刷新相关查询；不做本地乐观缓存（本阶段无离线需求）。
- 配置：后端 Base URL + Token 放在设置页（可编辑、持久化），默认 `http://127.0.0.1:38610`。
- 图表：资产柱状图用 `react-native-svg` 手写（或 Canvas），**不引入重型图表库**。
- 平台：Android 优先可运行，iOS 保证可构建；深色模式可选（若做，必须保持 §8.1 的颜色语义）。

### 9.3 不受欢迎的做法（会被判为不合格）

- 把 Server Actions 直接搬进 APP（不可能，但常见错误是试图复用 RSC 组件）。
- 在客户端计算月度汇总 / 环比 / 归口（必须由服务端算，口径只有一份）。
- 用浮点数直接展示（必须 round2 + 千分位）。
- 用 `toISOString()` 取"今天"。
- 引入 budget 入口、把电信写进 transactions、给房租加回账期、按分类名「餐饮」判断是否伙食。
- 为了"简化"把 shark/living 合并，或让统计页只算 shark。

---

## 10. 验收标准（必须逐条自证，附命令与输出）

### 10.1 数据层

1. 用 `app/data/ledger.db` 副本启动后端，以下接口返回值必须与 §6.4 完全一致（差 0.01 即失败）：
   - `GET /api/summary?month=2026-06&scope=shark` ⇒ `expense=15101, income=2000`
   - `GET /api/summary?month=2026-01&scope=living` ⇒ `expense=839`
   - `GET /api/summary?month=2026-05&scope=all` ⇒ `expense = 2270+753 = 3023`
   - `GET /api/networth?period=2026-05` ⇒ `current=59744, comparable=false`
   - `GET /api/networth?period=2026-04` ⇒ `current=57114, previous=47743, change=9371, comparable=true`
   - `GET /api/bills` ⇒ 房租记录 5 条、累计 9057.16；电信 12 条、累计 5100、最新余额取最后一条非空 `balance_after`
   - `GET /api/summary/year-breakdown?year=2026` ⇒ 12 条，2026-09 支出 0、收入 0（该月只有 living 的 471）
2. 写入幂等性：重复 POST 同一笔交易得到两条不同 id（允许），但 `round2` 后金额不得出现 `0.30000000000000004` 这类值。
3. 快照保存：同一 `(account, period)` 连续保存两次只留一条；留空账户不产生行。

### 10.2 端到端（APP 内手工 + 自动化脚本都要过）

4. 记账：新增一笔 `12.5 / 交通 / 今天 / 备注` ⇒ 记账页汇总支出 +12.5、当月记录首行出现、总览**不变**、统计页支出 +12.5。
5. 伙食：新增一笔 `20 / 餐饮` ⇒ 伙食页合计 +20、日均随之变化、记账页**不出现**、统计页支出 +20。
6. 归口：记账页选「餐饮」记一笔 ⇒ 该笔出现在记账账本（shark），**不**出现在伙食页。
7. 编辑：改金额后列表与三处汇总同步；删除后回滚。
8. 房租：勾选 3 项 + 优惠 10，预览合计 = 落库 `settled_amount`，组件明细可读，`Σcomponents == settled`。
9. 柜台类型：新增「物业费」类型 ⇒ 房租表单立刻多一个输入框；归档后消失、记录不丢。
10. 存款：留空 2 个账户只填 1 个 ⇒ 只有 1 条快照被写；总览该月总资产按新值变化；环比在口径不一致时显示"不可比"。
11. 归档：归档一个分类 ⇒ 记账网格消失，管理模式可见并可恢复；归档账户 ⇒ 存款网格消失，历史余额仍在总览可见。
12. 冷启动：断网时展示明确的错误与重试按钮，不白屏、不崩溃。

### 10.3 工程质量

13. `npm run lint` / `tsc --noEmit` 零错误；后端有 ≥1 个集成测试脚本覆盖上述第 1 组断言（可执行：`npm run verify`）。
14. README 包含：如何启动后端、如何配 Base URL、如何跑验收脚本、已知限制。
15. 无硬编码密钥；`API_TOKEN` 从环境变量读取。

---

## 11. 交付物

- [ ] `server/`（或等价目录）：HTTP API + 业务服务层 + 迁移/种子脚本 + `verify` 验收脚本
- [ ] `mobile/`：可运行的 APP 工程（可 `npm run android` / `npm run ios` 或 `eas build` 说明）
- [ ] `docs/决策日志.md`：技术选型、与 Web 端差异、未实现项、已知风险
- [ ] `docs/API.md`：端点、请求/响应示例、错误码
- [ ] `README.md`：一页启动指南
- [ ] 验收输出：`verify` 脚本真实运行日志（贴进决策日志）

## 12. 执行顺序（建议，可按需调整但必须报告偏离）

1. **核对现状**：读 `app/src/lib/db/{schema.ts,queries/*}`、`app/src/lib/actions/*`，把 §4/§5 与代码逐条对齐，发现不一致先报告（不要擅自改口径）。
2. **起后端**：DB 副本 + 只读接口 → 跑 §10.1 断言 → 再补写接口。
3. **APP 骨架**：TabBar + 6 个页面空壳 + 请求层 + 设置页（Base URL / Token）。
4. **按优先级实现**：记账 → 伙食 → 总览 → 统计 → 存款 → 房租电信（先高频后低频）。
5. **验收**：逐条跑 §10，记录结果；不过的必须修到过，或将原因写入决策日志并标记为未完成。
6. **交付**：按第 11 章清单。

## 13. 汇报格式（每个阶段结束必须给）

```text
完成：
验证：（命令 + 关键输出，尤其是 §10.1 的黄金数值）
未完成：
剩余风险：
下一步：
```

---

## 附录 A：现有 Web 端文件对照表（供实现时参考，不必逐行复刻）

| 关注点 | 文件 |
|---|---|
| 数据模型 | `app/src/lib/db/schema.ts` |
| 交易查询/口径 | `app/src/lib/db/queries/transactions.ts` |
| 资产/快照/环比 | `app/src/lib/db/queries/snapshots.ts` |
| 账户 | `app/src/lib/db/queries/accounts.ts` |
| 账单/电信/类型 | `app/src/lib/db/queries/bills.ts` |
| 记账写入口 | `app/src/lib/actions/transactions.ts`（`resolveBook` 是归口唯一真相） |
| 分类管理 | `app/src/lib/actions/categories.ts` |
| 账单写入口 | `app/src/lib/actions/bills.ts` |
| 快照写入口 | `app/src/lib/actions/balances.ts` |
| 账户管理 | `app/src/lib/actions/accounts.ts` |
| 页面 | `app/src/app/{page,record,living,bills,savings,stats}/page.tsx` |
| 表单/网格/列表 | `app/src/components/{transaction-form,category-grid-add,balance-form,data-list,month-breakdown,asset-trend-chart}.tsx` |
| 设计约束原文 | `docs/system_design-round6.md`、`todo.md` |

## 附录 B：待用户拍板的决策项（Agent 必须先问，不得自行决定）

1. 移动端技术栈：React Native(Expo) / Flutter / uni-app（若未来要出微信小程序，选 uni-app）。
2. 后端形态：沿用 SQLite 自托管 / 迁 Postgres（A2）/ Supabase。
3. 是否需要多设备同步与登录（决定是否现在就引入真实账号体系）。
4. 部署环境：局域网自用 / 公网 HTTPS（涉及备案与证书）。
5. 是否需要导入历史 Excel（现有脚本：`app/scripts/seed.ts`、`import-telecom.ts`）。

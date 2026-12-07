# huayoupu-ledger 二开方案：汇总阅读增强

> 本仓库是唯一工程主体。原 `Ledger` 的需求已迁入 `docs/ledger-requirements.md`，旧设计材料在 `_archive/docs-legacy/`。
> 2026-11-29 修订：整体替换原「按账本拆分」方案，原稿归档于 `_archive/docs-legacy/huayoupu-ledger-refactor-book-split-2026-11-29.md`。

## 目标与边界

本仓库 `huayoupu-ledger` 是唯一工程主体，不新建第二套账本，不改记账口径。真正要解决的问题是**汇总分析读不到、读不明白**——尤其是市面上把部分统计放进会员墙的情况。本地离线、无账号、无订阅这层已经具备；本方案只处理剩下那部分“用起来不顺”。

原 `Ledger` 工程的需求与已确认口径收在 `docs/ledger-requirements.md`，其中「两套体系彼此独立记账」等与本方案冲突的条目仅作历史记录，一律以本方案为准。

分析基线为 `master` 上的 `ea07c243198887b5c1131d29268c8ed0f7c0c13e`；首批汇总与发行链路改动已合并进 master，并以 `v0.5.114-xeu-V1.0.0` 发行。本仓库采用 GPL-3.0-only，分发衍生版本前按原许可证核查源码提供和许可声明要求。

**明确不做**

- 不新增 `book` 字段，不拆普通账本与生活账本
- 不重新定义收入、退款、报销、转账的统计口径
- 不在本阶段迁移真实历史数据
- 不为“以后可能的分析”预留字段或抽象层
- 不接入外部数据库，也不为云同步预留抽象层。当前是无账号、无 INTERNET 权限的单机应用；只有出现多设备同步、自动备份上云或家庭共享之一，才另立议题评估。旧 `Ledger` 的 Supabase 两阶段方案属归档口径，不继承。

## 现状：已经具备的汇总能力

先看清哪些东西已经存在，避免把已有能力写成待开发。

| 能力 | 入口 | 说明 |
| --- | --- | --- |
| 月统计 | `data/LedgerReadView.kt` 的 `summary()`；`ui/LedgerWebBridge.kt` 的 `statistics()` | 当月与上月的收支总额、分类聚合、按日分布 |
| 任意区间账单汇总 | `data/BillReport.kt` 的 `Criteria`；`generateBillReport()` / `billReportPage()` | 起止日期、标签（可要求全匹配）、收支方向、分类、报销条件；明细分页读取 |
| 汇总导出 | `ui/BillReportController.kt` 的 `FORMATS` | PNG、PDF、XLSX，导出为本地文件 |
| 标签维度 | `data/BillTags.kt`；`records(tag=)`；`BillReport.Criteria.tags` | 标签独立于分类、收支与统计口径，适合标记三餐 |
| 月度预算 | `assets/web/monthly-budget.js`；`setMonthlyBudget()` | 复用目标已有能力 |
| 账户与转账 | `data/AccountPostings.kt`、`data/AccountTransfers.kt` | 转账独立成表，不进 `records` 的收支统计 |

结论：**数据层基本够用，缺的是“怎么读”，不是“有没有数据”。** 所以本方案以使用先行、按需补展示为原则。

### 已补上的首批汇总（2026-11-29）

没有等两周，先按现有数据补了四项：

- **标签汇总**：按标签聚合支出，三餐打标签后直接看到合计
- **商户排行**：支出金额 Top 10
- **时间分布**：≤45 天按日、≤180 天按周、更长按月
- **指标**：日均支出、最高单期支出、有支出的期数、待报销余额

实现只在 `BillReport.preview()` 增加派生字段，`bill-report.js` 与 `bill-report.css` 负责展示；没有改数据库、桥接契约或统计口径。改动在 `feat/summary-read` 分支上，共 3 个文件。

## 三餐怎么处理

三餐用**标签**标记，不建账本、不改数据库、不新建统计口径。

- 记账时通过现有 `save()` 的 `tags` 参数写入标签，走的就是普通记账路径
- 月统计和任意区间汇总都能按标签筛出三餐开销
- 标签是独立维度，切换分类名称、退款报销归属都不会影响三餐的筛选结果

**快捷录入页（可选，放到最后）。** 如果两周后确实嫌每次打标签麻烦，再加一个页面：选早/午/晚、填金额、默认当天，调用现有 `save()` 并固定写入标签。它只改 WebView 资产和 `LedgerWebBridge` 的调用契约，不引入新的数据表或新的记录类型。

## 实施顺序

### P0 · 建立本地基线

```bash
cd /Users/xeu/Desktop/Work/Project/huayoupu-ledger
# 全新检出时才需要建分支；当前工作副本已在 feat/summary-read
git switch -c feat/summary-read ea07c243198887b5c1131d29268c8ed0f7c0c13e
bash ./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug
```

本地已有 `.github/workflows/android.yml`，内含 JDK 21、单测、debug 构建与 instrumentation 测试命令，可作为 GitHub Actions 的现成起点。

### P1 · 真实使用两周

所有三餐开销打上标签。同步记一份“想看但看不到、或者看着费劲”的汇总清单，每条按两类归档：

- **展示问题**：数据已经算出来了，只是界面不好读、入口太深、导出不方便
- **数据问题**：确实缺一个计算或维度

这一步不写代码。清单没形成之前，不做 P2。

### P2 · 按缺口补展示

- 优先在 WebView 资产和桥接层解决；只有确认“数据没算”才动 Kotlin 聚合代码
- 改动聚合时补测试，用合成数据锁住总额、分类、按日三个口径不回归
- 不修改 `records` 表结构；如确需上调数据库版本，先导出账本数据副本——版本上调是单向迁移
- 每项改动以“能在本地看到并导出”为完成标准，不引入账号、联网或订阅

### P3 · 三餐快捷录入页（按需）

只有 P1 证明这是真痛点才做。桥接契约变更与 Web 资产放在同一提交内，避免页面与原生版本错配。写完继续走现有 `save()` 路径，不另建数据模型。

### P4 · 其他模块（不在本方案范围）

房租、电信、资产净值、伙食预算、历史数据迁移保留为独立议题，等汇总阅读这条线稳定后再逐项评估。旧工程 `Ledger` 暂留本地，核对完之前不删除；其设计材料已迁入本仓库 `_archive/docs-legacy/`，冲突口径仅作参考，以本方案为准。

## 验收

- 任一汇总需求能在本地看到并导出 PNG / PDF / XLSX，无会员墙、不联网
- 三餐标签能在月统计与任意区间汇总中筛出
- 新增、编辑、退款、报销、转账的既有口径不变
- Android 测试与 debug 构建通过

## 待办

### 设置项进备份

完整 ZIP 备份已包含账单、账户、转账、分类、报销、渠道配置和图片，但 SharedPreferences 里的设置不在其中，重装后会回到默认值。先区分两类：**业务设置**需要进备份，**设备授权状态**不应跨设备恢复。

- [ ] 盘点设置项：业务设置（`monthly_budget`、`screenshots_policy`）与设备状态（`background_setup`、`permission_setup`、`notification_feedback`、`capture_health`、`shake_runtime`）分开列出
- [ ] 业务设置写入 `LedgerArchive` 的 manifest，保持现有 `format` / `version` 兼容
- [ ] 恢复时校验字段并回填；旧备份缺字段时用默认值兜底，不报错
- [ ] 设备授权状态不进备份，恢复后引导用户重新授权
- [ ] 用合成数据验证：备份 → 卸载重装 → 恢复，预算金额与截图保留策略一致

验收：新备份恢复后设置项与备份前一致；旧版备份仍可读。

## 待确认

1. 三餐标签的粒度：统一用`三餐`，还是拆成`早餐` / `午餐` / `晚餐`
2. 两周使用里最想看到的汇总究竟是什么——先记下来，别先设计
3. 快捷录入页是否值得做，用了两周再定

原 `Ledger` 工程连同真实账本、旧数据库、Excel 和含真实数据的报告暂留本地，核对完再决定删除范围；开发、测试和迁移演练一律使用合成数据。

## 我的页（设置）的状态刷新

设置页原先和账单页共用一条刷新链：每次 `app.changed()` 都让 `snapshotFirst` 重读 60 条账单、全部账户与分类，只为取 `channels` / `automatic` / `captureHealth` 三个字段；点一个开关还会有两次快照（原生 push 一次、`setTimeout(refresh,100)` 兜底再一次）。

现在分三层：

- `LedgerWebBridge.settingsSnapshot()`：只回 `channels`、`automatic`、`captureHealth`、`automationRunning`、`status`、`version`，读状态不再拖账本。`channelsJson()` / `automaticJson()` 与原全量快照共用，避免两份定义漂移。
- `app.js` 的 `syncState()`：停在设置页走轻量快照，其它页仍走完整 `refresh()`；离开设置页时补一次完整刷新，账单不会停在旧数据。
- 开关的中间态：`setChannel(true)` 实际是 `permissionSetup.start()`，关闭支付应用会弹 `MintDialog` 确认，都不是本地布尔翻面。所以点下去只 `markPending()` 把该行标成 `aria-busy` 并显示「正在打开系统设置…」，下一次快照回来再由真实状态收尾；12 秒兜底清标记，避免用户中途放弃时一直转圈。通道文案由 `channelCopy(key,state)` 统一产出，开关、状态胶囊和 `aria-label` 共用一份。

验收：停在我的页连点两个开关，全量快照计数不增加；返回首页时账单刷新一次；拒绝授权或取消确认后开关回到真实状态。

## 我的六个功能页的统一外壳（2026-12-07）

`账单汇总 / 分类管理 / AI / 商户知识库 / 账单与备份` 原来三套呈现（整屏页、旧 web sheet、无壳卡片），统一到「数据与隐私」那一套：白底、30px 顶角、薄荷色横杠、21px 标题 + 13px 副标题、无右上角关闭、底部等宽动作。

- web 侧：`#sheet` 增加 `.panel-mode`；`showSheet(title, html, {panel, subtitle})`；`openSettingsPanel()` 把 `#vision-ai` / `#merchant-profiles` 的 `.card` 搬进面板（`.vision-ai-actions` 搬进 `#sheet-footer` 吸底），关闭时搬回原 section。`settings-v30.css` 里 `#vision-ai ` / `#merchant-profiles ` 改成 `:is(#vision-ai,#sheet-content) `，否则卡片搬进面板后表单样式全丢。
- 横杠：`#sheet-handle` 支持 pointer 上下自由拖动改内联高度，松手停在当前位置；只有拖到 ≥92% 视口才吸附满高（`sheet-expanded`），键盘 Enter/Space 仍走双档并清掉内联高度。命中区靠 `padding:12px 10px` + `background-clip:content-box` 放大到 50×28，视觉仍是 30×4；`pointerdown` 里 `preventDefault()` 配合 `-webkit-tap-highlight-color:transparent` 消掉点击时的焦点框和触摸高亮方块。
- 原生侧：`MintDialog(... closable=false)` 让 `privacy()` / `showAbout()` 不再有「关闭」；`showEmbedded` 的横杠包进 16dp 触摸区。
- 已知缺口：原生「数据与隐私」页的横杠目前只有外观，拖拽手势未接（页是贴底 wrap 高度，`EmbeddedModelPage` 里的拖拽实现已移除，避免留下死代码）。要做的话得改成「顶部 36dp 区域拦截 touch，直接改 `page.layoutParams.height`」，web 侧同款逻辑可复用。

## 搜索框的金额语法（2026-12-07）

搜索框同时吃关键字和金额，金额部分由 `LedgerReadView.amountClause`（SQL）和 `app.js` 的 `amountMatches`（客户端二次过滤）共用一套规则，两边必须同步改，否则原生放行、前端又筛掉：

| 输入 | 含义 |
| --- | --- |
| `15` | 15.00–15.99 这一元区间 |
| `15.5` | 精确 15.50 |
| `>15` `>=15` `<15` `<=15` `=15` | 比较（整数按元，带小数按分） |
| `10-16` `10~16` `10至16` | 闭区间 |
| `-15` `−15` | 按绝对值，和列表里支出的负号显示无关 |
| `¥15.50` `1,500` | 符号与千分位忽略 |

回归：`AmountSearchSyntaxTest`（instrumented，13 条）、`scripts/check-ledger-search.cjs`（浏览器，金额命中/改金额重绘/比较/区间/负号）。

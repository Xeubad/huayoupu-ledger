# 拾账｜支付宝商户纠错与自动记账弹窗 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修正支付宝渠道占位误识别，交付三种可独立调节的原生结果卡及隔离试播。

**Architecture:** core 识别商户证据，Android 在学习和排行入口复用判定。正式卡与 Activity 试播只共享无业务依赖的渲染器；Web 只负责两个入口。

**Tech Stack:** Kotlin/JUnit、SQLite、Android Views、SharedPreferences、WebView、Playwright。

**Spec:** [批准设计](../specs/2026-12-14-shizhang-ocr-popup-design.md)

**实施状态（2026-12-14）**：[本轮验收记录](../../../tasks/shizhang-ocr-popup-acceptance.md)。批次 1–3 已落地；批次 4 已完成独立复核修复及离线检查。退款净额误拦仅桩回放，AndroidTest 仅编译打包，设备验收未执行，非发布。下文保留原计划与建议命名；最终 Debug 包名及证据以验收记录为准，不是下方沙箱命令的 `.deviceqa` 产物。

## Global Constraints

- 仅合成输入、离线依赖；不联网、不接设备、不用真实数据、不删除、不提交、不委派。只改新识别路径，不迁移历史，不放宽授权、待核、去重或入账条件。
- 仅自动记账结果卡；系统通知、进度及失败胶囊沿用旧行为。不做位置扩展或拖拽。五项设置均为本期必做。
- 下列新增名为建议契约；每个小节先写断言，运行对应命令确认目标行为失败，再做最小修改并原命令复跑。缺依赖、未发现用例、跳过或仅编译均不算测试通过。

## Review Focus

1. 标签、门店招牌和法人全称冲突，不能把渠道或页尾文字当店名（1a）。
2. 占位排在榜首时不能挤掉真实商户，更不能少算支出（1b）。
3. 单项越界、取消或重启不能串改另 14 项（2a、3）。
4. 触摸取消、选择器未关、旧回调迟到不能误关新卡（2b）。
5. 试播误接正式回调会读账或申请权限，必须用替身计数（3）。

---

## 路径和离线入口

以下路径按前缀展开，命令从仓库根执行（JDK 21，已缓存 SDK、Gradle、Node 与浏览器）。

```bash
C=core/src/main/kotlin/net/ankio/ledger/core
T=core/src/test/kotlin/net/ankio/ledger/core
K=app/src/main/java/net/ankio/ledger
U=app/src/test/java/net/ankio/ledger
D=app/src/androidTest/java/net/ankio/ledger
W=app/src/main/assets/web
export PLAYWRIGHT_MODULE="$PWD/tools/ui-checks/node_modules/playwright"
g() { bash ./gradlew --offline -PledgerDeviceSandbox=true -PledgerAbi=arm64-v8a "$@"; }
unit() { g :app:testDebugUnitTest --tests "net.ankio.ledger.$1"; }
```

## 1 · 商户解析、入库学习与统计隔离

### 1a · core 判定

- [ ] 在 `T/LocalOcrBillParserTest.kt` 增 `alipayMerchantMatrix`：普通「合成早餐铺」、明确「收款方：合成早餐铺」、无店名，各加/不加更靠近金额的「支付宝扣款」。六组均断言 `amountCents=1000L`、`EXPENSE`、`reliable=true`；前四组真店名，后两组显示「支付宝支出」但商户不可信。运行 `g :core:test --tests '*LocalOcrBillParserTest'`，确认干扰组复现。
- [ ] 修改 `C/LocalOcrBillParser.kt`、`C/Models.kt`：新增 `isChannelPlaceholder(text: String): Boolean`，归一化后整值比较，覆盖候选及最终兜底。支付宝有效收款方、商户名称先于几何近邻；区分页尾法人全称与真实招牌。用 `ParsedBill.merchantTrusted: Boolean` 表达商户证据，避免复制后沿用旧值，不改 `reliable` 的金额及入账语义。
- [ ] `T/MerchantLayoutTest.kt` 增标签与邻店冲突、渠道字样真实店名、无可靠金额、乱序用例；保留原「合成米粉」对「合成餐饮有限公司」断言。`g :core:test` 全绿，含 `DecoratedPaymentMerchantTest`、`DuplicateDetectorTest`，不得以删断言处理冲突。

### 1b · 存储与查询

- [ ] 新增 `U/data/MerchantEligibilityTest.kt`：`MerchantNames.key("支付宝扣款") == null`、兜底同样为空、含该字样真实店名仍有键。运行 `unit data.MerchantEligibilityTest`。扩充 `D/data/MerchantEnrichmentTest.kt` 和 `D/assistant/AssistantQueryServiceTest.kt` 的合成库对账断言。
- [ ] 修改 `K/data/{MerchantNames,MerchantProfiles,LedgerStore}.kt`：复用 1a 整值判定，守住新入库、分类记忆、`learn` 与回填入口；不删除旧档案，不改变存量备份可读性。`K/assistant/AssistantQueryService.kt#group` 仅商户分组排除占位，在截取 Top N 前完成；不改公共 `where`、`totals`、分类和明细查询。
- [ ] 重跑 `unit data.MerchantEligibilityTest`、`unit data.CategoryResolverTest`、`unit data.MerchantBackupTest`。待设备：两笔不同交易各 1000 分，明细 +2、同区间支出 +2000 分，新增档案、学习、假排行均 0，榜首占位不挤掉下一真实店名；前后逐项比较历史账单与旧档案。

## 2 · 原生样式、持久化和结果卡

### 2a · 样式契约

- [ ] 新增 `U/capture/PopupSettingsTest.kt`，跑 `unit capture.PopupSettingsTest`：首选 B，A/B/C 分别改五项，编码往返保留选择与 15 值；逐字段测上下限、非法档位、单项越界只回退该项，未知模板临时选 B。校验切换保稿、取消还原、仅重置 A。
- [ ] 新增 `K/capture/PopupSettings.kt`：`PopupTemplate` 枚举 A/B/C，`PopupStyle(size: PopupSize, widthPct: Int, textSp: Int, radiusDp: Int, seconds: Int)`，`PopupSettings(selected: PopupTemplate, styles: Map<PopupTemplate, PopupStyle>)`；纯函数 `defaults(template: PopupTemplate): PopupStyle`，不可变草稿。大小小/标准/大仅调内边距、行距、图标，默认标准；宽 60–100%（70/85/95），正文 14–22 sp（16），圆角 8–32 dp（32/20/16），停留 3–15 秒（6）。
- [ ] 新增 `K/capture/PopupSettingsStore.kt`：`load(): PopupSettings`、`save(value: PopupSettings): Boolean`，独立偏好单键保存整份快照；后台写成功才确认，加载降级不回写。纯编解码与草稿走 JVM 测试，重跑 `unit capture.PopupSettingsTest`；跨进程重启另验。

### 2b · 共享渲染与实卡宿主

- [ ] 新增 `U/capture/PopupLayoutTest.kt` 与 `D/PopupResultTest.kt`；`unit capture.PopupLayoutTest` 先锁住安全区、窄屏大字、圆角上限、A 临时展开及计时状态机。Android 测试覆盖来源限制和旧回调，保留 `D/RecognitionBannerFallbackTest.kt`。
- [ ] 新增 `K/capture/PopupLayout.kt` 计算展示状态与尺寸，`K/capture/PopupRenderer.kt` 提供 `render(context: Context, model: PopupViewState, onAction: (PopupAction) -> Unit): View`。状态仅含展示值、样式、展开态、可用动作；事件为展开/收起、账户、分类、报销。渲染器不取账本、服务、偏好、网络或窗口。A 单行金额+短名+展开提示，本次展开后可收起；B 突出金额、商户分类及紧凑操作；C 分行常显、长名换行。用 `#FBF7F0`、`#3C3028`、`#C87842`，正负号、深色对比、金额按比例放大。
- [ ] 修改 `K/capture/RecognitionBanner.kt`，复用 `K/capture/ResultAccountPanel.kt` 的 `ResultPicker`。自动结果按任务取得一次配置，替换 `showResult` 固定宽度及结果卡 `scheduleResultExpiry` 固定时长，不改系统通知和 `showCapsule`。按安全区避挖孔，圆角 ≤ 短边一半，必要时临时加宽、换行或折叠次要信息，金额与操作可达。实卡宿主校验 token、账单身份、来源与方向；账户可不关联，摇一摇不可改分类，报销按资格。按下或开面板暂停，松手/取消且无面板才恢复，关面板给足时长，过期回调失效。
- [ ] 重跑 `unit capture.PopupLayoutTest`、`g :app:assembleDebugAndroidTest`。交给 3 的只有设置仓库、展示模型与渲染契约，不传正式操作回调。

## 3 · Activity 个性化、Debug 与 Web 我的入口

- [ ] 新增 `scripts/check-popup-entry.cjs`，仿 `scripts/check-layout.cjs` 本地文件加载和模拟桥，禁止外部请求。`node scripts/check-popup-entry.cjs` 先见入口缺失；断言「我的 → 个性化 → 自动记账弹窗」及独立「Debug · 启动弹窗」各点击一次只调对应桥一次。新增 `D/PopupEditorTest.kt` 验证三模板编辑、隔离与退出。
- [ ] 修改 `W/{index.html,app.js,settings-v30.css}`、`K/ui/{LedgerWebBridge,MainActivity}.kt`。两个无参 `@JavascriptInterface` 方法 `openPopupEditor()`、`previewSavedPopup()` 通过 `onMain` 调 Activity，不接受 Web 提供的账单、窗口参数或任意动作。
- [ ] 新增 `K/ui/PopupEditor.kt`、`K/ui/PopupPreview.kt`：Activity 内容区承载三等权模板与五项控件，改动即预览；一次保存全部，下次结果生效；取消/返回丢弃，恢复当前默认不动另两套。Debug 读已保存 B、编辑页试播读草稿 A。仅注入合成模型与内存回调，选择和标记退出即丢弃；销毁取消计时并移除视图，不调用正式服务或系统悬浮窗。
- [ ] 重跑 `node scripts/check-popup-entry.cjs && npm run checks:ui`、`g :app:assembleDebugAndroidTest`。待设备以替身核对两入口付款、权限请求、采集、联网、账单读写、学习调用均 0；验证取消后重开、重启恢复 15 值、只重置 A 后 B/C 不变、切回 B 无需重置。

## 4 · 独立审查、修复和离线验证

- [ ] 与实现分开审查：逐条对照设计 §四及上面五个风险，复查新增文件与 `git diff`；重点追踪占位→档案/排行、触摸→过期、试播→回调三条路径。每个缺陷先补最小失败用例，修复后复跑责任批次和下列总回归，不绕过失败。
- [ ] 从根目录运行（沿用上方环境），各命令成功，核对实际测试数、跳过、缓存复用与 lint 错误；仅缓存命中不冒充本次重跑。

```bash
g :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest
npm run checks && npm run checks:ui
node scripts/check-popup-entry.cjs && node scripts/check-assistant-statistics.cjs && node scripts/check-shizhang-statistics.cjs
git diff --check
git status --short
```

- [ ] **交接**：1 输出商户规则及六组前后对照；2 冻结设置与渲染接口供 3 使用；3 交入口和隔离断言；4 汇总修改路径、红绿证据、未测与阻塞。仅后续独立授权的空白模拟器运行上述 `D/` 合成测试，另核对实际悬浮窗、按压暂停、窄屏大字、重启和通知回退。当前只编译 AndroidTest，不以 Web 预览或 APK 构建代替设备通过；不提交。

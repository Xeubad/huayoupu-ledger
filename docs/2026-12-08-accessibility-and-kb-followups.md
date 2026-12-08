# 无障碍保活与商户知识库：后续待办与检查项（2026-12-08）

对照分支：`fix/auto-kb-accessibility`（基线 `cb0545c`）。
本轮只做「不易被关 + 关掉能知道 + 一键引导」，不做越权自启。下面列出不需要再查的结论、未完成项和回归检查。

## A. 已确认结论（不用再查）

| 项 | 结论 | 证据 |
|---|---|---|
| 划掉最近任务后自动恢复 | 不可能 | 真机 9da52bb4：force-stop 后 `stopped=true`、进程消失、`enabled_accessibility_services=null`；广播 / 服务 / 闹钟均不派发 |
| 应用自行重开无障碍 | 越权 | 写 `Settings.Secure.enabled_accessibility_services` 需要 `WRITE_SECURE_SETTINGS`（`signature\|privileged`） |
| 用无障碍服务点自己的开关 | 逻辑不成立 | 服务被关掉的那一刻它自己就不存在 |
| Home 退出 / 关屏待机 | 前台服务可保 | 真机 90s / 120s 后仍连接 |

## B. 无障碍待办（按优先级）

状态：全部 `not_started`。

### B1 断开通知（P0）

- 问题：`app/src/main/java/net/ankio/ledger/capture/ScreenCaptureService.kt` 的 `onUnbind` 只做 `releaseConnection()`，断开静默；而 `CaptureHealth.blocked()` 的用户可见反馈依赖 `showReadinessFeedback()`（要求 `current != null`），进程外发不出任何东西。
- 要做：`onUnbind` 中当 `channels.captureEnabled() && captureHealth.permissionDefinitelyMissing()` 成立时发通知「页面识别已关闭，点此恢复」，点击直达 `Settings.ACTION_ACCESSIBILITY_SETTINGS`（入口复用 `MainActivity.kt` 现有跳转）。
- 检查：
  1. 手动关掉无障碍开关 → 期望 5 秒内出现通知；点击进入无障碍页；重开后通知消失。
  2. `captureEnabled=false` 时关掉无障碍 → 期望**不**通知。
  3. 正常 Home 退出 → 期望**不**通知（连接还在）。

### B2 开机 / 覆盖安装后自检（P0）

- 问题：仓库内没有任何 `BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` 接收器，重启后识别静默失效。
- 要做：新增接收器 + `RECEIVE_BOOT_COMPLETED`（normal 权限），启动自检 `permissionDefinitelyMissing()`，命中则发 B1 同一条通知。
- 检查：
  1. `adb reboot`，开机后不打开应用 → 期望出现通知。
  2. `adb shell am force-stop net.ankio.ledger` 后 `adb reboot` → 期望**没有**通知（force-stop 后系统不派发，属已知限制，不是 bug）。
  3. `adb install -r` 覆盖安装 → 期望自检执行。

### B3 开启识别时必走白名单引导（P0）

- 现状：电池豁免（`BackgroundBatteryPolicy.request()`）、MIUI 自启动、最近任务加锁都已在 `PermissionSetupController` 里，但只是设置页的可选步骤。
- 要做：首次开启 OCR 时按顺序走一遍，允许跳过但记录 `_skipped`；不阻塞识别本身。
- 检查：清应用数据 → 开启识别 → 期望依次出现 电池豁免（系统弹窗）/ 自启动 / 加锁 三步；跳过任一步后在 `capture_health` 里能看到 `_skipped` 标记。

### B4 文案与验收口径（待主人拍板）

「划掉最近任务需手动重开」是否写进引导文案和验收标准。不写清楚，用户会把 force-stop 当 bug 报。

### B5 通知渠道（待主人拍板）

复用 `capture_keepalive`（`IMPORTANCE_LOW`，静默）还是新建 `IMPORTANCE_DEFAULT` 渠道。B1 / B2 的提醒要被看见才能起作用，建议新建。

## C. 商户知识库改动 → 回归检查

本轮改动：`MerchantProfiles.learn()` 自动写低权重 `auto` 档案、`backfillFromRecords()` 一次性回填、`RECENT_LIMIT` 5→20、`HISTORY_MIN_SAMPLES` 2→1、用户改分类升级为 `SOURCE_USER`。

> 2026-12-08 订正：`MerchantNames` 不再削尾部备注 / 门店后缀。削除会把「咖啡(东门店)」和「咖啡(西门店)」归成同一 key，串图标、串知识库分类（`MerchantIconTest` 回归即因此）。现有算法回到 0.5.114 已发布行为，只做 NFKC + 空白折叠 + 小写，`merchant_profiles` / `merchant_icons` 无需迁移。

### C1 回填只跑一次

- 检查：安装后第一次启动，`adb shell run-as net.ankio.ledger sqlite3 databases/ledger.db "select * from kb_backfill"` 应有 1 行；再次启动仍是 1 行，`merchant_profiles` 行数不翻倍。
- 注意：`run-as` 只对 debuggable 包有效；release 包改用应用内诊断导出核对。

### C2 用户档案不被自动学习覆盖

- 检查：手动把某商户分类改为「交通」→ 再自动记一笔该商户 → 期望仍是「交通」，`source=user`。

### C3 兜底分类不入库

- 检查：自动入账分类为「其他支出」→ `merchant_profiles` 中无该记录。

### C4 提示词体积

- `RECENT_LIMIT=20` 意味着提示词最多 40 条档案（收 / 支各 20）。检查：抓一次识别请求，确认档案段体积未失控；超预算就回收 limit。

### C5 单笔历史即采纳的风险

- `HISTORY_MIN_SAMPLES=1`：商户只有 1 笔历史就会压过 AI。检查：连续 3 天各记一笔同商户，人工改其中 1 笔的分类，观察第 4 天是否仍按旧分类。误判率高就回到 2，或改成「占比 + 最近性」双条件。

### C6 知识库实际命中率（对应 #79）

- 检查：一周内识别日志里 `source` 分布（history / ai / local / fallback）对比改动前的比例，确认商户知识库真的被触发。

## D. 不要做

- 双进程互拉 / 高频 JobScheduler / 1px Activity：force-stop 下全部无效，耗电且可能被 MIUI 判为异常应用。
- 任何「AI 自动点开关」方案：不改变权限模型，AI 只能改善「何时提示、怎么提示」。
- 在 `classifyOnly()` 隔离完成前开启 `allowsAutomaticCategory`（`OcrClient.merge()` 目前仍允许模型改写金额等财务字段）。

## E. `PermissionTrimTest` 与前台保活的冲突（已于 2026-12-09 拍板走路线 A 并执行）

`PermissionTrimTest` 与 `MerchantIconTest` 都在 CI 的仪器测试白名单里（`.github/workflows/android.yml:106`），其余 22 个在模拟器全量跑里失败的类不在白名单内——所以本机全量 `connectedDebugAndroidTest` 的 62 个失败不属于 CI 门禁，修复只需盯白名单内的类。`PermissionTrimTest.recognitionNeedsNoForegroundServiceOrOverlayPermission` 在模拟器复跑仍红（`AssertionError: No separate foreground service is needed`，`PermissionTrimTest.kt:64`）。PR5 引入 `CaptureKeepAliveService`（`FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` + 常驻通知 4702），与断言「识别不需要前台服务、不发通知」直接冲突；本节同时与 A 表「Home 退出 / 关屏待机 → 前台服务可保」的产品结论冲突。这是产品取舍，测试断言没有改。

**状态（2026-12-09 01:18 拍板）：选路线 A。** 主人原话「用A方案」。落地内容见 E.4、实测见 E.5；路线 B 保留为未来选项，未授权、未执行（见 E.6）。

### 路线 A：保留前台保活，改断言 + 写清权限承诺

- 改动：`PermissionTrimTest` 改为断言「只申请 FGS + SPECIAL_USE，不申请 `SYSTEM_ALERT_WINDOW`、不新增悬浮窗权限」；把通知断言收窄为「除常驻的保活通知外无其他通知」；在设置页/隐私说明里明确「开启页面识别时会有一个常驻通知，用来在离开应用后继续识别」。
- 收益：保留真机验证过的保活效果（Home 退出 90s/120s 后仍连接），不动已上线行为。
- 成本：用户可见一条常驻通知；`PermissionTrimTest` 的原始意图（最小权限）被削弱，需要补充文档让「新增权限」有据可依。
- 风险：后续再有人加权限，没有断言兜底。

### 路线 B：保留断言，保活不用前台服务实现

- 改动：删除 `CaptureKeepAliveService`、manifest 里两条 FGS 权限与 service 声明、`CaptureRuntime.kt:64/:138` 与 `ScreenCaptureService.kt:355` 的调用；只靠无障碍绑定存活。
- 收益：权限面最小，断言原样通过，无常驻通知。
- 成本 / 风险：离开应用后进程被回收的概率显著上升（无障碍绑定本身不阻止低内存回收），识别会静默失效；需要在 B1/B2 的通知自检里补「连接还在但不采样」的检测，工作量比 A 大。
- 不建议在未做真机长稳测试前直接选 B。

### E.3 合并基线与 rebase 验证（2026-12-09 记录，rebase 已在本分支执行完毕）

- d2（`task/2`）的改动基线是 `cb14a2c release: 0.5.114-xeu-V1.0.8`，不是 master 的 `22e1ea6`；两者属不同谱系（`cb0545c` 不是 `cb14a2c` 的祖先）。
- 但两条谱系的文件树一致：`git diff --stat cb0545c cb14a2c` 输出为空，差异只在提交历史，不在内容。
- `0f8e2ff fix(ui): 分类一级排序、管理页按钮外观、面板横杠自由拖动` 已在 `cb14a2c` 内（`git merge-base --is-ancestor 0f8e2ff cb14a2c` 为真），不是 master 独有改动。
- rebase 前 `git diff --stat origin/master HEAD` 只有 `MerchantNames.kt` 与本文件两个条目；rebase 后多出 `PaymentSettingsUiTest.kt`，共三个（见下条实测），与 `22e1ea6` 没有文件级冲突面。
- 需要重放的是两条提交，不是一条：`git log --cherry-pick --right-only --oneline 22e1ea6...HEAD` → `a2975e3 docs: 记录合并基线…`、`3d96458 fix(merchant): 商户 key 不再削门店后缀…`。
- 已执行（本分支 `task/2`，未 push / 未开 PR / 未合并）：
  1. `git rebase 22e1ea6`：提示「跳过了先前已应用的提交 f18fd28」（商户修复已等价存在），无冲突，重放后 HEAD 链为 `4c2aad9` → `f1e791a` → `f6fa73f`；`git merge-base --is-ancestor 22e1ea6 HEAD` 为真，`git diff --stat origin/master HEAD` 只剩 `PaymentSettingsUiTest.kt`(2)、`MerchantNames.kt`(17)、本文件(58)。
  2. `MerchantIconTest`：模拟器 `atd35`（`ANDROID_SERIAL=emulator-5554`）全通过（当时记为 21 条；2026-12-09 复核当前源码为 20 个 `@Test`，XML 亦为 `tests="20"`，见 E.5）。
  3. CI 白名单全量（`.github/workflows/android.yml:106`，45 类）：`Starting 277 tests`，结果 277 条 / 失败 1 / 跳过 3 / 通过 273。唯一失败是 `PermissionTrimTest.recognitionNeedsNoForegroundServiceOrOverlayPermission`（`AssertionError: No separate foreground service is needed`），即路线未定前的预期红；其余 44 类无新增失败（`PaymentSettingsUiTest` 不在白名单，单独跑的结果见 F 节）。类数以 `grep -o "class=net\.ankio\.ledger\.[^']*" .github/workflows/android.yml | sed 's/class=//' | tr ',' '\n' | sed '/^$/d' | wc -l` 现算为 45，45 个类在 `app/src/androidTest` 均有对应源文件。
- 结论：rebase 后基线无回归面，当时唯一红点就是 A / B 待拍板的 `PermissionTrimTest`。该红点已于 2026-12-09 按路线 A 修复，白名单 45 类现为 0 failed（见 E.5）。

### E.4 路线 A 的执行清单（2026-12-09 已执行）

- `PermissionTrimTest`：`requested` 断言改为允许 `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_SPECIAL_USE`，仍禁止 `SYSTEM_ALERT_WINDOW` 与其他新增危险权限；通知断言收窄为「除 id=4702 的常驻保活通知外没有其他通知」，并保留 `activeNotifications` 数量校验。
- 文案与披露：在设置页（`app/src/main/assets/web/permission.js` 的 `summary()`）加一句「页面识别开启期间会保留一条常驻通知，关闭页面识别后自动消失。」；第三方组件 / 权限披露页本轮未改（FGS 条目已在 `ThirdPartyNoticesTest` 的许可清单口径内，文案措辞仍待主人定）。
- 注意：设置页入口基线已在 F 节订正（`vision-ai-entry` / `merchant-profiles-entry`）。

### E.5 路线 A 的执行结果（2026-12-09 实测）

- 代码：`PermissionTrimTest.kt:41-43` 在 API 33+ 先 `pm grant POST_NOTIFICATIONS`（否则 Android 13+ 的 FGS 通知不进通知栏，4702 断言必假红）；`PermissionTrimTest.kt:66-75` 改为 FGS 正断言 + 「只允许 4702 残留」；`PermissionTrimTest.kt:79` 要求汇总含「通知」，仍禁「胶囊」「屏幕提示」。`permission.js` 的 `summary()` 新增常驻通知披露。
- `assembleDebug`：`BUILD SUCCESSFUL in 19s`（`63 actionable tasks: 60 executed, 3 up-to-date`）。
- `PermissionTrimTest` 单类（`emulator-5554`，API 35 / atd35 / arm64-v8a）：`tests="1" failures="0"`，`BUILD SUCCESSFUL in 19s`。
- CI 白名单 45 类同参数（`.github/workflows/android.yml:106`，仅 ABI 用 `arm64-v8a` 以匹配本机模拟器，CI 为 `x86_64` / API 30）：`Starting 277 tests on atd35(AVD) - 15`，XML 汇总 `tests="277" failures="0" errors="0" skipped="3"`，即 274 passed / 3 skipped / 0 failed，`BUILD SUCCESSFUL in 3m 21s`。
- `MerchantIconTest`：本次 XML 为 `tests="20" failures="0"`。当前源码 `grep -c "@Test" app/src/androidTest/java/net/ankio/ledger/MerchantIconTest.kt` 实测 20，交接单与 E.3 第 2 条写的「21 条」是旧口径，以 20 为准。
- 顺带修掉的白名单内过期断言（与本轮权限改动无关，属新基线）：`f7a5dff fix(ui): 我的页入口整屏打开、助手按钮入标题栏、统计工具栏单行适配`（2026-12-08 22:40:56）把 `app/src/main/assets/web/statistics.js:99-107` 的 `label()` 与工具栏 `#stats-month` 改成短标签，但未同步三条测试，导致 `StatisticsPeriodUiTest` / `ReferenceV2UiTest` / `LedgerInteractionTest` 共 3 条 `WebView condition timed out (false)`。`git merge-base --is-ancestor f7a5dff ff2d997` 为假、`57f0470` 父提交为 `f7a5dff ff2d997`，可确认是 task/3 合入的新基线而非本次改动引入。处理：只把断言期望改成已上线的短标签（`03-01–03-31`、`2017年7月`、`2009年2月`，分隔符仍是 U+2013），未动 `app.css` / `app.js` 布局。
- 未覆盖：真机行为（主人手机不装 debug 包）、OEM 后台回收、CI 本身未跑（CI 环境为 API 30 / x86_64，本轮只在 API 35 / arm64-v8a 的 atd35 上验证）。

### E.6 路线 B 的对照实验方案（未来选项，未授权、未执行）

前提：现有真机保活数据（90s / 120s 仍连接）全部是在 FGS 存在时测的，从未单独验证「只靠无障碍绑定能否扛住 Home 退出 + 关屏待机」。没有这组数据就选 B，等于用一个未验证的假设替换已上线能力。

- 变量：只保留一个差异——是否启动 `CaptureKeepAliveService`，其余（无障碍开关、电池豁免、自启动、加锁）保持一致。
- 观测：Home 退出后 1 / 5 / 30 分钟、关屏待机 5 / 30 分钟检查 `dumpsys activity services net.ankio.ledger`（进程是否还在）、`dumpsys accessibility`（连接是否还在）、以及识别日志是否有新采样；进程消失后不手动重开，直到复现一次。
- 装置约束：模拟器无法复现 OEM 后台回收，必须真机；主人手机不能装 debug 包（签名冲突 + 卸载会丢账本）。可行路径只有两条，都要主人同意：用 CI 签名出的正式包走正常升级（回退需再发一版），或给 debug 变体加 `applicationIdSuffix ".dev"` 做侧载（独立包名与数据目录，不动现有账本，但仍是额外安装一个调试包）。
- 结论口径：若 5 分钟内进程即被回收，B 不成立，直接选 A；若能扛过 30 分钟关屏，再补一轮 8 小时长稳。

## F. CI 白名单外、但属于真实内容回归的失败（2026-12-09）

本机全量 `:app:connectedDebugAndroidTest`（AVD `atd35`）619 条里 62 条失败，绝大多数是夹具缺失（缺微信 / 支付宝测试 Activity、缺 `vision-ai-input.jpg` / `share-input.jpg` 图片）。其中一条不是环境问题：

- 归属订正：这条 `ComparisonFailure` 出自 `PaymentSettingsUiTest.settingsShowTwoIndependentAppsAndOnlyThreePreferenceRows`（`app/src/androidTest/java/net/ankio/ledger/PaymentSettingsUiTest.kt:27`），不是 `ThirdPartyNoticesTest`。早先记录按类名归错，以本条为准。`ThirdPartyNoticesTest` 断言的是 `assets/licenses/inventory.json` 的许可清单与原文哈希，和设置页入口列表无关。
- 失败内容：该断言逐项锁定设置页 `.account-preferences` 的入口顺序，期望 `bill-report-entry,category-management-entry,backup,privacy-banner`，实际多了 PR5 新增的 `vision-ai-entry`、`merchant-profiles-entry`（`expected:<...ry-management-entry,[]backup,privacy-banne...> but was:<...ry-management-entry,[vision-ai-entry,merchant-profiles-entr...`）。
- 处理：设置页 `app/src/main/assets/web/index.html` 的入口顺序是已上线的产品形态，测试是过期基线，已把期望更新为实际顺序 `bill-report-entry,category-management-entry,vision-ai-entry,merchant-profiles-entry,backup,privacy-banner`；断言的「逐项锁定、防止遗漏入口」意图未变，没有放宽成数量校验。
- 该类不在 CI 仪器测试白名单（`.github/workflows/android.yml:106`）内，所以没被门禁拦住。

白名单外另有两条稳定红，均已定位到「夹具 / 构建输入」而非产品回归，未在本轮修改：

- `PaymentSettingsUiTest.paymentDefaultCategoriesCanBeSetAndClearedIndependently`（`PaymentSettingsUiTest.kt:52`，`expected:<居住> but was:<null>`，单独重跑必现，不是 flake）。根因：夹具用的 `居住` 已不是现行支出分类。`app/src/main/java/net/ankio/ledger/data/CategoryCatalog.kt:18` 起的支出树一级只有 `餐饮/购物/交通/住宿/日常/人情/娱乐/旅行/医疗/会员·通讯/其他支出`；`居住` 只在 `CategoryCatalog.kt:125` 作为旧值迁移别名存在（`"居住" to "住宿"`）。而 `app/src/main/assets/web/app.js:207` 的下拉只渲染现行分类，`select.value='居住'` 匹配不到任何 `<option>` 会被浏览器回落成空串，`onchange` 于是写入空值 → 读回 null。修法是夹具改成 `住宿`（断言意图「两个应用的默认分类可独立设置与清除」不变），属一行改动；本轮按「只做已授权的两项」停在文档记录，等指令再动。
- `ThirdPartyNoticesTest.originalRuntimeNoticesArePackagedWithoutAlteration`（`ThirdPartyNoticesTest.kt:29`，`assertTrue(coordinates.any { it.startsWith("org.jetbrains.kotlin:kotlin-stdlib:") })`）。根因：本机构建走 `paddle-v6-tiny` 变体，`scripts/prepare-ledger-v6-assets.py` 会把 `licenses/inventory.json` 重写成新版清单（28 条，含 `PaddlePaddle:PaddleOCR:V6-Tiny`、`com.microsoft.onnxruntime`、`org.opencv`，**不含** `kotlin-stdlib`），而仓库里提交的 `app/src/main/assets/licenses/inventory.json` 是 22 条的 mlkit 版清单（含 `kotlin-stdlib:2.1.20`）。断言在 `BuildConfig.LOCAL_OCR_ENGINE == "paddle-v6-tiny"` 分支里仍无条件要求 `kotlin-stdlib`，与变体生成规则冲突。是否把该断言收窄到「按变体校验对应条目」需要先确认许可清单生成器是否真的要剔除 kotlin-stdlib，未擅自改。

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

## E. `PermissionTrimTest` 与前台保活的冲突（待主人拍板，2026-12-08）

`PermissionTrimTest` 与 `MerchantIconTest` 都在 CI 的仪器测试白名单里（`.github/workflows/android.yml:106`），其余 22 个在模拟器全量跑里失败的类不在白名单内——所以本机全量 `connectedDebugAndroidTest` 的 62 个失败不属于 CI 门禁，修复只需盯白名单内的类。`PermissionTrimTest.recognitionNeedsNoForegroundServiceOrOverlayPermission` 在模拟器复跑仍红（`AssertionError: No separate foreground service is needed`，`PermissionTrimTest.kt:64`）。PR5 引入 `CaptureKeepAliveService`（`FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` + 常驻通知 4702），与断言「识别不需要前台服务、不发通知」直接冲突；本节同时与 A 表「Home 退出 / 关屏待机 → 前台服务可保」的产品结论冲突。这是产品取舍，测试断言没有改。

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

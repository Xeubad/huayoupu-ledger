## 2026-12-09 · 整理未提交改动并提交
- **做了什么**：按主人「帮我看看并整理提交」核查本 checkout。tracked 树没有任何改动（`git diff --stat`、`git diff --cached --stat` 皆为空），未提交项只有两个未跟踪路径：`app/src/main/java/net/ankio/ledger/ui/MintSwitch.kt` 和 `tasks/`。分两次提交：`MintSwitch.kt` 单独入库，`tasks/work-log.md` 作为文档入库。未 push、未开 PR。
- **验证证据**：`./gradlew :app:assembleDebug --offline` → `BUILD SUCCESSFUL in 17s`，其中 `compileDebugKotlin` 实际执行（未命中缓存），唯一警告是既有的 `ScreenCaptureService.kt:139` `Bitmap.recycle()` 弃用；提交后 `git show --name-only` 逐个确认文件清单。
- **学到什么**：`MintSwitch.kt` 全仓 `grep -rn "MintSwitch"` 只命中自身声明（`MintSwitch.kt:17`），没有任何调用点，是写好但未接入的组件；`tasks/` 与 `MintSwitch.kt` 都没被 `.gitignore` 覆盖（`git check-ignore -v` 无输出），所以会长期挂在 `git status` 里。
- **下次注意**：`origin` 已配置为 `https://github.com/Xeubad/huayoupu-ledger`，不同分支还有 `zx` 本地路径；推送、开 PR 仍需主人逐步单独批准。

## 2026-12-09 · 落地 `task/3` → `fix/owner-ui-panels-categories`
- **做了什么**：按 Codeg 落地指令把 `task/3` 合入 base。① worktree 无未提交改动，`git merge fix/owner-ui-panels-categories` 返回「已经是最新的」（base `f7a5dff` 已是 `c35edc9` 的祖先，无冲突）。② base 检出区 `git merge --squash task/3` + 单次提交 `982a7a4 fix(capture): 走路线 A 保留前台保活并修复白名单仪器测试`，18 文件 +400/−30。
- **验证证据**：base `HEAD=982a7a4`、`task/3=c35edc9`，`git diff HEAD task/3` 为空（树完全一致）；落点抽查 `PermissionTrimTest.kt:41/43/68/71/75`、`permission.js:24` 的常驻通知文案、`docs/2026-12-08-accessibility-and-kb-followups.md`（158 行）均已在 base。base 仍停在 `fix/owner-ui-panels-categories`，未 push / 未切分支；未跟踪的 `MintSwitch.kt`、`tasks/` 未动。
- **学到什么**：`merge --squash` 在 base 是祖先时会输出「Fast-forward / 挤压提交 -- 未更新 HEAD」，这是正常路径，不是失败；确认落地用 `git diff HEAD task/3` 为空比看文件清单更可靠。
- **下次注意**：worktree 与 `task/3` 分支由 Codeg 自行回收，不要手动删除。

## 2026-12-09 · 交接 #163/#212（worktree `task/3`，A 方案）
- **做了什么**：按主人 01:18「用A方案」落地前台保活路线 A，并清掉 CI 白名单内的红。① `PermissionTrimTest` 改为允许 `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_SPECIAL_USE`（仍禁 `SYSTEM_ALERT_WINDOW`），通知断言收窄为「除 id=4702 常驻保活通知外无其他通知」，summary 要求含「通知」、仍禁「胶囊」「屏幕提示」；API 33+ 先 `pm grant POST_NOTIFICATIONS`（否则 FGS 通知不进通知栏，断言必假红）。② `permission.js` 的 `summary()` 加「页面识别开启期间会保留一条常驻通知，关闭页面识别后自动消失。」③ 顺带同步 `f7a5dff` 短标签改动后过期的三条统计断言（`#stats-month` 改短格式，分隔符 U+2013），未动布局。④ 文档 `2026-12-08-accessibility-and-kb-followups.md` 记录 A 已拍板/执行（E.4/E.5），B 降为未来选项（E.6），并订正 `MerchantIconTest` 口径为 20 条。
- **改了哪些文件**：`app/src/androidTest/java/net/ankio/ledger/PermissionTrimTest.kt`、`StatisticsPeriodUiTest.kt`、`ReferenceV2UiTest.kt`、`LedgerInteractionTest.kt`、`app/src/main/assets/web/permission.js`、`docs/2026-12-08-accessibility-and-kb-followups.md`（6 个，45+/22-）。
- **验证证据**：`assembleDebug` → `BUILD SUCCESSFUL in 19s`；`PermissionTrimTest` 单类 → `tests="1" failures="0"`；三类统计 → `Starting 20 tests`、`tests="20" failures="0"`、`BUILD SUCCESSFUL in 1m 4s`；CI 白名单 45 类同参数（仅 ABI 改 `arm64-v8a` 匹配本机 atd35）→ `Starting 277 tests on atd35(AVD) - 15`、`<testsuites tests="277" failures="0" errors="0" skipped="3">`（274 passed / 3 skipped / 0 failed）、`BUILD SUCCESSFUL in 3m 21s`。
- **未验证**：真机行为（主人手机不装 debug 包）、OEM 后台回收、CI 本身未跑（CI 是 API 30 / x86_64，本机 API 35 / arm64-v8a）。
- **学到什么**：① Android 13+ 的 FGS 通知在 `POST_NOTIFICATIONS` 默认拒绝时根本不进 `activeNotifications`，仪器测试里必须显式 `pm grant`；且 `pm revoke` 会杀 instrumentation 进程，不能放 `finally`。② CI 脚本里的 `--stack` 是 Gradle 9 的非法参数，照抄会 `BUILD FAILED in 1s`。③ 交接单里「MerchantIconTest 21 条」是旧口径，以 `grep -c "@Test"` 与 XML `tests="20"` 为准。
- **下次注意**：本分支只提交到 `task/3`，不 push / 不开 PR / 不 merge / 不动 master；白名单外两条稳定红（`PaymentSettingsUiTest.kt:52` 的「居住」、`ThirdPartyNoticesTest.kt:29` 的锁文件生成器）仍在范围外，未动。

## 2026-12-08 · 交接 #153（worktree `task/1`）
- **做了什么**：只做交接划定的第 1/5/6 项，另三项（分类点击便捷性、分类管理排序 UI、商户知识库持久化）未触碰。① 「我的」六个功能页改成一次铺满整屏：`showSheet(...,{panel:true,full:true})` → `setPanelChrome` 打上 `sheet-full`，CSS `#sheet.panel-mode.sheet-full{height:100dvh;border-radius:0}` + 隐藏横杠，`toggleSheetExpanded`/`bindSheetHandle` 在 `sheet-full` 时直接返回，没有拖回半屏的路径；关闭动画、返回键、背景点击行为保持原样。② 账本助手按钮从 header 外挪进 `header` 内（屏幕右上角、与「统计分析」标题同一行），`.v21-header .assistant-entry{margin:0;flex:0 0 auto}`。③ 统计页周期/日期区间/报销筛选包进 `.stats-toolbar` 单行容器：`flex-wrap:nowrap` + 周期段与报销段 `flex:0 0 auto` + 日期区 `flex:1 1 auto;min-width:0`，所有尺寸用 `clamp()` 随 vw 流体；≤412px 只留报销状态词并把周期按钮留白收到 3.5px，≤340px 隐藏两个纯装饰下箭头；最后兜底才是日期文字 `ellipsis`。配套 `statistics.js` 加短标签（`label(window,true)`）与「需报销 / 不需报销」短状态词。
- **改了哪些文件**：`app/src/main/assets/web/app.js`、`app/src/main/assets/web/app.css`、`app/src/main/assets/web/index.html`、`app/src/main/assets/web/statistics.css`、`app/src/main/assets/web/statistics.js`、`app/src/main/assets/web/assistant.css`、`app/src/main/assets/web/bill-report.js`（7 个，80+/33-）。
- **验证证据**：`node --check` 三个脚本 → `STATS_OK` / `APP_OK` / `REPORT_OK`；`/tmp/hp-measure/m2.js` 跑 320/360/412/480 × 周/月/年/自定义 × 大字号开关共 32 例，全部 `trunc=false`、`same=true`、`tbOv=0`、`docOv=0`、`sumH=48`、报销下拉 `optsVis/inX/inY=true`，大字号两行与普通行数值完全一致；`/tmp/hp-measure/shot.js` 对四档最坏情况（`12-08–12-14` + `需报销` + 隐藏前缀）截图目视确认单行无溢出。
- **未验证**：无 adb 设备，Android WebView 真机未跑；Chromium 1255 与 WebView 的字体度量可能有细微差异，但四档日期按钮内容盒余量 11.8–39px，足以吸收。
- **学到什么**：① 413–479 这类落在断点之间的宽度不能用 `@media` 主体适配，必须全链路 `clamp()`，断点只用来「再让出装饰元素」。② `#stats-range span` 不是 flex-grow，`clientWidth == scrollWidth` 恒等于文本自然宽度，「0 余量」不等于临界，真实余量在按钮内容盒里。③ `flex:0 1 auto` 的周期按钮会让文字溢出而不是省略，必须 `flex:0 0 auto` + 自身 clamp 收窄。④ 不能用 `overflow-x:auto`，会裁掉 `position:absolute` 的报销下拉。
- **落地**：`task/1`（7c251c4）已 squash 落地到 `fix/owner-ui-panels-categories`，提交 `f7a5dff fix(ui): 我的页入口整屏打开、助手按钮入标题栏、统计工具栏单行适配`，只有 7 个 web 资产文件变化；base 检出区仍停在该分支，未推送、未切分支，`MintSwitch.kt` 与 `tasks/` 保持原样未跟踪。
- **下次注意**：窄屏省宽度优先砍留白与纯装饰图标，不要先砍字号；本分支只提交到 `task/1`，不 merge/rebase/push `master`。~~本仓库无远端也不得推送~~（2026-12-09 复核：此句过时，`origin` 已配置，推送需主人单独批准）。

## 2026-12-08
- **做了什么**：按 [#51] 修了三处界面缺陷并跑通构建。① 分类管理里自定义一级分类不能上下移动——根因在 `LedgerWebBridge.categoryTree` 只下发内置一级，原生 `LedgerStore.moveCategory` / `topLevelCategoryNames` 本来就支持自定义一级；改为先内置一级、再并入 `custom_categories` 里 `parent == null` 的项，统一按 `categoryOrder(direction)` 输出。② 「新建分类 / 显示封存 / 批量 / 重置」不像按钮——改成实心主色 + 12px 圆角 + 48px 触控高，`aria-pressed` 另有选中态。③ 我的六个面板横杠不能自由拖动、点击出现长方形——横杠改为 pointer 自由上下拖、松手停在当前位置、≥92% 视口才吸附满高；命中区 `padding:12px 10px` + `background-clip:content-box` 放大到 50×28（视觉仍 30×4），`pointerdown` 里 `preventDefault()` + `-webkit-tap-highlight-color:transparent` 消掉焦点框与触摸高亮；键盘 Enter/Space 仍走双档。
- **改了哪些文件**：`app/src/main/java/net/ankio/ledger/ui/LedgerWebBridge.kt`、`app/src/main/assets/web/app.js`、`app/src/main/assets/web/app.css`、`docs/huayoupu-ledger-refactor.md`、`docs/category-management.md`。
- **验证证据**：`./gradlew :app:testDebugUnitTest :app:assembleDebug --console=plain` → `BUILD SUCCESSFUL`，单测 71 用例 0 失败；APK 内 `assets/web/app.css`、`app.js` 与源码 SHA-256 一致（打包没漏）。浏览器校验：`check-ledger-search.cjs` 三视口 PASS、`check-layout.cjs` 无裁切、`check-ledger-optimization.cjs` 两种动效模式 PASS；另用 `/tmp/check-sheet-buttons.cjs`（临时脚本，不入库）断言了按钮外观、自定义一级换位调用、横杠拖动/吸附/无焦点框/键盘回落。
- **未验证**：无 adb 设备，真机与模拟器的视觉回归没做；原生「数据与隐私」页横杠仍只有外观、拖拽未接（`docs/huayoupu-ledger-refactor.md` 已记为已知缺口）。
- **学到什么**：`scripts/check-fluid-panels.cjs` 是上游发布前的遗留脚本，已与当前 UI 代际不匹配——用 `git archive HEAD` 抽出原始资产 + `FLUID_WEB_ROOT` 复跑同样在 `#account-kind` 处失败，证明不是本次改动引入的回归。判回归前先跑 pristine 基线，不要先改被测脚本。
- **下次注意**：`.tools/` 是 gitignore 的生成缓存，`Cannot add extension with name 'kotlin'` 这类报错先跑 `python3 scripts/prepare-ledger-build.py --offline`；Gradle 输出带管道时退出码取自 `tail`，必须看 `BUILD SUCCESSFUL/FAILED` 行。未提交：等主人批准后再 commit/push。

## 2026-12-03
- **做了什么**：确认会话已建立，检查了全局经验与项目工作日志状态。
- **改了哪些文件**：新增 `tasks/work-log.md`。
- **学到什么**：当前没有用户具体任务或代码变更。
- **下次注意**：收到明确目标后，先读取项目进度与相关规则，再按最小范围推进并验证。

# 工作日志

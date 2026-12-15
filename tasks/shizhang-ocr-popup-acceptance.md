# 拾账｜支付宝商户纠错与自动记账弹窗验收记录

2026-12-14 · [已批准设计](../docs/superpowers/specs/2026-12-14-shizhang-ocr-popup-design.md) · [实施计划](../docs/superpowers/plans/2026-12-14-shizhang-ocr-popup.md)

**离线检查通过，Android 运行时待验，非发布。** 本轮未接实机或模拟器，未使用真实账本或真实付款。AndroidTest 仅编译打包，不能据此认定浮窗、SQLite 事务或隔离行为已在设备上通过。

## 落地范围与独立复核修复

1. **识别与统计**：[六组合成回归](../core/src/test/kotlin/net/ankio/ledger/core/LocalOcrBillParserTest.kt)覆盖店名、明确收款方、无店名各有/无近邻「支付宝扣款」。四组保留「合成早餐铺」，两组显示「支付宝支出」但商户不可信；均为 1000 分、`EXPENSE`、`reliable=true`。补查 OCR 拆块和[模型干扰](../app/src/test/java/net/ankio/ledger/ocr/VisionAiClientTest.kt)，占位不作为学习或排行商户，不能过滤账单总额。
2. **疑重与学习**：[LedgerStore](../app/src/main/java/net/ankio/ledger/data/LedgerStore.kt) 对缺可信商户的弱疑重只留核对依据，不据此补图、补单号或合并。修正把退款净额当原付款金额导致的误拦，**该修复仅有桩回放**。分类更新与商户学习纳入同一事务，失败回滚仍需数据库验收。
3. **结果卡**：[ResultPopupConfig](../app/src/main/java/net/ankio/ledger/capture/ResultPopupConfig.kt) 与 [ResultCardView](../app/src/main/java/net/ankio/ledger/capture/ResultCardView.kt) 支持 A 临时展开胶囊、B 默认灵动卡片、C 完整信息卡。每套独立保存大小、宽度、字号、圆角、停留时间，共 15 项。修复短屏滚动、失败提示遮挡及选择器确认区可达性。
4. **两入口**：「我的 → 个性化 → 自动记账弹窗」用[编辑草稿](../app/src/main/java/net/ankio/ledger/ui/PopupEditor.kt)，「Debug · 启动弹窗」用已保存配置。共用原生渲染，[试播](../app/src/main/java/net/ankio/ledger/ui/PopupPreview.kt)限当前 Activity 内合成数据；保存失败保留草稿，取消不写。源码边界检查不替代运行时零副作用验证。

## 最终离线证据

| 项目 | 结果与口径 |
| --- | --- |
| JDK 21，Gradle 离线 | `:core:test` 136 项前轮实跑、末轮复用；`:app:testDebugUnitTest` 121 项通过。两份 JUnit 报告共 257 项，失败、错误、跳过均 0。 |
| Debug 构建 | `:app:assembleDebug`、`:app:assembleDebugAndroidTest` 通过；`:app:lintDebug` 0 错误、110 警告；`git diff --check` 通过。 |
| Web / Python | 本轮汇报 12 套 Web、19 项 Python 通过。末次重验[弹窗入口](../scripts/check-popup-entry.cjs)，含[源码隔离边界](../scripts/check-popup-isolation.cjs)，拦截 14 个变异，不另计为 14 套测试。 |

本次文档收尾复核了本地 JUnit、lint、构建元数据、APK 哈希及源码路径，未重跑构建或测试。以下为 **Debug / AndroidTest**，不是 `.deviceqa`，也不是 Release。路径相对仓库根。

| APK | applicationId | SHA-256 |
| --- | --- | --- |
| `app/build/outputs/apk/debug/app-debug.apk` | `asia.xeu.shizhang` | `c1e2bcff61ce5c9d39575c2dfb4c6c6b304d15a5b044ebe3d1396c7898c3180e` |
| `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` | `asia.xeu.shizhang.test` | `c170e6ec5931fbc8f8aea0760be28c9981b8a2cee17058afeb6ac29813843400` |

## 待独立授权：仅单一空白模拟器、合成数据

- [ ] 核对包名与测试目标，运行 [PopupEditorTest](../app/src/androidTest/java/net/ankio/ledger/PopupEditorTest.kt) 和 [PopupResultTest](../app/src/androidTest/java/net/ankio/ledger/PopupResultTest.kt)。验重启恢复 15 项、单项越界、只重置当前、取消和保存失败；短屏大字时错误及确认按钮可见可点。
- [ ] 对比已存 B 与草稿 A；试播期间付款、权限请求、系统浮窗、采集、联网、账单读写及学习调用均为 0。另验正式卡触摸暂停、面板关闭恢复、来源限制、旧回调失效、系统通知和失败胶囊不变。
- [ ] 合成库验证弱疑重不合并、退款按原额匹配、分类学习失败同事务回滚。两笔不同无店名交易入账后明细 +2、支出 +2000 分，假档案及假排行 +0，历史账单与旧档案不变。

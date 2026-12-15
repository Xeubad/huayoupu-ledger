# 拾账｜2026-12-14 分批验收记录

[实施计划](../docs/superpowers/plans/2026-12-14-shizhang.md) · [批准设计](../docs/superpowers/specs/2026-12-14-shizhang-design.md)

**结论：离线构建与下列自动化检查通过；未完成运行时验收，不是 2.0 发布。** 版本仍为 `0.5.114-xeu-V1.0.8`（`5114108`），正式 APK 未签名。以下汇总最终核验 #60、离线回归 #44 和现树静态核对，本记录未重跑构建或测试。

## 1–10 批次

| 批次 | 落地及已验收证据 | 剩余验证 / 边界 |
| --- | --- | --- |
| 1 身份与品牌 | 拾账 / ShiZhang；正式 `asia.xeu.shizhang`，内部 namespace `net.ankio.ledger` 不变。#60 核对 QA `asia.xeu.shizhang.deviceqa` 及其 `.test` 指向 QA，QA 无 `INTERNET`、`REQUEST_INSTALL_PACKAGES`。 | 旧包仅迁移过渡；明暗主题、系统栏、通知与浮窗仍需运行时目检。 |
| 2 手记 | 中心「＋记账」直达，按需唤键、保存防连点、支出独立导图。#44 覆盖分类、导航与布局。 | 小屏 IME、分层返回、保稿和保存无遮挡待验。 |
| 3 截图 A | [导入器](../app/src/main/java/net/ankio/ledger/capture/ImageImporter.kt) 区分 `image` / `share`，共用强制待核，预览确认才入账；保留分享保护、疑重提示及二次确认。 | 合成图核对取消、坏图、重复回调、分享返回与原草稿；确认前 0 笔、首次 +1、重试 +0。 |
| 4 统计与助手 | #44 [统计回归](../scripts/check-shizhang-statistics.cjs)通过。实际复用 `statisticsRange` + revision 做本地汇总，不新增计划中的 `statisticsSummary`，避免两套计算。全局 revision 变化即保守判过期。 | WebView 核对跨期、报销筛选、下钻合计、版本变化后重算。 |
| 5 动效 | 页面、面板、键盘与浮窗联动，含打断和减动效；Web 回归不等同帧性能。 | 同刷新率测超帧比例、触摸至首帧 P95，复核焦点和遮挡。 |
| 6 迁移 | 空库旧 ZIP 预览缺项、确认导入与对账；[迁移专项](../app/src/test/java/net/ankio/ledger/data/LegacyMigrationTest.kt) 9 项通过，含 UUID 去重/冲突、疑重待核保留、引用和逐笔对账。 | 旧签名可用性、旧版扩展备份及端到端恢复未证；仅在签名和升级条件验证后考虑过渡包，否则走旧 ZIP。合成库验失败回滚，不承诺无损。 |
| 7 助手 | #44 [助手回归](../scripts/check-assistant-statistics.cjs)通过。`assistantAsk` 首参虽仍名 `sessionId`，实际为[发送预览确认 JSON](../app/src/main/assets/web/assistant.js)，不再是裸会话 ID；拒绝无预览的请求。普通问答数字取可信本地结果，保留取消和迟到保护。 | 模拟出站复核拒绝零发送、停止取消、切会话后迟到不覆盖。 |
| 8 授权本地识别 | 仅授权支付宝成功页，本地识别；区分排队和识别中。[计时测试](../app/src/test/java/net/ankio/ledger/capture/RecognitionTimingTest.kt)仅模拟。 | 冷/暖 × 单笔/连续四组各 ≥100 次未跑；待测分段与端到端 P50/P95、准确率、误漏记、峰值内存及撤权、零外发。 |
| 9 P1 增强 | 预算余量、商户变化、分类复核为本地建议，可查明细，不自动改账。 | 待验来源跳转；缺批次 8 性能证据，未启用 OCR 短时复用，不宣称提速。 |
| 10 收尾 | 已复核设计 §5：iOS 仅分析 Swift/WKWebView、存储/选图/助手桥与沙箱限制，区分个人团队 7 天、TestFlight 每构建 90 天及商店审核。 | 未建 iOS 工程，不承诺双端等价。 |

## 离线核验口径

- **#60 · JDK 21 / arm64-v8a / QA**：Gradle `--offline -PledgerDeviceSandbox=true -PledgerAbi=arm64-v8a`；`:core:test` 123 项复用，`:app:testDebugUnitTest` 107 项实际执行，合计 230 项通过、0 跳过。`:app:lintDebug` 0 错误、113 警告。`:app:assembleDebug`、`:app:assembleDebugAndroidTest` 通过；编译测试 APK 不代表执行 instrumentation。
- **#60 · Release**：按锁文件临时离线还原 129 个 npm 依赖，仅用 `-x :app:installReleaseWebTools` 跳过重复安装；保留 `javascript-obfuscator@5.9.0` 混淆、R8、`lintVitalRelease`，构建与身份检查通过，不等于签名通过。
- **#44 · Web / Python**：`npm run checks`、`npm run checks:ui` 及统计、助手等补跑合计 11 套 Web、19 项 Python 均通过；分类 51、退款 14，不另加到 Gradle 计数。

| #60 APK | SHA-256 |
| --- | --- |
| Debug（QA） | `847190e0bfd2880a6d7399cb692b4d8af0222bae4b1e913db4c9c6292a20240b` |
| Test（QA AndroidTest） | `6b9550dca6d55590519ba332a1af23d529c1cd8846885450e0916840e1e22202` |
| Release（未签名） | `c03870fe34fe064d15b3a2a38c6378601591ae5f4c2b202b61db3e20e067485a` |

**后续门槛**：本轮未接设备、未读真实账本，前次 U01 不计入。仅在另获独立授权后，使用单一空白模拟器、匹配 ABI 的 QA 包及合成数据，按计划各批 `qa` 入口补验；不得用既有设备结果替代。未提交、未发布。

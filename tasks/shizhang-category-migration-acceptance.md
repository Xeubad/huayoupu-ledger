# 拾账｜商户、分类与迁移阶段验收

2026-12-15 01:34 UTC+8 · [设计](../docs/superpowers/specs/2026-12-14-shizhang-category-migration-design.md) · [计划](../docs/superpowers/plans/2026-12-14-shizhang-category-migration.md)

**R11 未通过，旧版迁移仅预览，不是全量验收或发布。** [MigrationWiring.kt](../app/src/main/java/net/ankio/ledger/data/MigrationWiring.kt) 中 `MIGRATION_WRITES_ENABLED=false`，向导不提供提交，写入层返回 `BLOCKED`。云恢复改为指引用户用 WebDAV/S3 客户端将原 ZIP 保存到本机，再经「账单与备份 → 从旧版迁移」预览，不直接恢复。未接个人设备，未使用真实账本，未做真实迁移。

## 阶段结果

| 范围 | 进展与证据 |
| --- | --- |
| T1–5 商户 | 手选优先、同项学习、来源隔离、品牌与授权边界已落地；修复品牌解绑后的来源回流、旧档案无名商户处理。 |
| T6–10 分类 | 两级选择、管理排序、1A 引用同步、独立迁账与删除保护已落地；修复斜杠歧义、同名异父和方向锁。原生分类 SQLite 合成验证 **24/24**。 |
| T11–14 迁移 | 数据库 v28 升级、v10 导出、2C 预览向导、提交与启动故障恢复已接线。旧主图 **7/7**；宿主 SQLite **31/31**，其中含 7 个硬中断场景、22 次重复执行零增量，不另加计数。宿主结果不等于 Android 恢复通过。 |
| 离线阶段 | Web **21 套**、Python **19 项**通过。Gradle **326/326**（core 136、app 190；JUnit XML 失败、错误、跳过均 0）。Debug 与 AndroidTest APK 已编译，仪器用例未执行。 |

## 最终离线结果 · 2026-12-15 01:38 UTC+8

- **#57 最新源码回放**：宿主 SQLite 实库使用合成数据，缺键兼容通过，v1–9 空库全部 `COMMITTED`。退款历史 A10 + B20 与累计 30 一致，跳过历史禁止单独更新汇总。JUnit 24/24、恢复 2/2，宿主 31/31，重放 22 次零写入。测试库提交不代表产品写入已放行。
- **#51 最终 QA 构建**：JDK 21 `--offline -PledgerDeviceSandbox=true` 强制重跑，core 136 + app 190 = 326/326 全过；`:app:assembleDebug`、`:app:assembleDebugAndroidTest` 通过，`:app:lintDebug` 0 错误、105 警告，`git diff --check` 通过。`app/build/outputs/apk/debug/app-debug.apk` 包名 `asia.xeu.shizhang.deviceqa`。仪器测试仅编译，以上与阶段数字不累加。

## R11 最小验收清单（未执行）

仅限另获授权的单一空白 Android 模拟器、隔离测试包、合成数据库与本地 ZIP；不接个人设备、不访问云端。通过测试入口验证恢复引擎，不改生产开关。

- [ ] 从旧库升级到 v28，重启核对手选、品牌解绑、无名档案和分类引用；180 dp 大字下验证弹窗确认、取消、方向锁及 Debug 隔离。
- [ ] 旧 ZIP 与 v10 往返：覆盖旧主图、退款、缺键、损坏附件；空库和非空库预览、取消、禁写及云恢复指引均不改变账本。
- [ ] 在隔离测试库核对完整快照不重复叠加、部分导入未决阻断、既有账户净增量、退款原单及转账双边原子性。
- [ ] 在数据库、附件、配置、回执阶段中断并重启；核对失败恢复前态、共享附件不丢、成功重试零增量，逐账户余额、笔数、退款和附件与报告一致。恢复不明应锁写。

追加回归和最终离线构建已通过。仍须另获授权，在空白 Android 模拟器完成上述清单后单独复核 R11，不自动开启写入。

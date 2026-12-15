# 分类的新增与封存（2026-12-06）

分类体系有两类操作，落点分开：

| 操作 | 存哪里 | 影响 |
| --- | --- | --- |
| 新增 / 改名 / 换图标 / 删除 | `custom_categories` + `category_renames` + `category_icons` | 选择器可选项、识别器输出 |
| 封存 / 启用 | `category_disabled`（v21 新增） | 只影响选择器；历史账单文本不动 |

## 为什么封存要单独一张表

内置分类由 `CategoryCatalog` 在 Kotlin 里定义，不进数据库；自定义分类进 `custom_categories`。
「隐藏了哪些」这件事两边都要能表达，所以单独记「路径 → 已封存」：

- 一级：`餐饮`
- 二级：`餐饮/三餐`（一级名本身可以带斜杠，例如 `会员/通讯/话费`，因此路径必须按已知分组名拼，不能按最后一个斜杠切）

`CategoryState.lockedPaths = setOf("其他支出", "其他收益")` 是硬约束：识别不出类别时统一落到
兜底分类，封掉它就等于让识别结果无处可落，所以 store 层直接 `require` 拒绝。

## 语义

1. 封存一级 → 整组不在选择器出现（它的二级不会以「孤儿」形式留下）。
2. 封存二级 → 只隐藏那一项，同级其它项照常。
3. 历史账单里的 `category` 文本不改，列表、筛选、报表都按原文显示。
4. 重新新增一个曾被封存的同名分类时自动解除封存，避免「加了却看不到」。
5. 记账页如果记住的分类被封存了，选择器退到第一个可用一级，不会出现空面板。
6. 封存只写一行记录，删除自定义分类时 `custom_categories` 里的行被删，封存记录天然失效（不清理也无害）。

## 数据流

```
分类管理「封存」
  → native.setCategoryDisabled(direction, path, disabled)
  → LedgerStore.setCategoryDisabled → CategoryState.set
  → app.changed()（让 revision 变化，否则快照 unchanged 会把旧树发回来）
  → 下一次 snapshot 的 categoryDisabled 字段
  → app.js 的 categoryDisabled Set → categoryGroups()/customTop()/customChildren() 过滤
```

`categoryTree` 本身始终是**全量**：管理页需要看到被封存的项才能「启用」，
选择器在 JS 侧过滤。这样只维护一份树，不会出现两个接口对不上。

## 两级手动排序

管理页和记账选择器共用 `categoryGroups()`。一级按原生树的顺序混排内置和自定义分类。内置和自定义一级都提供 `childOrder`，同一父级下的内置、自定义子项按已保存的顺序混排，未列入的子项追加到末尾。

- 在管理页长按拖动，只能在同级、同一父级内换位。取消拖动会按原顺序重绘，不写库。松手且顺序有变化时，`LedgerStore.saveCategoryOrder` 校验名单与当前可用的同级项完全一致后保存。
- 开启「显示封存」可查看封存项。封存项及封存一级下的子项不参与拖动或排序提交，封存状态单独保留。重新启用后不保证回到原位。
- 重置只清除当前收支方向的一级顺序及各父级的二级顺序，另一方向和封存状态不变。
- 排序和重置不改写历史账单的分类路径。若同一方向的自定义「会员」下「通讯」与内置一级「会员/通讯」曾共用路径，仅凭该路径无法区分历史归属，排序不会拆分或迁移旧账。

## 历史验证（不含本轮排序验收）

- `:app:testDebugUnitTest` 71 用例通过（2026-12-08 实测；含 `CategoryCatalog.groups(direction, disabled)`、
  `exists()` 对带斜杠一级名的解析、兜底路径锁定）。
- 模拟器（`emulator-5554`）：封存「旅行」后重启应用，`categoryDisabled=["旅行"]` 持久化；
  选择器从 11 项变 10 项（旅行消失）；管理页「显示封存」里旅行变灰、按钮变「启用」；
  启用后立刻回到 11 项。
- 截图：`output/screens/category-manager.png`、`category-manager-stored.png`、`category-picker-hidden.png`。

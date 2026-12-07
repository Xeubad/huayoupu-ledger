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

「全量」包括**自定义一级分类**：`LedgerWebBridge` 先把内置一级和 `custom_categories`
里 `parent == null` 的项合成同一层，再按 `LedgerStore.categoryOrder(direction)`（即
`saveOrder` 落库的一级顺序）输出，未出现在顺序表里的按内置顺序、再按自定义顺序追加。
少了这一步，管理页只能看到内置一级，自定义一级没有行也就没有上移/下移按钮。
换位本身走 `LedgerStore.moveCategory` 的一级分支，它取 `topLevelCategoryNames(direction)`
（`CategoryCatalog.usable` 内置一级 + 自定义一级），所以自定义一级和内置一级一样能排序。

## 验证

- `:app:testDebugUnitTest` 71 用例通过（2026-12-08 实测；含 `CategoryCatalog.groups(direction, disabled)`、
  `exists()` 对带斜杠一级名的解析、兜底路径锁定）。
- 模拟器（`emulator-5554`）：封存「旅行」后重启应用，`categoryDisabled=["旅行"]` 持久化；
  选择器从 11 项变 10 项（旅行消失）；管理页「显示封存」里旅行变灰、按钮变「启用」；
  启用后立刻回到 11 项。
- 截图：`output/screens/category-manager.png`、`category-manager-stored.png`、`category-picker-hidden.png`。

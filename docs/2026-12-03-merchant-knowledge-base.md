# 商户知识库 设计（2026-12-03）

## 背景

自动分类上线后只记住了「商户 → 分类」。进一步把每个商户做成结构化档案，
识别时把最近使用过的档案交给模型参考，让分类和账户建议越用越准。

## 已确认决定

| # | 决定 | 结论 |
|---|------|------|
| 1 | 存什么 | 商户档案：名称、分类、标签、备注、更新时间；不存自由文本 |
| 2 | 何时写 | 只在用户修改分类或确认入账时写入 |
| 3 | 怎么给 AI | 识别时注入最近 5 条相关档案，当前商户优先 |
| 4 | 可见性 | 设置页提供「商户知识库」，可查看和删除 |
| 5 | 冲突 | 同一商户最近一次覆盖 |
| 6 | 隐私 | 只注入商户名和分类；备注、标签不进入提示词 |

## 数据模型（v20）

```sql
CREATE TABLE merchant_profiles (
    merchant_key  TEXT NOT NULL,   -- MerchantNames.key() 哈希
    direction     TEXT NOT NULL,
    merchant_name TEXT NOT NULL,   -- 最近一次使用的显示名
    category      TEXT NOT NULL,
    tags          TEXT NOT NULL DEFAULT '',
    note          TEXT NOT NULL DEFAULT '',
    source        TEXT NOT NULL,   -- user
    updated_at    INTEGER NOT NULL,
    PRIMARY KEY (merchant_key, direction)
);
```

v19 的 `merchant_categories` 迁移进新表后删除。

## 写入

- `updateBillCategory`：用户改分类 → 只更新分类字段，保留档案其他内容
- `save`（确认入账）：写入商户名、分类、标签、备注
- 商户名归一化为 null（通用词）时跳过

## 读取与注入

1. 识别时查当前商户档案 + 最近 5 条（按更新时间倒序，排除当前商户）
2. 提示词追加一段：

```
已知商户档案（仅供参考，分类优先沿用）：
- 朴大叔拌饭 → 餐饮/日常用餐
- 合成咖啡店 → 餐饮/咖啡
```

3. 本地决策链不变：档案分类 > 历史统计 > AI 建议 > 本地规则

## 管理界面

- 设置页新增「商户知识库」入口
- 列表显示商户名、分类、更新时间，支持搜索和删除
- 删除只移除档案，不影响已有账单

## 不做

- 自由文本知识条目、AI 自动记录
- 注入备注或标签
- 跨设备同步

# 识别结果自动分类 设计（2026-12-03）

## 背景

外卖订单（例如「朴大叔拌饭」）识别后分类落在「其他」，用户每次都要手动选。
目标：识别结果直接带出分类，手动入口可改，无障碍自动记账也能自动分类。

## 已确认决定

| # | 决定 | 结论 |
|---|------|------|
| 1 | 决策顺序 | 商户记忆 > 商户历史 > AI 建议 > 本地关键词规则 > 「其他」 |
| 2 | 无障碍路径 | 记忆未命中时调用视觉 AI；不弹确认，直接入账 |
| 3 | AI 输出粒度 | 一级/二级（如「餐饮/日常用餐」），提示词提供完整分类列表 |
| 4 | 学习时机 | 只在用户修改分类时写入商户记忆 |
| 5 | 冲突处理 | 同一商户最近一次覆盖 |
| 6 | 存储 | 新表 `merchant_categories`，数据库版本升到 19 |
| 7 | 历史统计 | 商户名文本精确匹配最近 20 笔，≥2 笔且占比 ≥60% 才采用 |
| 8 | 展示 | 手动结果页预填并标注来源；自动记账把来源写进记录 |

## 决策器

新增 `CategoryResolver`（纯 Kotlin，无 Android 依赖，JVM 单测覆盖）：

```kotlin
data class CategoryDecision(val category: String, val source: String)

fun resolve(
    merchant: String,
    direction: Direction,
    memory: String?,          // merchant_categories 命中
    history: CategoryHistory?, // 最近 20 笔统计
    aiSuggestion: String?,     // 视觉 AI 返回，已校验合法性
    localCategory: String,     // LocalOcrBillParser 结果
): CategoryDecision
```

来源枚举：`memory`、`history`、`ai`、`local`、`fallback`。
AI 建议与本地规则结果必须能在 `CategoryCatalog` 中找到（含自定义分类），否则丢弃。

## 流程

### 手动路径（分享 / 导入 / 摇一摇）

1. 本地 OCR + 视觉 AI 识别，AI 多返回 `category`
2. `CategoryResolver` 按优先级算出分类
3. 结果页预填分类，旁边显示来源小字（「商户记忆」「历史记录」「AI 建议」）
4. 用户确认或修改；**只有修改**才写商户记忆
5. 下次同商户直接命中，不再走 AI

### 无障碍自动记账路径

1. 截图 → 识别 → 决策器（记忆 → 历史 → 规则；记忆未命中时调 AI）
2. 直接入账，分类来源写入记录
3. 用户在详情里改分类时写记忆，下次生效

## 数据模型

```sql
CREATE TABLE merchant_categories (
    merchant_key TEXT NOT NULL,   -- MerchantNames.key() 归一化后的哈希
    direction    TEXT NOT NULL,   -- EXPENSE / INCOME
    category     TEXT NOT NULL,
    source       TEXT NOT NULL,   -- user
    updated_at   INTEGER NOT NULL,
    PRIMARY KEY (merchant_key, direction)
);
```

- 写入：`INSERT OR REPLACE`，天然实现「最近一次覆盖」
- 备份/恢复：首版不导出商户记忆，重装后重新学习一次即可；后续需要时再纳入归档
- 历史统计不加 `merchant_key` 列，直接按 `records.merchant` 文本精确匹配，避免全表回填

## 改动面

| 模块 | 改动 |
|------|------|
| `VisionAiClient` | PROMPT 注入分类列表，解析 `category` 字段 |
| `CategoryResolver` | 新增决策器 |
| `OcrClient.merge` | 分类改走决策器，不再固定本地结果 |
| 自动记账入账 | 走决策器，记录分类来源 |
| `LedgerWebBridge` | 修改分类时写记忆；结果页下发来源 |
| 前端 | 结果页预填 + 来源标签 |
| `LedgerStore` | v19 建表、备份恢复 |
| 设置页 | 说明自动记账会使用 AI 分类 |

## 测试

- `CategoryResolverTest`：优先级、来源、AI 非法值、历史阈值
- `VisionAiClientTest`：解析 `category`
- 自动路径：记忆命中不调用 AI
- UI：结果页预填分类并显示来源；改分类后重新识别命中

## 隐私

无障碍自动记账的截图过去从不上传。本设计改为**记忆未命中时允许上传**，前提：

- 视觉 AI 总开关开启
- 用户在能力列表保留「自动记账分类」开关
- 设置页明确说明「自动记账截图可能上传用于分类」
- 关闭 AI 后完全不发起网络请求

## 不做

- 自动确认（用户没改就不学习）
- 三级及以下分类
- 分类模型的本地训练

# 视觉 AI 识别 需求（2026-12-03）

## 背景

当前识别链路只有本地 PP-OCRv6 Tiny：`OcrClient` → `RecognitionBackend` → `LocalRecognitionClient`。
本地 OCR 对金额、订单号和成功页语义有专门调优，但对复杂版面（多金额、优惠折叠、退款标签）仍依赖几何与规则解析。

本需求引入一个**可选的云端多模态大模型（VLM）识别**：由用户自填 OpenAI 兼容接口，把整张截图交给模型返回结构化账单；失败时自动回退本地 OCR。
本地 OCR 仍是默认识别方式，云端能力默认关闭。

## 已确认的需求决定

| # | 决定 | 结论 |
|---|------|------|
| 1 | 产品定位 | 可选增强，默认关闭；本地 OCR 为默认与兜底 |
| 2 | 规范冲突 | 修改 `CONTRIBUTING.md`「不再添加远程 AI」与 README 隐私承诺，明确这是可选、默认关闭的能力 |
| 3 | 模型输入 | 整张截图直传，要求模型返回结构化 JSON |
| 4 | 入口范围 | 仅手动入口：分享识别、图片导入、摇一摇补录；自动记账后台截图永不上传 |
| 5 | 接入方式 | OpenAI 兼容协议，用户自填 `baseUrl + apiKey + model`，费用自付 |
| 6 | 服务商 | 内置 OpenAI、通义千问、智谱、豆包（火山方舟）、OpenRouter、本地 Ollama 预设，另提供自定义 |
| 7 | 协议限制 | 不限制 HTTP/HTTPS；设置页提示 HTTP 会明文传输 Key 和截图 |
| 8 | 超时与重试 | 单次 30 秒；重试 0–3 次，默认 1；重试后仍失败自动回退本地 OCR |
| 9 | 结果校验 | 金额必须唯一且明确；订单号须格式合法才参与去重；金额冲突或非成功页拒绝入账 |
| 10 | 商户图标 | 继续用本地 `LocalIconLocator` 裁图；云端路径仍跑一次本地 OCR 仅为图标定位与回退 |
| 11 | 设置入口 | 现有「支付自动识别」设置页新增「AI 视觉识别」区块；首次开启强制勾选隐私同意 |
| 12 | 密钥存储 | `apiKey` 用 AndroidKeyStore AES/GCM 加密后存 SharedPreferences |
| 13 | 文档 | 需求文档、ADR、GLOSSARY 术语、CONTRIBUTING/README 修订随代码提交 |

## 架构

```
手动入口（share / image / shake）
        │
        ▼
   OcrClient.recognizePrepared
        │
        ├─ 1. 本地 OCR（LocalInferenceGate 串行）
        │      └─ LocalOcrResult：rawText、行坐标、本地 bill、商户图标
        │
        ├─ 2. 视觉 AI 是否可用？
        │      ├─ 否 → 返回本地结果
        │      └─ 是 → VisionAiClient.recognize(整图)
        │               ├─ 成功 → 用 VLM 的 bill + 本地图标
        │               └─ 失败 → 用本地 bill + 本地图标，标记已回退
        │
        ▼
   CaptureProcessor → CaptureCoordinator → LedgerStore
```

### 为什么云端路径仍跑本地 OCR

`LocalIconLocator` 依赖 OCR 行坐标做商户锚点匹配，无法只凭 VLM 返回的商户名裁图。
先跑本地 OCR 还有两个好处：回退时零额外成本；本地 bill 可与 VLM 金额交叉校验。
代价是每次云端识别多约 0.5 秒本地推理，文档中已列明。

### 入口判定

自动记账由 `expenseOnly` 标志排除：`PaymentRecognitionQueue` 传给识别器的 `origin` 是包名，只有 `expenseOnly` 能可靠区分后台采集。`origin` 前缀检查是双保险，防止将来入口直接传原始 origin 时误放行。

```kotlin
if (expenseOnly || livePaymentAt != null || local.skipReason != null || !visionSettings.allows(origin)) return local
```

`VisionAiSettings.allows` 同样拒绝 `payment_auto:` 前缀。

## 配置项

| 键 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `enabled` | Boolean | false | 总开关 |
| `consent` | Boolean | false | 首次开启时的隐私同意 |
| `provider` | String | `openai` | 预设标识，`custom` 表示自定义 |
| `baseUrl` | String | 预设地址 | API 根地址，不含 `/chat/completions` |
| `model` | String | 预设模型 | 视觉模型名 |
| `apiKeyCipher` | String | 空 | AES/GCM 加密后的 apiKey |
| `retries` | Int | 1 | 0–3 |

### 预设

| provider | baseUrl | 默认 model |
|---|---|---|
| `openai` | `https://api.openai.com/v1` | `gpt-4o` |
| `dashscope` | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `qwen-vl-plus` |
| `zhipu` | `https://open.bigmodel.cn/api/paas/v4` | `glm-4v-plus` |
| `ark` | `https://ark.cn-beijing.volces.com/api/v3` | 用户填写接入点 ID |
| `openrouter` | `https://openrouter.ai/api/v1` | `google/gemini-2.5-flash` |
| `ollama` | `http://127.0.0.1:11434/v1` | `qwen2.5vl:7b` |
| `custom` | 空 | 空 |

预设只填默认值，所有字段仍可手改。Kimi、DeepSeek 是否开放视觉接口随服务商变化，不写入固定预设，用户可用「自定义」接入。

## 请求与解析

- `POST {baseUrl}/chat/completions`
- `Authorization: Bearer {apiKey}`、`Content-Type: application/json`
- 图片以 `data:image/jpeg;base64,...` 放在 `image_url` 内容块
- 提示词要求只输出一个 JSON 对象，字段：

```json
{
  "is_bill": true,
  "amount": "12.34",
  "direction": "expense",
  "merchant": "星巴克",
  "occurred_at": "2026-12-03 14:30:00",
  "transaction_id": "2026120312345678",
  "refund": null,
  "confidence": 0.95
}
```

解析容错：允许模型用 Markdown 代码块包裹 JSON；提取第一个 `{...}` 对象；字段类型错误视为格式错误。

### 金额与方向

- `amount` 必须是正数、最多两位小数，解析为分。多个候选金额冲突时 `reliable=false`。
- `direction` 只接受 `expense` / `income`；缺省按支出处理，并在 `reason` 中说明。
- 金额与本地 OCR 的 bill 金额不一致时 `reliable=false`，进入 REVIEW。

### 订单号

- 格式：`[A-Za-z0-9_-]{8,64}`，且不全是 `0`。
- 格式不合法 → `transactionId=null`，不参与去重。
- 格式合法才写入 `ParsedBill.transactionId`。

### 时间

- 接受 `yyyy-MM-dd HH:mm:ss` 或 ISO 8601；解析失败用任务接收时间并在 `reason` 中说明。
- 时区按设备本地时区。

### 退款

- `refund` 非空时映射到 `RefundInfo`；金额同样按分校验。
- 退款证据不完整时保留 `reliable=false`，由现有退款审核流程处理。

## 回退与标注

- 网络失败、超时、无 Key、HTTP 非 2xx、JSON 格式错误 → 回退本地 OCR。
- 回退结果在 `RecognitionResult.engine` 标记 `vision_ai_fallback`，诊断记录 `engine=vision_ai_fallback`。
- 云端成功标记 `vision_ai`；未启用标记 `local`。
- 回退不弹错误提示，识别记录详情可看到引擎来源。

## 隐私与安全

- 默认关闭；首次开启必须勾选「截图将上传到你配置的服务商」。
- 上传的是压缩后的 JPEG（最长边 1800、质量 88），不是原图。
- apiKey 用 AndroidKeyStore AES/GCM 加密；导出备份不包含 apiKey。
- HTTP 地址会在设置页显示风险提示，但不阻止。
- 主 manifest 声明 `INTERNET` 权限并开启 `usesCleartextTraffic`，否则本地 Ollama 和自建网关无法访问。
- 关闭开关后不再发起任何网络请求；已排队任务按当前配置执行。

## 测试计划

- 单元测试（已实现）：`VisionAiClientTest` 覆盖 JSON 提取与容错、金额/订单号解析、`is_bill=false`、重试次数。
- 仪器测试（已实现）：`VisionAiRecognitionTest` 覆盖设置加密、入口判定、传输失败回退、非账单回退。
- 回归：现有本地识别测试、分享识别、自动记账去重。

## 未覆盖与风险

- 不同服务商的视觉模型名会变化，预设可能过期；设置页允许手改。
- VLM 幻觉无法完全消除，金额与本地 OCR 交叉校验只降低风险。
- 云端识别总耗时为本地 OCR + 模型响应，弱网下可能超过 30 秒。
- 不保证所有服务商都支持 `response_format=json_object`，解析以容错提取为准。

# 独立上下文压缩执行模型

## 目标与非目标

执行模型决定**用哪个模型生成当前上下文的压缩摘要**，不决定压缩何时发生，也不限制只能压缩该模型产生的历史。例如当前 run 使用模型 A，执行模型选择 B，则仍对该 run 中既有的、可安全替换的完整历史生成摘要，只把生成摘要的请求交给 B；后续正常对话仍使用 A。

以下两项设置互相独立，不可复用存储或互相推导：

| 设置 | 作用 | 模型标识 | 未选或无效时 |
| --- | --- | --- | --- |
| 按请求次数压缩的 target | 最终运行模型是否允许触发次数压缩 | provider 配置 ID + API `Model.modelId` | 不触发次数压缩；保持既有合同 |
| 压缩执行模型 | 已经决定压缩后，由谁生成当前上下文摘要 | provider 配置 ID + 本地 `Model.id` | 完全未选跟随实际 run；已选失效明确失败 |

`RequestCompactionTarget` 位于 `config/Prefs.kt`，其开关、默认 95 次间隔、精确匹配方式和会话级计数不变。历史中其他模型的成功 CHAT 响应仍计入当前活跃上下文的累计数；独立摘要模型不会成为新的计数维度。手动和 token 压缩也不会受到次数 target 的限制。

## 设置合同

模型与设置存储层提供：

```kotlin
@Serializable
internal data class ContextCompactionSettings(
    val providerId: String? = null,
    val modelId: String? = null,
)

// SettingsDataStore 对象的成员方法
suspend fun contextCompactionSettings(): ContextCompactionSettings
```

`modelId` 指本地模型行的 `Model.id`，不是 API 名称、显示名或模型家族。选择器保存完整 pair；清除选择同时清除两个字段。引用保持精确，不通过 trim、名称匹配或其他 provider 的模型修复。

仅使用新键 `context_compaction_execution_v1`。不得读取、迁移或恢复此前已撤回的压缩模型配置，也不得从次数 target、主模型或子智能体设置推断执行选择。默认空设置是两个字段均为 `null`；有字段却缺少另一项、空白 ID、或缺失目标行属于坏引用，不等同于“未选择”。

## Repository 解析边界

`RuntimeConfigRepository` 的对象成员入口为：

```kotlin
suspend fun contextCompactionRuntimeConfig(): AgentModelClient.ModelConfig?
```

解析顺序：

1. 读取 `SettingsDataStore.contextCompactionSettings()`。只有两个字段均为 `null` 才返回 `null`，让调用方继续使用此次运行已经确定的 config 和 provider。
2. 对已配置的 pair 读取当前保存的 provider 列表，通过纯函数 `resolveContextCompactionModel(settings, providers)` 精确寻找 provider，再在该 provider 内寻找本地模型行；两者都必须启用。
3. 使用原有 `buildRuntimeConfig(provider, model)` 构建连接，不从主模型复制协议、URL、认证、OAuth 绑定、Vertex 配置、自定义请求头或正文。API 模型名、展示名、URL 等继续遵守 build 方法原有的 trim 行为，不新增名称改写或模型别名映射。
4. `contextCompactionSummaryConfig(base)` 仅关闭摘要不应具有的能力，不改动原 base。关闭 terminal/browser/device 三类读写工具及敏感设备工具、subagent、hosted web search、search suggestions、auto compaction 和 request compaction；保留推理能力、默认 reasoning 档位及其他连接字段。
5. 执行侧在发请求之前复用 `config.validate()` 检查完整配置。pair 有效不代表 API Key、URL、OAuth 状态或模型权限已经有效，不在解析层进行网络探测，也不为错误配置切换模型。

解析层不调用 `currentRuntimeConfig()`、`runtimeConfigFor()`、`repairSelection()` 或 `ensureBuiltInsMerged()`。最后一个方法也会间接调用选择修复，不能因为邻近的标题/浮窗 resolver 使用它就照搬。解析不得写主选择、provider 的已记忆模型、执行选择或次数 target，也不得创建/恢复被删除的 provider 或模型。

缺少某个字段、provider 删除/停用、模型删除/停用或模型不属于指定 provider 时抛出：

```text
AgentModelFailure(code = "COMPACTION_MODEL_UNAVAILABLE", retryable = false, message = 明确原因及重新选择提示)
```

即使其他 provider 有同名 API 模型或相同显示名，也不回退。原设置保持不变，便于显示和修复失效选择；原上下文和计数不能因解析失败而被清空。

## Runtime 接线合同

解析应在实际摘要执行边界惰性调用，而不是普通 run 创建时、CHAT 配置验证时或每轮请求前调用。未触发压缩的正常聊天不能因一份过期的独立执行选择而失败；无可安全替换历史、尚有待回传签名的工具链等既有前置判断也不应被绕过。

- **未选独立模型：** `null` 是“继续沿用调用方当前 config/provider”的信号，不是“查找全局默认”。会话绑定模型、助手入口模型、子智能体模型、调度任务最终解析出的模型，都可能不同于设置页的主选择。保留已有同连接缓存复用策略和失败处理。
- **显式选择：** 用解析出的完整配置及相应 provider 为当前安全历史生成摘要。即使选中的 API 名相同，也不能据此复用另一 provider 的连接、认证或签名。显式选择走规范化隔离摘要，不把原请求的工具目录、原生签名块、Responses opaque items、Gemini 临时状态或原会话缓存前缀带到独立连接。
- **成功：** 仍由原压缩会话检查摘要完整、有界且实际缩小，先提交候选检查点再替换活跃上下文；不改主运行 config/provider。摘要请求的 usage、失败事件与归档继续使用既有压缩事件路径。
- **失败/取消：** 不提交半成品摘要、不删除原文、不为了消除错误切换执行模型。选中失效与普通模型配置失败进入原压缩失败策略；不得悄悄以当前主模型重做一次请求。现有的同配置无工具隔离退回不等于更换执行模型。

解析层不能独自实现网络请求、上下文替换、同连接缓存判定或失败事件；这些由 runtime/agent 层在上述边界接入，不能把新增 resolver 当作已经完成所有执行路径验证的证据。

## 触发方式与入口

| 路径 | 是否受次数 target 限制 | 执行模型 |
| --- | --- | --- |
| 手动压缩 | 否；沿用空闲/单写及安全边界要求 | 已选独立模型，否则手动 run 实际模型 |
| token 自动压缩 | 否；仍依实际输入 usage、当前运行模型已知窗口及 85% 阈值 | 已选独立模型，否则当前 run 实际模型 |
| 请求次数压缩 | 是；原精确 target 匹配和 `>= N` 计数条件不变 | 已选独立模型，否则当前 run 实际模型 |
| 子智能体发生既有 token 压缩 | 子智能体仍关闭次数压缩，不计入父会话 | 已选独立模型，否则子智能体实际模型 |
| 调度任务发生既有压缩 | 沿用调度运行的既有触发策略，不另开例外 | 已选独立模型，否则该调度 run 最终模型 |

选择执行模型不启用原本关闭的压缩开关，不按摘要模型的窗口重算主 run 的 token 阈值，不改变手动操作的单写、停止或持久化合同，不让子智能体递归派发。

仅次数触发仍为尽力而为：失败保留完整消息和累计数、发布 failed 事件并可继续 CHAT；同一 run 中只有接纳新的成功 CHAT 响应后才可再尝试。token 或强制手动路径仍按原策略传播失败，终态压缩失败不否定已完成回答；取消始终传播。独立执行选择不会改变这些差异。

## 回归与验证范围

`data/repository/RuntimeConfigRepositoryContextCompactionTest.kt` 中的纯函数回归覆盖默认空设置、完整 pair、跨 provider 同名/同 ID、缺失/空白/错 provider 引用、删除/停用、API 名不能冒充本地 ID、自定义 API 模型字符串合同，以及连接、认证、协议、reasoning 等字段在摘要能力收窄后保持不变。

同文件的 `RuntimeConfigRepositoryContextCompactionIntegrationTest` 是本地 Robolectric repository 接线回归：验证未选择返回 `null` 且不创建 provider，独立执行解析不修复失效主选择、不重写执行引用、不影响 `RequestCompactionTarget` 或本地偏好。它不向真实模型发送请求，不是 Android 实机或远端集成测试。

本项实现不以未执行的 Gradle、真实 provider、调度或实机测试宣称通过。真实的摘要质量、各协议的服务端兼容性、独立模型窗口不足、账户计费/权限和取消时序仍需在各自允许的验证环境单独验收；失败必须保留原文，不自动换模型或删头规避。

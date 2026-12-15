# 私有模型与工具执行上下文

设计基线 v0.10。Iris 保持通用模型／工具循环；在线服务平台负责消息收发、对外 MCP、人工接管及 QMS 对接，客户内部系统负责业务数据与业务权限。原始视频明确拒绝，不抽帧、不转写视频，也不调用视频模型。

## OpenAI 兼容模型

支持 Chat Completions 协议：在配置的基础地址后追加 `/chat/completions`。不是 Responses API，不要求客户使用特定模型品牌。协议参考 [OpenAI Chat API](https://developers.openai.com/api/reference/resources/chat)；每个客户端点仍须实际验证其工具调用、流式及视觉能力。

最小模型配置只需 provider、base_url、model_id。完整配置示例：

```json
{
  "provider": "openai-compatible",
  "base_url": "https://inference.customer.internal/v1",
  "model_id": "实际部署的模型 ID",
  "secret_ref": "customer-model-key",
  "vision": true,
  "streaming": true,
  "timeout_seconds": 60,
  "token_limit_field": "max_tokens",
  "json_mode": "json_object",
  "request_options": {"temperature": 0.2}
}
```

| 配置 | 作用 |
| --- | --- |
| base_url | 实际服务前缀，包含需要的 `/v1`；末尾单个斜杠归一，其他路径不猜测、不自动改写 |
| secret_ref | 可选服务端 Bearer 密钥引用；省略时不发送 Authorization，不写明文 Key |
| vision | 是否允许图片输入；必须与实际模型能力一致 |
| streaming | 默认 true，使用供应商 SSE；false 则调用非流式生成，仅返回真实状态与完整内容 |
| timeout_seconds | 5–90秒，默认45秒 |
| token_limit_field | max_tokens 或 max_completion_tokens；取值仍来自 Iris 本轮预算 |
| json_mode | json_object 发送 response_format；prompt 省略该参数，使用已管理格式说明及完整结果校验 |
| request_options | 可选供应商扩展参数，例如 temperature、chat_template_kwargs、thinking、stream_options；不隐含添加 DeepSeek 参数 |

消息、工具定义、模型标识、stream、n、tool_choice、输出 Token 上限和 response_format 由 Iris 管理，扩展参数不能覆盖。配置、预览与真实轮次均可检查生效参数。主对话、连接探测、护栏共用模型工厂；护栏实际使用非流式请求，不发送 stream_options，不把执行身份数据加入审核消息。

DeepSeek 官方适配仍提供其专用参数；OpenAI 兼容适配不自动追加 thinking 或 stream_options。模型不支持某个参数时，应按真实协议修改配置；没有静默请求降级、隐含重试或结果修补。

### 部署允许列表与证书

公网 HTTPS 服务可在控制台直接填写 API Key。请求通过系统信任的证书建立连接，解析结果中包含非公网地址时会被拒绝。密钥绑定保存时的模型和地址，更改地址需要重新填写密钥。

内网、HTTP 或使用部署端密钥引用时，运维需要在 `IRIS_MODEL_ALLOWED_ENDPOINTS` 填写完整基础地址，多项用英文逗号分隔。以下示例使用私有服务。

```text
IRIS_MODEL_ALLOWED_ENDPOINTS=https://inference.customer.internal/v1
IRIS_MODEL_CA_FILE=/run/secrets/customer-model-ca.pem
```

这些授权按完整基础地址匹配。所有模型请求均不跟随重定向。允许列表包含 scheme、host、port 和 path，不能仅允许域名后任意改路径；地址不接受 userinfo、query、fragment、路径跳转或编码路径。内网 HTTP 仅在运维明确允许完整 HTTP 地址时可用，它不提供 TLS 保密；部署优先使用 HTTPS。私有 CA 增补系统根证书并保留主机名校验。不要把“关闭证书校验”作为接入方式。

若使用部署端引用，将 Key 放在 SecretsProvider 对应位置。Docker 启动脚本传入上述环境变量；Compose 还需把私有 CA 文件挂载到设置的路径。

### 可选文件语音转写

`provider=openai-compatible-asr` 使用同样的端点允许列表、CA 和可选凭据。需要实际 ASR model_id，调用基础地址下的 `/audio/transcriptions`，multipart 包含 model、file、response_format=json。request_options 只支持 language、prompt 文本；响应须含 text，duration、usage 按供应商实际返回保存。Agent 通过 asr_model 引用它；不要求每个 Chat 模型都支持 ASR。

原始视频在媒体上传和运行输入处返回 `UNSUPPORTED_VIDEO`。平台若已经把视频转为文本或图片，可按普通输入提交，Iris 不再处理原视频。

## 工具执行上下文

`POST /api/v1/runs` 新增可选 `execution_context`。这是通过应用 Key 验证的在线服务平台提供的身份、范围等标识，平台必须先核实；不从用户消息、普通 context、模型参数或历史记忆推导授权。

```json
{
  "agent": "service-agent",
  "messages": [{"sender_id": "platform-user-001", "content": "请查询当前产品资料"}],
  "context": {"product_code": "用户提供的产品编号"},
  "execution_context": {
    "subject_id": "platform-user-001",
    "scope_ref": "platform-scope-001",
    "external_session_id": "platform-session-001"
  }
}
```

普通 context 是可以按提示词变量提供给模型的补充数据；execution_context 只进入工具执行通道和受控审计。每轮显式提供，省略为 `{}`，不会继承上一轮；按 Run 冻结并随 Action 保存。请求重试和重复消息校验同样包含该对象，不允许用旧输入冒充新权限。

输入对象最大2048个 UTF-8 字节，不接收凭据字段；API Key、密码、访问令牌等应使用已有服务端凭据机制，不放在这个对象中。保留的服务端身份字段不能在输入中设置。工具实际收到的完整记录如下：

```json
{
  "version": 1,
  "app_id": "app_...",
  "tenant_id": 1,
  "environment": "live",
  "session_id": "sess_...",
  "run_id": "run_...",
  "action_id": "act_...",
  "idempotency_key": "act_...",
  "sender_ids": ["platform-user-001"],
  "attributes": {
    "subject_id": "platform-user-001",
    "scope_ref": "platform-scope-001",
    "external_session_id": "platform-session-001"
  }
}
```

外层来自服务端已接收的应用、会话、消息及动作记录；attributes 来自本轮平台声明，不与模型生成的工具参数合并。它不是 Iris 自行验证过的客户业务权限，冻结也不使过期权限继续有效，接收工具仍须按执行时的平台身份与范围授权。

| 执行方式 | 获取方式 |
| --- | --- |
| Java | ToolExecutor.Context.executionContext()，与 arguments、configuration 分开 |
| HTTP | X-Iris-Execution-Context 请求头，值为完整记录的 UTF-8 JSON 再做无 padding 的 Base64URL 编码；请求体/GET query 仍为模型工具参数 |
| caller | claim 响应中的 execution_context；重复认领返回同一份原始记录，与执行令牌一同使用 |

完整记录上限6000字节；编码是传输格式，不是签名或加密。HTTP 工具应先验证 Iris 的服务凭据和连接，再读取这个头并执行权限检查；不能接受普通客户端自行伪造的同名头。工具也不应把身份与权限声明原样放入模型结果；Iris 不自动把它加入提示、事实记忆、历史工具证据索引或护栏请求。

写工具可按需配置[执行前审批](api-guide.md#工具执行前审批)。不再支持 contract.bindings，须删除该字段并重新发布。已有会话固定旧工具版本，含失效契约时请新建会话。

幂等范围为同一 Action。新调用按本轮参与者和身份声明独立登记，不能沿用上轮的执行结果。同一应用内，同一工具和参数有未决写入时，改变身份或新建会话也不能重做。执行中或结果未知时，同会话同工具换参也不能重做。详见[写入保护范围](api-guide.md#工具执行与外部动作)。

Session 的历史可见范围仍由平台决定。execution_context 不会裁剪历史、不替代门店/参与者权限；不共享可见范围的事项应分开会话。平台业务数据和权限系统仍由原系统管理。

## 持久化与升级

V5 只新增 Run/Action 的独立执行上下文列，不转换旧身份或补造声明。当前检查点版本为 5；旧未结束检查点明确停止，历史仍可查看，旧无上下文动作不再认领。发布新模型配置只影响新 Session；部署升级前应结束或核实在途业务动作，再用新 Run 验证。

## 验证范围

单元检查覆盖端点约束、参数与预算保护、SSE、截断、上下文隔离与编码；Docker 使用实际 MySQL、Redis、私有 CA 的 HTTPS 模型／工具测试服务。真实 AI 使用内网 TLS 测试入口转发至已有真实模型后端，使用合成对话验证，不等同于已验证目标业务模型或业务系统。

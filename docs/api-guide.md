# API 接入与会话语义

公共 API 使用 `Authorization: Bearer <Iris API Key>`。Key 归属应用，应用限制可使用 Agent、环境、scopes 和请求配额。`sender_id` 是调用方核验后声明的业务参与者身份，不会扩大应用权限。管理接口只接受管理登录 Cookie 和 CSRF，不接受普通 Key。

运行前会检查 Agent 绑定的能力。含知识库的 Agent 需要 `knowledge:read`，含写工具或 caller 工具的 Agent 需要 `tools:execute`。应用和 Key 均需授权。租户运行频率与应用频率分别限制，详见[授权方式](identity.md#授权方式)。

租户预算耗尽时，准入可能返回 HTTP 429，或在排队后以 `TENANT_TOKEN_LIMIT`、`TENANT_COST_LIMIT` 停止运行。媒体和文档超限返回 HTTP 413 和 `TENANT_STORAGE_LIMIT`。使用 `DELETE /api/v1/media/uploads/{upload_id}` 可取消当前应用未完成的上传。详情见[额度与结算](identity.md#token费用预算和文件空间)。

## 一次输入

```json
{
  "agent": "<已授权的 Agent 标识>",
  "messages": [
    {"sender_id": "alice", "sender_name": "张三", "client_message_id": "m-001", "content": "设备无法开机"}
  ],
  "context": {"customer_id": "customer-demo", "case_id": "case-demo"}
}
```

调用 `POST /api/v1/runs`，设置唯一 `Idempotency-Key`。首次自动创建 Session。返回字段固定为 `session_id`、`run_id`、`status`，有值时才附带 `reply_id`、`reply`、`result`、`actions`、`handoff` 或错误。

```json
{
  "session_id": "sess_...",
  "messages": [{"sender_id": "alice", "content": "X200，已经重启过了"}]
}
```

`context` 每次作为补充原样留存并带来源关联，不作为完整状态覆盖。省略、空对象和缺少字段不会清除已有事实。更正型号等事实时发送明确的新消息；Iris 更新事实并保留来源 Run，原消息仍可追溯。同一 Session 可以先传 `{"case_id":"A"}`，下一轮传 `{"case_id":"B"}` 或省略。每轮补充均关联来源 Run。Iris 不解析这个业务字段，也不会据此隔离历史。群内可见范围不同的内容应分开会话。

同一 Session 按序处理，并发输入各自绑定新的 Run。后续输入不会提前进入前序 Run 的模型上下文。等待审批时让出执行位。等待 caller 执行或核实未知结果时仍保持原顺序。多人共享 Session 时消息标明各自 sender，事实按参与者保存；不同可见范围由调用方分开 Session。

`client_message_id` 可选。同 ID 同内容不重复执行，改内容返回冲突；新旧消息混合提交会拒绝，避免部分处理。未提供消息 ID 时，跨请求重试依靠原幂等键。

## 状态与继续

| 状态 | 含义与下一步 |
| --- | --- |
| queued / running | 异步处理中，查询 GET Run |
| completed | 本次完成，事项是否解决由 result 表达 |
| needs_input | 等待新信息，提交新 Run |
| needs_action | 按 stop_reason 区分审批、caller 执行和结果核实，均继续原 Run |
| handoff | 交接人工，包含交接信息 |
| failed / limit_reached | 失败或达到预算，检查 error/stop_reason |
| cancelled | 已停止后续处理，核对可能已执行的动作 |

`POST /api/v1/runs` 默认阻塞等待最多60秒；部署端 `IRIS_RUN_WAIT_SECONDS` 可修改默认值。每次请求可用 `Prefer: wait=30` 指定等待秒数，允许0–300秒，0表示不等待。`Prefer: respond-async` 始终立即返回，同时有合法 wait 时以异步为准。非法或重复 wait 在创建 Run 前返回400 INVALID_WAIT。

等待期间本轮完成或进入 needs_input、needs_action、handoff 等停止/暂停状态，直接返回200和当前标准 Run 结果；HTTP 200不代表业务成功，仍须检查 status。等待到期仍 queued/running 时返回202，包含原 session_id/run_id/status 和指向原 Run 的 Location。超时、客户端断开及 SSE 断开均不取消后台执行；不要换幂等键重新创建运行。可查询/订阅原 Run，或以同一幂等键和原请求体重试，得到同一个 Run。此设置只控制 HTTP 等待，不覆盖模型超时或 Agent 运行预算；caller 的 tool-results 回填接口仍返回202，再查询/订阅原 Run。

```http
Prefer: wait=30
```

省略 Prefer 使用部署默认值；需要 SSE 时仍可先用 respond-async 提交，再订阅 `/api/v1/runs/{run_id}/stream`。

## 工具执行与外部动作

业务工具按配置使用 Java、HTTPS 或 caller。Java 与 HTTPS 在 Iris 内完成真实调用、校验结果并继续模型循环，无需调用方中转。caller 适用于业务连接或权限由调用方掌握的情况。三种方式都记录 Action、使用动作幂等键并校验输入输出；写结果未知时停止自动重试。扩展配置见 [extensions.md](extensions.md)。

**重试原请求**时沿用原 HTTP 幂等键和请求体。重放同一个 Run 内的同一次工具调用时沿用原 Action，工具版本或参数不一致会被拒绝。**再次办理**时，通过授权的新调用得到新的 Action 与 `idempotency_key`，即使参数相同。Iris 不要求模型提供 `operation_id`。需要限制同一订单只能退一次等业务规则时，由业务接口校验。

**写入未决时**，同一应用下、同一工具且参数规范化后相同的新写入会被拦截，包括跨会话请求。等待执行的动作取消后即可释放。执行中或结果未知时，同一会话的同一写工具即使换参数也暂停新写入。更换参与者、声明或事项不会解除保护。新 Run 触发拦截时返回 `OPERATION_PENDING`，没有新副作用。同批已有待处理动作时保留原动作，将被拦截调用的拒绝结果交回模型。不同会话且参数不同的请求需要业务系统自行识别是否重复。

caller 接入时先检查 stop_reason。若为 approval_required，先按下文提交审批决定。进入 caller_execution_required 后再执行以下步骤。

1. 读取 `actions` 中的工具、参数、action_id 和动作幂等键。
2. `POST /api/v1/runs/{run_id}/actions/{action_id}/claim`，携带幂等键，获取 `execution_token`。
3. 调用业务系统，使用 Iris 返回的动作幂等标识，不将 Run ID 当作建单幂等键。
4. 回填：

```json
{
  "results": [{
    "action_id": "act_...",
    "execution_token": "claim 返回的令牌",
    "status": "succeeded",
    "output": {"ticket_id": "T-001", "status": "created"}
  }]
}
```

目标路径 `POST /api/v1/runs/{run_id}/tool-results`。`failed` 表示明确失败，`unknown` 表示无法确认。未知或执行中的写操作会保留屏障，取消 Run 不会删除屏障；使用管理核实接口确认实际结果后才允许继续相应业务。已确认结果的冲突回调返回 409。

`POST /api/v1/runs/{run_id}/cancel` 停止后续推理，已执行副作用无法撤销。晚到结果只记账，不能重启 cancelled Run。

### 工具执行前审批

写工具在配置页勾选「执行前由调用方审批」，或在工具顶层设置 `"approval":{"required":true,"timeout_seconds":86400}`。默认关闭，有效期为 1–86400 秒，省略时为 24 小时。移除旧的 `contract.confirmation` 并重新发布，使用新会话。消息与 `execution_context` 均不能授权执行。

平台照常提交消息。模型选定工具和参数后，Iris 校验权限、参数与未决写入，保存动作及原发言人的执行上下文。开启审批的动作在获批前不调用业务系统，也不能认领。例如阻塞返回、查询或 SSE 的 `run.paused` 中可见以下内容。

```json
{
  "session_id":"sess_1", "run_id":"run_1",
  "status":"needs_action", "stop_reason":"approval_required",
  "actions":[{
    "action_id":"act_1", "tool":"mark_urgent", "tool_version_id":"ver_1",
    "execution_mode":"caller", "state":"awaiting_approval",
    "arguments":{"ticket_id":"TS-719"}, "sender_ids":["alice"],
    "idempotency_key":"act_1", "expires_at":"2026-12-14T08:00:00.000000Z"
  }]
}
```

1. 平台保存原 Run 和 Action 标识，向有权限的审核人展示实际工具、版本、参数和发言人。平台负责身份认证、审批规则、路由与通知。后台审核人与发言人可以不同。
2. 使用同一应用具有 `actions:approve` 和 `runs:read` 的 Key，向 `POST /api/v1/runs/{run_id}/actions/{action_id}/decision` 提交决定。建议单独给审批后台签发 Key。发送普通消息和执行工具的 Key 无需审批权限。携带 `Idempotency-Key`，重试使用原键和原内容。

```json
{"decision":"approve","operator_id":"staff_10086","reason":"已核实"}
```

3. `decision` 取 `approve` 或 `reject`，操作人标识必填，最多 128 字符。备注可省略，最多 1024 字符。操作人和备注仅供审计。不能替换工具、参数或执行身份。过期、取消、重复决定或幂等冲突返回 409。修改参数需新动作和新审批。
4. 200 返回原 Run 当前状态。一次模型响应有多项待审批时逐项提交，最后一项处理后原 Run 重新排队。继续查询该 Run 或重新订阅 SSE。通过后复核原权限，Java 和 HTTP 由 Iris 执行，caller 返回 `caller_execution_required` 后另行认领。审批通过不代表执行成功。
5. 拒绝和过期分别给模型返回 `APPROVAL_REJECTED`、`APPROVAL_EXPIRED` 及 `executed:false`，模型自行决定后续回复。取消则终止该 Run。待审批期间释放会话执行位，后续发言可先完成。原 Run 恢复时仍使用原输入和检查点，按运行标识关联回复。审批等待不消耗活跃时长，运行到期时间顺延实际审批等待时长。

## 图片、音频和文件

先 `POST /api/v1/media/uploads` 提交 filename、mime_type、size_bytes，按票据 PUT 原始字节至 `/content`，再 POST `/complete`。完成内容检查后得到 ready 媒体引用。

```json
{
  "messages": [{"sender_id":"alice","content":[
    {"type":"text","text":"看看这台设备的铭牌"},
    {"type":"image","resource_ref":"media_...","mime_type":"image/png"}
  ]}]
}
```

图片通过启用 vision 的模型处理；音频先使用 Agent 固定的 ASR 配置转写。`POST /api/v1/model-tasks` 可独立运行 `{ "task_type":"asr", "model_ref":"deepseek-asr", "input":{"resource_ref":"media_..."} }`，不会自动创建会话或冒充用户追加消息。返回 `task_id`，随后 GET `/api/v1/model-tasks/{task_id}`。

上传上限 10MB；DeepSeek 文件 ASR 限 8MB WAV/Ogg，具体模型不支持的格式或时间戳需求明确拒绝。原始音频、转写和模型调用关联留存。当前通过本地卷存储；`POST /api/v1/media/registrations` 支持 `provider=local-registry` 与受信 `resource_id`，校验运维清单中的应用归属、大小和 SHA-256，再复制为独立 ready 资源。详见部署指南。未知视频、原生音频等组合明确返回能力错误。

## 交付回执和调试

生成回复不代表发送成功。调用方可向 `/api/v1/sessions/{session_id}/delivery-receipts` 提交 reply_id、status（delivered/failed/edited），人工改写时传实际 content。下一轮可区分生成内容和用户实际收到的内容。

逐轮输入、能力快照、预算和完整事件通过管理接口查看。API 不返回供应商隐藏推理。管理台可模拟调用方回传，fork 不继承写权限，recorded replay 不请求外部系统。

## 回复与业务结果

API 外层始终为 JSON。`reply_instructions` 描述文字表达要求，`output_format` 选择 text/json，`output_schema` 是 JSON 模式可选的内嵌 JSON Schema。Iris 将配置传给模型，并在运行时验证最终输出，不只依赖提示词。

```json
{"session_id":"sess_...","run_id":"run_...","status":"completed","reply_id":"reply_...","reply":"工单已创建，编号 T-001。","result":{"ticket_id":"T-001"}}
```

reply 可以是文字或内容片段；result 是 JSON 对象/数组，允许同时存在，后台任务也可只有 result。JSON 模式 completed 必须有合法 result，needs_input/handoff 可只有回复。Schema 错误会失败，不把半截 JSON 当作业务结果。文本模式交付 reply，不交付业务 result；JSON 模式可同时交付 reply 和 result，不将 JSON 放进 reply。没有旧格式推断或字段转换。

片段数组含 1–100 个对象，如 `[{"type":"text","text":"您好"}]`；image/audio 片段使用本应用已就绪的 resource_ref。字符串数组和虚构媒体引用会被拒绝并反馈模型纠正；交付回执中的人工改写也遵守同样结构，不让错误内容进入后续历史。

Iris 保存历史回复和业务结果。上下文只注入限长结果摘录及来源 Run ID；模型需要详情时调用 read_run_result，用 JSON Pointer 的 path 分段读取，只可读取同一 Session 中更早且完成的 Run。

可选的 `require_respond` 要求模型明确选择状态。`reply` 必须是非空字符串，`handoff` 还须带非空交接对象。格式校验最终失败时返回 `failed`，不产生交接和代答。接入方依据错误码处理，并核实已有操作记录，避免重放业务写入。详见[明确结束状态](agent-config-and-api.md#要求明确结束状态)。

## SSE

先提交 Run（可设置 Prefer: respond-async），再订阅同一个 Run：

```bash
curl -N "http://localhost:8080/api/v1/runs/$IRIS_RUN/stream" \
  -H "Authorization: Bearer $IRIS_KEY" \
  -H 'Accept: text/event-stream'
```

| 事件 | data 与处理 |
| --- | --- |
| run.snapshot | 当前标准 Run 状态 |
| reply.reset | run_id、call_id；清除上一次模型调用的草稿 |
| reply.delta | run_id、call_id、delta；追加文字增量 |
| tool.awaiting_approval | 动作已登记，待审批的完整参数以 run.paused 或原 Run 查询结果为准 |
| tool.requested / tool.succeeded / tool.failed / tool.unknown | Action 执行进度 |
| run.completed | completed 的标准 Run 结果，含通过校验的 reply/result |
| run.paused | needs_action 的标准结果，审批或 caller 回填后重新订阅同一 Run |
| run.stopped | needs_input、handoff、failed、cancelled 或 limit_reached 的标准结果 |
| stream.error | 订阅鉴权失效等错误，关闭连接并处理 error |

未开启回复护栏和明确结束状态时，供应商使用原生流式接口。respond 的 reply 字符串、片段数组中 type=text 的 text 都可在参数尚未完整时解码为文字增量；result 完整生成并通过 Schema 后才返回。媒体片段保留在最终结果中。文字增量直接发送，不做固定短语匹配或按业务话术保留尾部；收到结束事件后始终用最终 reply 替换草稿。失败或取消的草稿不视为已交付回复。

增量事件带 Redis Stream ID，断线后用 Last-Event-ID 请求头继续读取；重连只订阅，不重复推理。事件最多保留一天、每 Run 最多约一万条，缓存丢失或超出保留期时通过最终 GET Run 恢复权威结果，不保证无限期逐 token 重播。订阅最长五分钟，需要时重连。公网 Key 在连接期间约每秒复核，撤销或失去 runs:read 时结束订阅。

浏览器 EventSource 无法设置 Bearer 请求头，公网接入通过应用后端转发或使用 fetch 流式读取，不把应用 Key 放入 URL 或公开页面。管理台使用 Cookie 访问 GET /admin/v1/runs/{id}/stream，caller 回填后恢复 SSE。代理需关闭响应缓冲并设置读超时；断开订阅不会取消后台 Run，取消仍调用 cancel。

开启明确结束状态后，SSE 保留运行事件，最终状态和完整答复一起返回，不发送候选文字增量。

开启回复安全护栏后，不公开未审 reply.delta；SSE 仍传状态和 guardrail.reviewing，有效 allow 后交付完整结果，最终 block 返回 OUTPUT_BLOCKED，开启纠正后可只读修正一次再审，审核异常拒绝交付。规则、模型与实际审查请求可查。

## 在线服务平台调用调试

管理台 `/console/api-debug` 模拟接入后端，真实调用公共 `/api/v1`。填写应用 API Key、Agent 接入标识和发言。在“参与者与输入方式”里可修改 sender_id、显示名，或使用批量 JSON 提交多人消息及已就绪媒体引用。“补充参数与消息编号”提供 context、execution_context、消息编号及幂等键。发送后展开“连接与会话”可核对会话编号，点击“填写下一轮”可沿用会话和参数。页面预览最终请求，实际发起请求时不携带管理员 Cookie，不能用管理登录绕过应用授权。

阻塞调用可使用部署默认值或设置 wait 秒数；到期202保留原 Run，通过“继续查询原 Run”取回后续结果。异步调用使用 respond-async 并自动查询，暂停或结束即停止轮询。“重试原提交”复用该轮冻结的消息、Key 和幂等键，不使用当前编辑值，不重新运行。停止本页等待只中止浏览器等待，后台继续；收到 session_id 后自动用于下一轮，仅发送新消息，可切换 sender 模拟群聊。

页面分别展示 reply、业务 result、当前 Run JSON 与 HTTP 请求/响应（含状态、耗时及 Location）；每轮保留最近100次 HTTP 调用，较早记录省略数量明确显示。Key 和执行令牌不显示在日志、不放入 URL 或浏览器存储，离开/刷新页面清空本地凭据及调试记录；服务端会话仍保存，可重新填写 Key 和 Session ID 续聊。

可开启“展示后自动登记交付回执”表示回复已在本页展示；也可手动登记，不会向真实外部渠道发送消息。caller 动作可认领、查看受信上下文并回填实际执行结果；页面不代替平台执行业务，unknown 写操作需在运行记录中核实。HTTP/Java 工具仍由 Iris 自行执行。

“执行链路”打开管理端原 Run，查看实际模型输入、工具/Skill、记忆与事件。这与模型可见范围不同：模型只接收配置生效的提示、历史、Harness 数据和授权工具结果；API Key、HTTP 轮询和独立 execution_context 不进入模型，平台/MCP/QMS 内部过程须由平台回传相关结果。

## 模型决策与提示配置

工作空间已设置默认对话模型时，Agent 可完全省略业务字段，继承平台模型与预算。否则需在 Agent 中选择已发布的对话模型。人设、发言风格和提示词均在 Agent 内管理；Harness 数据通过 {{memory}}、{{context}} 等变量按需引用，变量不自动授予工具权限。平台工具说明与 JSON 协议在 workspace 管理，工具/Skill 多选授权，模型自主决定是否使用。没有场景叠加、独立环境模板或旧字段转换。完整配置与 API 示例见 [Agent 配置与对接](agent-config-and-api.md)。

历史自动持久化；write_memory 独立授权保存语义事实，respond 承载状态/文字/JSON/交接，JSON 模式自动提供。默认情况下原生最终文字或 JSON 均可直接结束，completed 是技术状态。respond 参数/结构错误反馈模型自行纠正，原生 JSON 非法明确失败，不修补非法 JSON，不写死业务流程与话术。

Console 通过 POST /admin/v1/sessions/{id}/delivery-receipts 确认已展示的最终回复，复用公共回执语义与幂等。测试 expected.state_checks 支持 JSON Pointer 与 equals，直接检查运行记录和 working_state。

## 本轮受信执行上下文

POST /api/v1/runs 可传 execution_context 对象（最多2048 UTF-8字节），只用于工具执行与受控审计，不进入模型提示词，每轮省略为空，不沿用旧权限。Java、HTTP 与 caller 使用同一份服务端生成的动作上下文；caller claim 返回 execution_context。模型工具参数不能覆盖它。完整字段、HTTP 编码和信任边界见 [接入协议](private-model-and-tool-context.md)。原始视频明确返回 UNSUPPORTED_VIDEO。

## 知识库检索

应用可以通过 `POST /api/v1/knowledge/search` 获取混合召回与可选rerank后的来源片段，通过 `/api/v1/knowledge/read` 回读原文；需要 `knowledge:read` scope，支持独立指定知识库；传入 Agent 时还需对应授权并限定其绑定范围。资料始终受知识库应用范围及受信上下文限制。请求和响应示例见 [知识库 API](knowledge.md#对外-api)。通过 `/runs` 使用 Agent 时，检索和回读均为普通工具调用，异步、阻塞和SSE保持原协议。

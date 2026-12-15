# Agent 配置与对接契约

设计基线 v0.12。日常配置收敛为人设、提示词、工具与 Skill、返回格式、安全护栏。业务场景叠加、独立环境提示模板和独立数据格式目录已删除；数据结构直接写在 Agent 或工具的 JSON Schema 中；没有旧字段转换，`scenario`、`runtime_prompt`、`harness` 在新配置中直接拒绝。模型和资源上限仍放在高级设置，分别用于连接模型和限制消耗。

## 人设与提示词

| 页面 | 保存字段 | 作用 |
| --- | --- | --- |
| 角色与身份 | persona | 它是谁、职责身份；可留空 |
| 发言风格 | reply_instructions | 自然、简洁、语气与长度等表达要求；只是可管理的提示文字，不变成程序规则 |
| 提示词 | instructions | 当前目标、边界及运行变量引用；不指定业务状态机 |
| 固定变量 | variables | 由配置提供的 JSON 数据，可引用整个变量对象或 variables.office 等单项 |
| 业务工具 | tools | 已发布业务工具的 config_key 数组，Java/HTTP 在 Iris 执行，caller 由调用方执行 |
| 平台工具 | builtin_tools | update_task、read_memory、write_memory、read_session_history、read_run_result、read_tool_result、respond，分别明确授权 |
| 要求明确结束状态 | require_respond | 可选布尔值，默认关闭。打开后自动提供 respond，只接受显式状态和文本答复 |
| 方法与资料 | skills | 已发布 Skill 的 config_key 数组；模型按需 activate_skill/read_skill_resource |

## 提前提供资料与方法

在 Agent 的「能力」中勾选资源后，按库选择「每轮预检索」，按 Skill 选择「常驻加载」。两项默认关闭，可以单独开启，取消绑定时一起清除。下例为配置文档片段，替换成已发布的资源标识。外部调用仍使用原来的 runs 接口。

```json
{
  "knowledge_bases": ["kb_0123456789abcdef0123456789abcdef"],
  "prefetch_knowledge_bases": ["kb_0123456789abcdef0123456789abcdef"],
  "skills": ["service@1.0", "diagnosis"],
  "resident_skills": ["service"]
}
```

两个选项都只能填写已绑定的唯一标识。Skill 使用配置键，版本由 skills 的绑定决定。常驻时只提供方法、收集字段与资源目录，附件按需读取。方法正文和工具定义占输入预算，超出预算时应缩短方法或改为按需加载。所有已授权的检索、回读、Skill 激活和资料工具仍可由模型选择。

预检索会把本轮最后一条用户消息的文本发给所选库配置的检索模型。开启前确认这些端点可以接收用户输入。优先用于大部分轮次确实需要查资料的场景。预览不调用检索服务，实际结果和用量见运行详情。详见[知识库](knowledge.md)。

## 默认行为

新工作空间没有默认模型。先发布对话模型，在 Agent 中指定，或设为平台默认模型。设置后，空 Agent `{}` 继承平台模型，直接对话，没有额外系统提示、运行变量或工具。对话历史自动保存；系统只提供模型/工具循环、格式校验、资源限制、授权、幂等和恢复。所有业务步骤和发言由模型决定。

能力页允许取消全部业务工具；固定版本引用也可以正常取消。工具选择只决定授予模型哪些能力，没有额外的“完成结果校验”配置。Skill 明确声明的 `required_tools` 仍需满足，页面提示缺少哪些工具，不自动扩权或删除 Skill。草稿保存与发布检查保持分开。

模型自主决定是否使用工具、如何处理事项以及如何表达。引擎校验输出格式、工具授权、参数与返回结构，并记录真实执行结果；不通过业务字段映射或固定回复短语判断“事项是否完成”。`completed` 只表示本轮运行完成。调用方需要确认业务操作时，应依据真实工具执行记录或业务系统结果。回复拦截仅使用明确启用、提示词可管理的安全护栏；护栏默认关闭，也不能撤销已执行的工具副作用。

已发布 Agent 可按权限直接进入工作台或 API 调试，并自动带入 Agent 接入标识。API 调试从普通入口打开时默认使用应用的默认 Agent；请求 JSON 在输入区域原位预览，预览状态也可直接发送。

### 会话、写操作和 Skill 的边界

- 同一会话可以讨论多个事项，Run 按序执行，等待审批时允许后续轮次先完成。平台决定哪些人能共享历史，模型理解消息归属。`context.case_id` 是普通补充字段，不参与路由、权限或幂等。共享记忆主体 `case` 不会按该字段自动分区。
- 同一个 Run 中，工具调用 ID 标识一次 Action。重放时核对工具版本和参数摘要，沿用原执行记录。新调用独立登记并冻结本轮身份。已结束的动作不占用后续请求的执行机会，也不会把旧结果当成本次返回。
- 执行中的写入及结果未知的写入仍受保护，详见[接口指南](api-guide.md#工具执行与外部动作)。业务唯一性由接收端按业务规则校验。
- 绑定 Skill 后，模型可以用 `activate_skill` 获取方法与目录，也可通过 `read_skill_resource` 直接读取已知路径。两者独立计入调用预算，读取资源不授予额外权限。

### Agent 配置示例

以下配置保存在管理端，外部调用无需重复传入。

```json
{
  "persona": "你是服务助手，帮助当前发言人解决眼前的问题。",
  "reply_instructions": "自然、简洁，先回答当前问题。",
  "instructions": "按当前诉求自主处理；只依据已确认信息回答。\n{{participants}}\n{{memory}}\n{{context}}\n{{tool_evidence}}",
  "tools": ["knowledge.search", "ticket.create"],
  "builtin_tools": ["write_memory", "read_tool_result"],
  "skills": ["repair-service"],
  "output_format": "text",
  "guardrail": {"enabled": false}
}
```

## Harness 变量怎样生效

Harness 不再是一组开关。点击插入变量，会在提示词中加入 `{{memory}}` 等明确引用。只有引用的数据才作为附加运行数据注入；历史 user/assistant 对话仍属于基础能力，不需要额外选择。JSON 业务结果同样保存，较大历史结果以有来源的有界摘录进入上下文，可通过已授权的工具按字段回读。

| 变量 | 实际内容 |
| --- | --- |
| participants | 当前输入范围内的稳定参与者 ID 与称呼 |
| current_messages | 本轮消息 ID、发送者归属 |
| memory | 已保存事实、来源与历史信息 |
| context | 本次与更早输入的补充内容，保留来源；不把补充内容执行成配置 |
| tool_evidence | 当前会话更早业务 Action 的版本、状态、参数/结果摘录及回读引用 |
| prior_results | 历史业务 JSON 的来源和有界摘录 |
| budget | 实际资源预算与剩余调用次数 |
| model_parameters | 当前实际模型名称、输出预算、thinking、超时等安全参数，不包含凭据 |
| variables / variables.office | 配置中的固定数据或某一固定字段 |

长会话中，未确认交付的回复只在 memory 保留近期 ID 与状态。早期补充信息、业务结果和历史摘录按输入预算选取，当前输入和已保存事实保持完整。

引用变量只授予读取该份运行数据的上下文，不自动授予工具。例如引用 `{{memory}}` 可以看到已存事实，修改事实还需选择保存记忆工具；引用 `{{tool_evidence}}` 提供证据索引，读取原始字段还需选择 read_tool_result。

插入时，配置作者的文字形成 system 消息，变量的值以带名称的 JSON 数据作为 user 消息插入原位置。变量值不会提升为 system 指令，也不会再次展开里面的双花括号。配置预览和真实运行共用组装器，可以检查实际 messages、tools、模型参数及来源；没有另一份隐含环境模板。

工具和 Skill 的描述随授权能力提供。平台工具说明在「系统管理 → 默认配置」中管理并固定到 Session，业务工具和 Skill 的说明在各自版本中管理；无需在 Agent 上再选择一份提示模板。

自动保存的对话历史与 `memory.facts` 是两种数据。只有模型实际调用 `write_memory` 才更新事实；工具可用不代表本轮一定调用。需要及时持久化的 Agent，可在提示词中配置结束前核对当前事实、补存可见历史的遗漏、更正同一项及不重复写未变化事实。系统不另行推断业务事实或强制调用工具。

## 返回格式

HTTP API 的外层始终是 JSON。页面上的选择控制内容契约，不改变 HTTP 返回为裸文本。

| 选择 | 完成时的内容 | SSE |
| --- | --- | --- |
| 普通文本 | reply 为文字或内容片段，无业务 result | 护栏关闭时文字真流式 |
| 文本且要求明确结束状态 | 单独调用 respond，显式提供 status 和非空字符串 reply | 校验完成后一次返回 |
| JSON | result 必须是 JSON 对象或数组，可同时附带文字 reply；可配置内嵌 output_schema | result 完整校验后一次返回；附带的 reply 在护栏关闭时仍可真流式 |

JSON 模式按模型 json_mode 选择发送 response_format=json_object 或仅使用格式提示，并引入「系统管理 → 默认配置」中可查看、可编辑的 JSON 格式说明；文本模式和空 Agent 不引入该说明。DeepSeek 的 JSON 协议要求格式说明包含 json 字样，见 [DeepSeek 官方 JSON 输出说明](https://api-docs.deepseek.com/guides/json_mode/)。这只是选定格式的协议，不包含固定业务流程。

JSON 模式允许模型直接输出完整 JSON，也允许调用 respond 返回 reply/result。Iris 仅解析完整合法 JSON，不修补代码块、缺括号或非法字段；JSON 放在 result，reply 的类型保持稳定。原生 JSON 无效时返回失败；respond 的参数或结构错误反馈模型在原预算内纠正。JSON 模式的 needs_input/handoff 可以只带文字；completed 必须有合法 result。

只有确实要求字段结构时才写 JSON Schema；它约束一份完整结果，可在同一个对象中包含多个业务字段，不需要选择多个“业务场景”。

### 要求明确结束状态

在 Agent 的「输出与安全」勾选「要求明确结束状态」，或设置 `"require_respond": true`。仅用于文本交付，按工具说明和 Schema 提交，发布后新会话生效。

模型自主选择业务工具、Skill 和结束状态。已回答选 `completed`，等待用户补充或确认选 `needs_input`，需要人工复核选 `handoff`。三者均要求非空字符串 `reply`，只有最后一种须同时提供非空对象 `handoff`。交接内容由 Agent 与 Skill 定义。状态本身不能证明外部操作已经完成。

直接发正文、缺失状态或格式错误时，预算允许可纠正一次。仅开放 `respond`，不重做业务调用。混合提交 `respond` 与其他调用时整批不执行。无法纠正时返回 `failed` 和具体错误，未通过的候选文本不会交付。只有模型主动提交交接才返回 `handoff`。

### 记忆工具与可选的高级参数

在「能力 → 添加平台工具」勾选「保存记忆」后，模型可以使用 `write_memory`。模型决定是否写、何时写、用什么键。一次原子提交 1–100 项，普通模式每项只接受以下三个字段。

```json
{
  "updates": [
    {"subject": "alice", "key": "device.model", "value": "X300"},
    {"subject": "alice", "key": "symptom", "value": "无法开机"}
  ]
}
```

`subject` 从会话参与者 ID 和共同事项 `case` 中选择。`key` 使用 1–64 位英文字母、数字、点、下划线或连字符。独立变化的信息分别保存，更正时复用原键并只写当前值。服务记录来源 Run、时间和版本，普通摘要为 `derived`。历史原话仍可回读。摘要不能代替操作授权、审批凭证或工具回执。没有绑定工具时不注入记忆写入协议，历史对话仍可接续。

仅在需要精确引用、期限、撤回、依赖或显式版本检查时勾选「高级记忆参数」，对应 Agent 的 `advanced_memory: true`，须同时启用 `write_memory`。工具名称不变。平台设置中的 `tool_descriptions.write_memory` 作为基础说明，高级模式再追加 `write_memory_advanced`，可编辑或清空补充说明。预览和运行使用同一工具定义。已发布的自定义说明若提及高级字段，应同步检查配置。

高级模式下仍可保存普通概括。引用发言时使用本轮消息 ID 和对应的 sender_id，值必须是该消息的连续原文。引用工具时使用本轮成功只读调用的 ID 和结果字段路径，值需完全相同。单项只能声明一种来源。验证失败整批拒绝，不自动改写为摘要。审批恢复后的旧 Run 不能覆盖后续轮次已经修改的事实，此保护与高级参数开关无关。

## 外部请求参数

`POST /api/v1/runs`。

| 请求头 | 要求 |
| --- | --- |
| Authorization | Bearer 接入应用 API Key |
| Content-Type | application/json |
| Idempotency-Key | 本次请求唯一键；重试同一请求复用，不能把同一个键用于另一份消息 |
| Prefer | 可选 wait=秒数（0–300）覆盖本次等待；默认阻塞等待60秒，可部署配置；respond-async 立即返回并优先于 wait |

| Body 参数 | 要求 |
| --- | --- |
| agent | 首次指定接入标识，或使用应用默认 Agent；有 session_id 时省略 |
| session_id | 继续原会话时提供，不创建新的会话或重放原消息 |
| messages | 必填，1–20条新消息 |
| messages[].content | 必填；非空文字最多20000字符，或1–10个内容片段 |
| messages[].sender_id | 多人接入必须稳定区分，由接入应用验证；允许字母、数字及 _.:@-，1–128字符 |
| messages[].sender_name | 可选称呼，不作为身份或授权依据，最多128字符 |
| messages[].client_message_id | 建议提供外部消息编号，识别重复消息 |
| context | 可选 JSON 对象，只补充业务信息；省略不清空已经保存的输入 |
| execution_context | 可选，平台核实的本轮工具身份与范围标识，最多2048 UTF-8字节；不进入模型、不继承旧轮次、不传凭据 |

普通请求只接受 agent/session_id/messages/context/execution_context，不接受模型、提示词、工具、Skill、护栏、预算或运行覆盖。

首次请求：

```json
{
  "agent": "<已授权的 Agent 标识>",
  "messages": [{
    "sender_id": "alice",
    "sender_name": "张三",
    "client_message_id": "channel-message-001",
    "content": "我的设备 X200 无法开机。"
  }],
  "context": {"customer_id": "customer-001"}
}
```

群内换人继续原会话，仍调用同一接口，只传新消息：

```json
{
  "session_id": "sess_...",
  "messages": [{"sender_id": "bob", "sender_name": "李四", "content": "我的是 X300。"}]
}
```

媒体使用已上传且就绪的资源引用，例如 content 可为 `[{"type":"text","text":"请看这张图"},{"type":"image","resource_ref":"media_..."}]`。不能提交任意本地文件路径。

## 返回给接入方的内容

文本模式完成：

```json
{
  "session_id": "sess_...",
  "run_id": "run_...",
  "status": "completed",
  "reply_id": "reply_...",
  "reply": "我记下了，接着看当前问题。"
}
```

JSON 模式完成，可以同时附带文字：

```json
{
  "session_id": "sess_...",
  "run_id": "run_...",
  "status": "completed",
  "reply_id": "reply_...",
  "reply": "已整理好查询结果。",
  "result": {"product_model": "X200", "items": []}
}
```

result 本身已经是 JSON 值，调用方不要把 reply 当作 JSON 再解析。纯 JSON 原生输出可以没有 reply 与 reply_id。session_id、run_id、reply_id 和外层状态由 Iris 提供，不让模型编造这些执行标识。

| 状态或字段 | 接入方处理 |
| --- | --- |
| queued / running | 等待到期或选择异步时返回202；后台继续原 Run，按 run_id 查询/订阅 SSE，同键同体重试不会新增运行 |
| completed | 本轮技术运行完成，按所选格式处理内容；不等同于业务事项已解决 |
| needs_input | 模型需要补充，展示 reply，下一轮沿用 session_id |
| needs_action / actions | 先看 stop_reason。approval_required 等待审批，caller_execution_required 等待认领和回填，execution_unknown 需要核实 |
| handoff / handoff对象 | 模型请求交接，由接入方处理 |
| failed / error | 运行失败，按实际错误处理，不把原候选回复当作已交付 |
| limit_reached / cancelled | 达到资源上限或取消，不将草稿当作最终答复 |

实际发送或显示 reply 后，通过交付回执接口登记 reply_id；历史生成和实际交付保持区分。caller 的认领与回填详情见 [API 指南](api-guide.md)。

## 会话任务与记忆

在管理台为 Agent 勾选相应平台工具并发布新版本。下面是可合入已有 Agent 配置的片段。保留原有工具列表、模型与提示词，按需在提示词中引用 `{{memory}}`。既有会话使用创建时的版本。

```json
{
  "builtin_tools": ["update_task", "read_memory", "write_memory"],
  "guardrail": {
    "enabled": true,
    "require_evidence": true,
    "allow_correction": false,
    "instructions": "检查结论是否满足资料中的适用条件。未确认的结果和未授权的服务不得承诺。"
  }
}
```

- `update_task` 维护本轮发言人的目标 `goal`、约束 `constraints`、待补项 `missing` 和下一步 `next_step`。创建时传 `subject`、`goal`、`status` 和 `expected_version=0`，服务端分配 `task_id`。更新时带回 ID 和最新版本。可选状态为 `active`、`paused`、`needs_input`、`completed`、`cancelled`。最后两种为终态。单会话保留 16 项，达到上限时先淘汰最早更新的已结束任务，若全未结束则拒绝新增。运行详情的任务页展示会话当前状态和本轮变更事件。
- 任务用于跟踪计划。模型可直接使用已授权工具，也可让一个计划跨多轮、多个工具。只有更新任务才改变任务版本。取消计划仅停止跟踪该目标，停止运行请调用 Run 取消接口，撤销已经生效的操作需要相应业务能力。
- 会话自动保存消息与工具执行记录。模型按需提炼事实，写工具直接使用通过 Schema 校验的参数，不要求先记忆。只启用任务管理时，模型看到本轮发言人的任务和消息来源，不随任务附加事实列表。
- 每次业务调用独立登记 Action，工具回执中的 `accepted` 表示受理，`completed` 表示办结。任务完成、模型回复和记忆内容都不能证明操作成功。可在写工具上勾选「执行前由调用方审批」，[接入方对实际 Action 提交审批决定](api-guide.md#工具执行前审批)。
- 开启高级记忆参数后，`write_memory` 的单个更新可带 `expected_version` 和 `ttl_seconds`（1 至 31536000 秒）。更正默认继承原有效期。显式撤回用 `forget=true` 和 `value=null`。版本取自最新事实，不自行累加。除会话公共主体 `case` 外，更正、撤回和设置期限仅限本轮发言人。撤回和到期影响当前事实与回读，原消息、历史快照和审计记录仍保留。
- `read_memory` 仅回读当前会话的主体。按 `subject` 和可选键前缀 `prefix` 查询，用返回的 `next_after` 作为下页 `after`。每页至多 20 项、8000 字符。启用后提示中的事实优先保留近期记录，至多 40 项、12000 字符。两处的事实内容还分别受输入字符预算的五分之一限制。跨会话默认隔离，不依赖同名发言人关联用户。

## 可选安全护栏

文字或 JSON 通过格式校验后，使用 `guardrail.instructions` 和可选的审查模型对本轮输入、候选回复进行一次独立审查。审核输入 candidate 仅含待交付的 reply、result 或 handoff。顶层 Run 状态不进入审核，业务 JSON 内的状态原样保留。默认使用当前 Agent 模型。普通模式通过 `review_reply` 或严格 JSON 返回 `allow` 或 `block`。审查调用记录为 `call_type=guardrail`，计入运行预算、用量与耗时。

启用 `guardrail.require_evidence` 后，审核模型额外收到成功工具的非空结果、仍可见的知识片段、已读取的 Skill 资料、受限的历史回执和已启用的任务与事实上下文。语义审查要求写入 Agent 的护栏提示词。启用前应确认审核模型获准接收这些数据。审核结果须额外返回 `claim` 和 `references`。外部事实用 `fact` 并引用有效分段或 Action ID。声称办理成功用 `operation` 并引用成功写入的 Action ID。工具契约明确识别的拒绝可作为 fact 引用，只提供拒绝状态和契约定义的原因，不提供失败原文，不能证明写入成功。普通失败与未知结果不作证据。仅澄清或明确无法确认用 `none` 和空数组。无充分依据的 `unsupported` 不可通过。

交付前复核引用、资料权限、来源版本及摘要。程序不会改判模型对资料适用性或业务状态的分类。资料失效或权限撤回会停止交付。历史回执不能证明本轮发起了新动作。详见[调试与核验指南](agent-verification.md)。

`guardrail.allow_correction` 默认关闭。开启后，遇到 `OUTPUT_BLOCKED` 或 `OUTPUT_UNGROUNDED`，在预算内允许模型只读补查或改写，再次审核通过才交付。与显式状态格式纠正共用一次机会，显式状态只允许重新调用 respond。护栏不撤销已经发生的操作。

护栏关闭时没有审查调用。开启时不发布未审 reply.delta，SSE 仍传递状态和 guardrail.reviewing，通过后才交付完整结果。因此严格整段拦截与未经审查的逐字直出不能同时成立；页面明确显示该区别，不把审查后的分块发送冒充上游真流式。

最终拦截返回 failed，拒绝交付为 OUTPUT_BLOCKED，缺少有效引用为 OUTPUT_UNGROUNDED；审查异常为 GUARDRAIL_UNAVAILABLE 或 GUARDRAIL_INVALID_RESPONSE。公共 API/SSE 没有原文，管理审计保留候选和判断；记录回放沿用原来的拒绝交付判断。当前仅审查文字和 JSON，未能审查的媒体回复拒绝交付。

护栏只控制最终输出，不能撤销已经发生的业务操作，也不替代工具权限、幂等、鉴权与业务系统校验。它按配置规则做模型判定，不承诺替代全部内容安全措施，也不把售后自然度问题当成已解决。

私有模型及 execution_context 的完整契约见 [私有模型与工具执行上下文](private-model-and-tool-context.md)。原始视频返回 UNSUPPORTED_VIDEO；平台已有识别结果可作为文本或图片传入。

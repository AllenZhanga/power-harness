# PowerHarness 快速开始

[返回中文首页](../README_ZH.md) · [English Home](../README.md) · [一键 Docker 体验](#一键-docker-体验) · [源码构建本地服务](#源码构建本地服务) · [调用 API](#调用-api) · [配置业务助手](#配置一个业务助手) · [开发与验证](#开发与验证)

先用零密钥的本地容器跑通 4 幕完整 Harness 演示，再接入自己的大模型、知识库和业务接口。PowerHarness 服务端使用 Java 21（模块与包沿用 `dev.iris` / `iris-*`），控制台使用 Vue 3 和 TypeScript。

## 一键 Docker 体验

适用于 **macOS (Apple Silicon / Intel) 与 Linux**，无需本机预先安装 JDK、Maven 或 Node.js，仅需 Docker：

```bash
docker compose -f compose.quickstart.yaml up -d --build
python3 scripts/demo-harness.py
```

`compose.quickstart.yaml` 会自动初始化临时管理员密码与 API Key（保存在容器命名卷中），使用多阶段 `Dockerfile` 构建并启动 MySQL、Redis 与 PowerHarness。`scripts/demo-harness.py` 会端到端演示：
1. 初次报修与结构化记忆/任务写入；
2. 中途改口型号（`X200` → `X300`）时，工具契约自动拦截错配资料并保留已有故障描述；
3. 确认建单触发写操作逐动作审批（且审批等待期间释放会话执行位，允许同会话并发咨询）；
4. 独立审批密钥批准后，从检查点自动恢复执行并生成持久化业务回执。

体验结束后执行 `python3 scripts/demo-harness.py --cleanup` 清理演示数据，或 `docker compose -f compose.quickstart.yaml down -v` 彻底移除演示环境。

## 源码构建本地服务

> **已有部署请先核对启动参数。** `start.sh` 会替换应用容器，只继承当前进程环境。若在根目录的 `.env` 保存了版本、租户、组织或端点设置，改用 `./scripts/start-local.sh`。从 V7 或更早版本升级前先备份，并准备[重新上传知识资料](knowledge.md#重新上传资料)。其他部署方式见[部署指南](deployment.md)。

在 Linux x86_64 上准备好 Docker、Bash、curl 和 Python 3，在仓库根目录运行以下命令。新工作空间只初始化通用设置和控制台应用。以下步骤显式导入模拟模型及助手，无需模型供应商密钥。接入真实业务时跳过导入步骤。

```bash
./scripts/setup.sh     # 安装 JDK 21、Maven 3.9、Node 22，初始化本机配置
./scripts/build.sh     # 构建控制台，执行 Maven 验证，生成 iris:dev 镜像
./scripts/start.sh     # 启动 MySQL、Redis 和 Iris，等待健康检查通过
curl -fsS http://localhost:8080/actuator/health
python3 scripts/publish-example-configs.py --mock-only   # 仅限本机体验，保留工作空间默认配置
```

打开[管理台](http://localhost:8080/console/)，使用默认租户 `default`、账号 `admin` 和 `.secrets/admin-password` 中的密码登录。在[工作台](http://localhost:8080/console/)选择 `mock-agent` 并发送“你好”。收到“Mock 已收到：你好”即可确认消息通路可用。模拟模型只回显输入，评估回答质量需换用真实模型。

环境名只用于区分数据和配置。使用 `default` 即可接入业务，模型由 Agent 配置决定。**工作台和业务 API 默认按配置执行工具，可能写入真实数据。** 接入应用负责认领并回传自己执行的动作。

在工作台新建会话，首次发送前勾选「模拟业务工具」，即可手动填写工具结果。HTTP、Java 业务工具和接入应用工具都会暂停，模型与已授权的知识库仍按配置调用。恢复会话时会保留选择，切换执行方式请新建会话。业务 API 无法开启模拟或接管模拟会话。

点击工作台上方的「运行概况」查看待处理动作、配置概况与最近运行。对话区的「运行详情」只看当前运行。工作台按权限展示，只有概况权限的账号直接查看统计。测试用例位于 Agent 列表上方，工具与 Skill 在「工具与技能」内切换。

## 调用 API

从应用后端调用 `POST /api/v1/runs`。以下示例使用本机初始化的 Key。正式接入时，在「系统管理 → 应用与密钥」中为每个应用单独授权，密钥保存在服务端。

```bash
IRIS_URL=http://localhost:8080
IRIS_KEY="$(cat .secrets/iris-api-key)"
REQUEST_ID="$(cat /proc/sys/kernel/random/uuid)"

curl -fsS "$IRIS_URL/api/v1/runs" \
  -H "Authorization: Bearer $IRIS_KEY" \
  -H "Idempotency-Key: $REQUEST_ID" \
  -H 'Content-Type: application/json' \
  -d '{"agent":"mock-agent","messages":[{"sender_id":"alice","content":"你好"}]}'
```

首次请求创建会话，响应包含 `session_id`、`run_id` 和 `status`。续聊时沿用同一接口，把请求体换成下面的内容，填入上次返回的会话 ID，另生成一个新的请求幂等键。

```json
{
  "session_id": "<上次返回的 session_id>",
  "messages": [{"sender_id": "alice", "content": "继续上次的话题"}]
}
```

无需重发历史或 Agent 配置。可选的 `context` 用于补充对话信息，省略或传空对象不会清空记忆。工具执行身份通过 `execution_context` 逐轮传递。参与者使用稳定的 `sender_id`，可见范围不同的人员或事项应使用独立会话。

| 遇到的情况 | 调用方接下来做什么 |
| --- | --- |
| 请求超时或断开 | 重试同一请求时复用原幂等键和请求体。同键不同内容返回 409 |
| HTTP 202 | 保存原 `run_id`，按 `Location` 查询或订阅 SSE。默认最多等 60 秒，可通过 `Prefer: respond-async` 立即返回 |
| `needs_input` 或 `handoff` | 等待补充信息，或由接入平台接管对话 |
| `needs_action` | 认领动作，用动作幂等键执行并回填结果。结果无法确认时回填 `unknown`，先核实再处理 |
| `completed` | 本轮运行结束。根据 `result` 和业务回执判断事项是否办结，发送回复后可登记交付回执 |
| `failed`、`limit_reached` 或 `cancelled` | 查看停止原因和已发出的动作，避免重复提交业务操作 |

流式接口为 `GET /api/v1/runs/{run_id}/stream`。开启输出护栏后，服务会等审核通过再交付完整回复。可在 [API 调试](http://localhost:8080/console/api-debug) 中试用多轮请求、异步查询和动作回填。详见[接口指南](api-guide.md)与[本机 API 文档](http://localhost:8080/console/api)。

## 配置一个业务助手

1. **接入模型。** 在管理台配置模型、探测连接并发布。在 Agent 中选择该模型，或先在「默认配置」中设置工作空间的对话模型并发布。客户自有服务可使用 [OpenAI 兼容的 Chat、视觉和文件语音转写接口](private-model-and-tool-context.md)。工具调用、图片理解等能力还需在目标端点实测。
2. **定义职责。** 配置人设、提示词和回复格式。默认可直接输出文字，也可用 JSON Schema 约束业务结果。按需开启会话任务、事实记忆、历史回读和严格证据审核。空配置仍保留对话历史。提示词中的 `{{memory}}`、`{{tool_evidence}}` 等变量用于引入数据，工具权限单独授予。
3. **提供依据。** 配置 Embedding 模型后，在[知识库](http://localhost:8080/console/knowledge)导入 PDF、Word、Markdown、TXT、CSV 或 Excel，绑定到 Agent。内嵌 Lucene 支持全文、标识符和向量召回，可选重排和原文回读。客户已有的知识服务也可以通过工具查询。
4. **连接业务。** 用 Java 或 HTTPS 工具直接执行，或用 `caller` 交给调用方执行。导入 `SKILL.md` ZIP 提供操作方法和参考资料，再独立授权所需工具。Skill 不执行脚本。
5. **验证和发布。** 配置按「草稿 → 校验 → 发布」维护。发布后用新会话验证，已有会话沿用固定版本。在运行记录中检查模型请求、工具参数、回执和审核结论。

仓库附带的 [`after-sales` 示例](../examples/configs.json)使用 DeepSeek、示例资料和维修 Skill，建单由调用方执行。接入真实业务前请替换示例资料和工具。消息收发、人工坐席、MCP 服务、工单与审批流程由外部平台负责。当前支持文本、图片和音频文件，暂不处理原始视频或实时音频。

## 开发与验证

核心循环在 [AgentRuntime](../iris-core/src/main/java/dev/iris/core/AgentRuntime.java)，[RunExecution](../iris-server/src/main/java/dev/iris/server/RunExecution.java) 负责模型请求、检查点和交付，[RunTools](../iris-server/src/main/java/dev/iris/server/RunTools.java) 负责工具执行。管理台使用 [Vue 3 和 TypeScript](../iris-console)。MySQL 保存会话与执行记录，Redis 用于限流、热快照和短期事件。

按改动范围选择验证方式。以下命令都不调用付费模型。

```bash
python3 -B scripts/test_quality_suite.py    # 离线评分规则
python3 -B scripts/test_evaluate_agent.py   # 历史评测兼容性
./scripts/test-agent-runtime.sh --quality  # 临时 MySQL 中的任务、检索与审核专项
```

控制台支持多轮测试用例、工具模拟和记录回放。回放复用原始模型输出，评估新模型或新提示词需要重新运行。现版可在「Agent → 测试用例」做[单个用例的版本对比](agent-verification.md#一次可复现的版本对比)。参见[业务用例模板](../scripts/fixtures/quality-business-template.json)与[专项调试命令](deployment.md#专项调试命令)。

## 文档导航

| 想了解什么 | 从这里开始 |
| --- | --- |
| Open Core 边界 | [Open Core 边界说明](../OPEN_CORE.md) · [租户与权限](identity.md) |
| 规划与验收 | [产品路线图](product-roadmap.md) · [多轮验收报告](agent-acceptance.md) · [调试与核验](agent-verification.md) |
| 配置与扩展 | [Agent 配置与对接契约](agent-config-and-api.md) · [工具与 Skill 扩展](extensions.md) · [知识库与 RAG](knowledge.md) |
| 接口与原理 | [API 接入与会话语义](api-guide.md) · [执行链路](execution-chain.md) · [私有模型与工具上下文](private-model-and-tool-context.md) |
| 部署与贡献 | [部署与调试](deployment.md) · [贡献指南](../CONTRIBUTING.md) · [安全策略](../SECURITY.md) |

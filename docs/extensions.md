# 工具与 Skill 扩展

工具负责实际查询或操作，Skill 提供完成业务的方法和资料。Agent 先看到已授权工具的名称、用途及输入 Schema，通过模型 tool_calls 发起调用；Iris 校验权限、输入、策略与预算，记录 Action，再选择执行器。执行结果进入后续模型请求，模型可继续调用工具，最后直接回复，或使用明确启用的 respond 返回 reply/result。Skill 自身不会直接执行 Java 或 HTTP。

| 扩展方式 | 如何加入 | 是否重建服务 |
| --- | --- | --- |
| Java 工具 | 实现 ToolExecutor，注册 Spring Bean，发布工具配置 | 是 |
| HTTPS 工具 | 发布 URL、Schema、方法和 secret_ref，运维允许目标域名 | 通常不需要；网络与 Secret 配置可能需要部署 |
| caller 工具 | 发布 Schema；调用方实现 claim、执行业务、回填 | 不需要改 Iris 内核 |
| Skill | 导入 SKILL.md ZIP，校验发布，启用到 Agent | 不需要 |

Java 执行器是编译后的业务扩展，通过依赖注入自动注册，不是上传 Java 文件后在线编译。新增工具无需修改 AgentRuntime 或 RuntimeWorker。全新的协议执行方式（如 MCP）仍需单独实现适配器；目前没有任意执行器类型的热插拔框架。

## Java 工具

SPI 位于 `iris-spi/src/main/java/dev/iris/spi/ToolExecutor.java`。实现唯一 name 和 execute；Context 包含 runId、sessionId、actionId、idempotencyKey、固定版本的工具配置和独立 executionContext。业务服务可以通过 Spring 注入，不从模型参数中取得凭据。

项目已有可运行的 Java 示例 [DemoTicketTool](../iris-server/src/main/java/dev/iris/server/DemoTicketTool.java)，由 [ExampleJavaTools](../iris-server/src/main/java/dev/iris/server/ExampleJavaTools.java) 注册。下面是可放入 `iris-server/src/main/java/dev/iris/server/extensions/TicketLookupTool.java` 的只读例子，查询项目已有的 TEST 工单表：

```java
package dev.iris.server.extensions;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.Json;
import dev.iris.spi.ToolExecutor;
import dev.iris.storagejdbc.Database;
import org.springframework.stereotype.Component;

@Component
public final class TicketLookupTool implements ToolExecutor {
  private final Database db;

  public TicketLookupTool(Database db) { this.db = db; }
  public String name() { return "demo.ticket.lookup"; }

  public JsonNode execute(JsonNode arguments, Context context) {
    var ticket = db.one(
        "SELECT t.id FROM iris_demo_ticket t JOIN iris_action a ON a.operation_key=t.operation_key "
            + "WHERE t.id=? AND a.session_id=? AND a.status='succeeded'",
        Json.required(arguments, "ticket_id"), context.sessionId());
    return Json.obj("ticket_id", ticket.path("id"), "environment", "sandbox");
  }

  public boolean sandboxSafe() { return true; }
}
```

重新构建启动后，`GET /admin/v1/tool-executors` 和管理页会出现 `demo.ticket.lookup`。发布工具配置，然后把工具的 config_key 加入 Agent 的 tools：

```json
{
  "name": "lookup_test_ticket",
  "description": "按编号查询 TEST 工单",
  "execution_mode": "java",
  "handler": "demo.ticket.lookup",
  "effect": "read",
  "input_schema": {
    "type": "object",
    "required": ["ticket_id"],
    "properties": {"ticket_id": {"type": "string"}}
  },
  "output_schema": {"type": "object", "required": ["ticket_id"]}
}
```

模型看到的是 name（lookup_test_ticket），注册表解析的是 handler（demo.ticket.lookup），Agent 引用的是工具 config_key；这三者各有用途。相同 handler 可被多个不同配置复用，重名 Java 执行器会在启动时拒绝。

实际创建工单的可运行示例是 `iris-server/src/main/java/dev/iris/server/DemoTicketTool.java`，由 ExampleJavaTools 注册为 `demo.ticket`。配置 effect=write、execution_mode=java、handler=demo.ticket 即可。它用 Context.idempotencyKey 和数据库唯一键防止同一动作重复建单，返回真实 TEST-JAVA 编号，已在 Docker API 中实测。对接真实工单系统时，将示例存储替换为业务服务，并让该服务接受同一个动作幂等键；超时后不能确定结果时报告 TOOL_RESULT_UNKNOWN，先核实再继续。

sandboxSafe 默认 false；只有确认可用于隔离测试的实现才设 true。它是管理测试执行的声明，不会取消正常业务运行中的权限、Schema、写屏障或只读 fork 限制。生产工具仍须在业务服务校验数据范围；平台确认的身份与范围从 context.executionContext() 取得，模型生成的参数不能成为授权依据。

## HTTP 工具

```json
{
  "name": "create_ticket",
  "description": "使用完整报修资料创建工单，返回 ticket_id",
  "execution_mode": "http",
  "effect": "write",
  "url": "https://business.example.com/tickets",
  "method": "POST",
  "timeout_ms": 10000,
  "secret_ref": "business-api-key",
  "input_schema": {"type": "object", "required": ["product_model"]},
  "output_schema": {"type": "object", "required": ["ticket_id"]}
}
```

POST 将完整参数作为 JSON 请求体；GET 将参数 URL 编码到查询字符串，保留 URL 已有查询参数。字符串按原文编码，其他 JSON 值按 JSON 文本编码。成功响应须为 JSON，2xx 后还会校验 output_schema。secret_ref 解析为 Bearer 凭据；Idempotency-Key 使用 Iris 为该 Action 分配的幂等键。超时上限 30 秒，响应体上限 100KB，不自动跟随重定向。

当前提供固定的 GET/POST 与直接 JSON 响应，不支持任意请求/响应模板、OAuth 刷新或流式业务工具。业务接口形状不一致时，先写轻量 HTTP 适配服务或 Java 工具。

部署设置 IRIS_TOOL_ALLOWED_HOSTS 后才可访问对应 HTTPS 域名。默认拒绝私网；访问受信内部业务服务还须显式设置 IRIS_TOOL_PRIVATE_HOSTS，且同时满足域名允许列表。私有 CA 可通过 IRIS_TOOL_CA_FILE 增补信任，TLS 主机名仍校验，不能使用跳过验证方式。

`scripts/http-fixture.sh` 启动独立 TLS 测试容器，`scripts/check.sh` 显式配置开发域名和测试 CA 完成真实 HTTPS 往返。这些仅是测试部署参数，不是生产域名默认值，也不访问真实工单系统。

## caller 工具

将 execution_mode 配为 caller，模型调用时 Run 暂停为 needs_action。接入方按 [API 指南](api-guide.md)认领 Action，用动作幂等键执行，然后回填实际结果；Iris 继续同一个 Run。需要操作调用方专属资源、UI 或调用方权限时使用该方式。unknown、取消后的晚到结果和核实仍保留审计。

## Skill

标准 ZIP 可以包含一个包目录或直接以 SKILL.md 为根：

```text
repair-helper/
  SKILL.md
  iris.yaml
  references/troubleshooting.md
  assets/reply-template.txt
  examples/reply.md
  tests/cases.json
```

SKILL.md 示例：

```markdown
---
name: repair-helper
description: 设备咨询与报修的方法；适用于排查、费用插问、暂停或明确申请维修
metadata:
  version: 1.0.0
---
围绕当前发言人的诉求选择方法；需要排查资料时读取 references/troubleshooting.md。
已确认的信息直接复用；更正、插问和暂停更新对应参与者记忆。
只有当前明确申请报修时，才按工具 Schema 检查参数并调用 create_ticket。
仅据真实工具结果说明已发生事项；遵守 Agent 选定的返回格式；JSON 模式有业务数据时可用 respond 同时返回 reply 与 result。
没有业务动作时直接回答即可。
```

包内可选的 `iris.yaml` 可声明工具的 config_key 或 config_key@版本、适用范围和信息收集规则。

```yaml
tools:
  - ticket.create
when_to_use: 用户明确提出送修
avoid_when: 仅咨询费用或查询历史进度
collection:
  model:
    source: 铭牌或设备查询
  version:
    source: 设备查询
    when: {model: X300}
```

在管理页导入 ZIP、预览资源、校验发布，再将 Skill 与所需工具都启用到 Agent。发布会检查依赖，不会仅因 Skill 中提到工具就获得调用权限。初始模型上下文只包含 Skill 的概要；模型可调用 `activate_skill` 读取指令和目录。已知路径时，可直接调用 `read_skill_resource`，例如 `{"name":"repair-service","path":"references/troubleshooting.md"}`。两者没有前置顺序。未绑定的 Skill、越界路径和不存在的资源都会被拒绝。Skill 和业务工具分别计入受控调用预算。

已有 Session 固定能力版本，发布后用新会话验证。修改文本、参考资料或增加 Skill 不需要更改内核；脚本执行尚未启用，包导入不赋予 shell、Python 或 Java 执行权限。

模型先看到名称、说明和适用范围，按需加载正文、目录与收集规则。已知路径时可以直接读取 `examples/`、`references/` 和 `assets/`。资料按 Unicode 码点分页，默认每页 4000 个，传入 `limit` 可调小。收到 `next_offset` 时，用同一名称、路径和新的 `offset` 续读。核验只采纳已读页。指令和资料仍受整体输入预算限制。

### 随包用例

[进度查询示例](../examples/service-status)含三个用例，覆盖查询并核对状态、缺少单号、无关请求。可用下面的命令打包。

```bash
python3 -m zipfile -c /tmp/service-status.zip examples/service-status
```

1. 在配置页导入 ZIP，校验并发布。示例的工具依赖是 `progress@1.0`。工具接收字符串字段 `ref`，返回字段 `stage`，可参考[可执行测试](../scripts/test-skill-trials.py)中的工具定义。
2. 在 Agent 中同时启用 Skill 和所需工具。校验与新会话都会检查依赖版本。若工具默认版本升级，需在 Agent 上显式绑定兼容版本或更新 Skill 后发布。
3. 打开已发布的 Skill，选择已绑定该版本的 Agent 和用例，点击「模拟试跑」。模型与已授权的知识库按 Agent 配置调用。业务工具按用例规则模拟，规则未命中即失败。请先确认模型费用与知识库授权。
4. 从逐轮结果进入执行过程，检查加载的正文、资料、动作与最终回复。测试不会改变原 Agent 的工具授权。

`tests/cases.json` 是用例名称到对象的映射，最多 50 例，每例 1 到 100 轮。每个对象含 `steps`，可以添加 `simulation` 及末轮 `expected`。至少有一项断言。测试数据不进入运行时 Skill 目录，预期不参与模型决策。与普通[评测用例](agent-verification.md)共用断言。新增 `skill_reads` 按顺序精确检查本轮成功加载的次数和类型，仅有 `name` 指激活方法，带 `path` 指读取指定资料，空数组断言未加载。若还要检查失败尝试，使用 `forbid_tools`。

管理接口使用 `POST /admin/v1/test-executions`，需要 `test.manage` 权限与对应 Agent 授权。请求示例如下。

```json
{
  "mode": "simulation",
  "skill_case": {
    "agent": "trial-agent",
    "skill": "service-status@1.0.0",
    "case": "查询并解释进度"
  }
}
```

用执行 ID 查询 `GET /admin/v1/test-executions/{id}`。试跑会冻结执行配置与用例，在隔离的新会话中执行。不能同时指定 `test_case_ref` 或 `compare_agent`。


## 配置示例知识工具

Java 执行器的附加参数使用 parameters，在管理表单“执行器扩展参数 JSON”中维护。knowledge 的 documents 定义内容和 search_terms；filter_fields 指定过滤字段，有过滤字段的文档需要参数匹配，通用文档不必标注该字段。coverage 描述资料范围，未匹配返回空结果。search_terms 只作内部匹配，不进入工具返回；id、model、content 和 coverage 等业务字段保留。它是关键词检索示例，不是已接入真实收费或保修系统。

## 客户需求如何落地

以“查订单并申请退换”为例：客户订单系统提供真实查询和操作能力，选择 HTTP 接入或独立 Java ToolExecutor；Skill 维护所需政策资料与处理方法；Agent 目标表达服务范围和语气。模型结合当前意向调用工具，不在 RuntimeWorker 或 AgentRuntime 中增加客户分支。缺少价格、库存或资格的数据时，应补对应工具或资料，不能靠提示词编造事实。

建议按以下顺序交付客户能力：

1. 定义用途、输入/输出 Schema、effect=read/write、凭据位置与实际数据范围。Java 业务权限从受信执行上下文关联应用/参与者；模型参数不是授权。
2. 在业务系统实现查询/操作。写操作接受 Context.idempotencyKey 或 HTTP Idempotency-Key；无法确定结果时保留 unknown，先核实。
3. 发布工具，制作并发布 Skill，再把所需工具和 Skill 绑定到 Agent。Skill 用途写清适用问题，正文写方法和资料边界，不复制固定回复或要求每次走完流程。
4. 配置预览检查模型实际可见的能力索引与 Schema；真实调试检查 activate_skill、read_skill_resource 和业务工具返回，确认方法确实被加载。已绑定不等于已使用。
5. 用新 Session 验证正常查询、权限拒绝、失败/unknown、重复写入、多轮更正、插问和群聊；工程通过和回答质量分别记录，再发布给客户。

当前支持配置与包级扩展；Java 需要重新构建部署，HTTP/Skill 文本通常可独立发布。尚未提供在线 Java 插件加载、Skill 脚本沙箱、MCP 或任意鉴权协议适配；这些需要独立执行器或适配服务，但不需要把客户流程写进内核。历史证据回读属于通用 Harness 能力，不替代业务工具的新查询。

本轮工具上下文不会并入模型参数。HTTP 通过 X-Iris-Execution-Context 发送 Base64URL 编码 JSON；caller claim 返回同一记录。完整来源、限制和示例见 [受信上下文协议](private-model-and-tool-context.md)。

## 内置知识库

需要文件导入与检索时，使用独立知识库模块并在 Agent 的 `knowledge_bases` 绑定知识库ID。系统生成 `search_knowledge/read_knowledge` 普通 Java 工具，与外部 `/api/v1/knowledge/search`、`/read` 共用同一检索服务。现有 `knowledge` 示例执行器仍只是小规模关键词示例，不承担文件知识库。模型与检索调优、CSV/Excel 导入及权限说明见 [知识库与 RAG](knowledge.md)。

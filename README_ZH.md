<p align="center">
  <img src="iris-console/public/brand/iris-mark.png" width="76" height="76" alt="PowerHarness">
</p>

<h1 align="center">PowerHarness</h1>

<p align="center">
  <strong>面向下一代企业级 AI Agent 的可自托管事务运行时 · Harness the Power of LLMs</strong><br>
  <sub>极简自主内核 · 强契约 Harness · 持久化执行 · Java 21 / Spring Boot / Vue 3</sub>
</p>

<p align="center">
  <a href="https://github.com/AllenZhanga/power-harness/actions/workflows/ci.yml"><img src="https://github.com/AllenZhanga/power-harness/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square" alt="Apache 2.0 License">
  <img src="https://img.shields.io/badge/Edition-Community_Core-059669?style=flat-square" alt="Community Core">
  <img src="https://img.shields.io/badge/Java-21-orange?style=flat-square" alt="Java 21">
  <img src="https://img.shields.io/badge/Spring_Boot-3.5-brightgreen?style=flat-square" alt="Spring Boot 3.5">
  <img src="https://img.shields.io/badge/Vue-3.5_+_TS-42b883?style=flat-square" alt="Vue 3.5">
  <img src="https://img.shields.io/badge/RAG-Embedded_Lucene_10-0ea5e9?style=flat-square" alt="Embedded Lucene">
  <img src="https://img.shields.io/badge/Models-OpenAI_Compatible-6f42c1?style=flat-square" alt="OpenAI Compatible">
</p>

<p align="center">
  <a href="README.md">English</a> · <strong>中文</strong>
</p>

<p align="center">
  <a href="#为什么选择-powerharness">为什么选择 PowerHarness</a> ·
  <a href="#核心能力">核心能力</a> ·
  <a href="#运行机制">运行机制</a> ·
  <a href="#30-秒一键启动与演示">快速开始</a> ·
  <a href="#扩展与业务集成">扩展集成</a> ·
  <a href="OPEN_CORE.md">Open Core</a> ·
  <a href="docs/api-guide.md">API 文档</a> ·
  <a href="docs/product-roadmap.md">路线图</a>
</p>

---

**不要再用上百个脆弱的流程图节点去“围堵”大模型。**

未来的企业级 Agent 不是僵硬的状态机，也不是失控的聊天 Demo，而是 **“大模型自主决策内核 + 生产级工程 Harness（约束与运行时）”**。

**PowerHarness** 为企业业务应用提供统一的 Agent 运行时与 Web 控制台：业务系统只需提交消息，PowerHarness 负责组装上下文、管理任务与可溯源记忆、调度工具与知识检索、执行权限与业务契约校验，并以持久化检查点驱动多轮办理与人工协同。

> **Open Core 版本说明**：本开源仓库为 **PowerHarness Community Edition**（[Apache-2.0](LICENSE)，单租户 `lite` 模式）。多租户隔离、组织架构 RBAC、OIDC 单点登录与 SaaS 配额计费等商业特性已从本仓库物理剥离，由 PowerHarness Enterprise 独立发行（详见 [OPEN_CORE.md](OPEN_CORE.md)）。底层包名、模块目录与配置变量沿用 `dev.iris` / `iris-*` / `IRIS_*` 命名空间，确保既有 K8s 与存量数据库零迁移平滑升级。

## 为什么选择 PowerHarness

当 AI Agent 进入售后、理赔、金融、政务与企业内部办理等真实业务时，真正的难题从来不是“能不能调通大模型”，而是**中途改口怎么纠偏、写操作超时会不会重复扣款/建单、如何防越权和防幻觉、出了问题怎么审计回放**。

| 维度 | 传统流程图 / 节点编排 | 裸调大模型 / 轻量 Demo 框架 | **PowerHarness（自主内核 + 强契约 Harness）** |
| --- | --- | --- | --- |
| **多轮自然交互** | 遇到插话、反悔、一次给多项信息极易跑偏 | 靠 Prompt 硬扛，长对话状态易漂移 | **极简自主循环** + 声明式任务与事实记忆，插话/更正自然恢复 |
| **业务写操作安全** | 靠节点手写逻辑，缺少统一事务语义 | 易出现幻觉调用、超时误重试导致重复生效 | **DB 租约 + 检查点 + `unknown` 写入屏障 + 逐动作审批** |
| **结果真实性** | 传输 HTTP 200 往往被误当业务成功 | 容易拿错配查询结果或过时信息作答 | **ToolContract 业务契约** + 错配拦截 + **可选证据护栏与 SHA-256 复核** |
| **安全与权限边界** | 权限常混在提示词或脚本中 | Prompt 注入易诱发越权查询或写入 | 外部数据仅作 `user` 注入；`execution_context` **冻结在动作上，永不进模型** |
| **落地与运维成本** | 业务一变，流程图成片重构 | 缺少版本、配额、审计、评测回放 | **不可变配置版本 + 内嵌 Lucene 混合检索 + 单租户审计 + 模拟回归** |

> PowerHarness 的核心执行循环 [AgentRuntime](iris-core/src/main/java/dev/iris/core/AgentRuntime.java) 仅 **60 余行代码**——把“思考与选择”彻底交给模型，把“安全、状态、幂等、契约、审计、恢复”全部沉淀在可验证的运行时底座中。

## 核心能力

- **持久化执行与断点恢复（Durable Execution）**
  通过数据库租约、Fencing、检查点与幂等键支持中断恢复。同一接口同时支持阻塞等待、异步提交与 SSE 增量流式输出，客户端断开后服务端继续执行；外部写操作结果未知时自动触发 `unknown` 屏障，暂停相关写入等待核实，杜绝盲目重试。
- **业务工具契约与逐动作审批（Transactional Tooling & HITL）**
  支持 **Java SPI**、**HTTPS** 和 **`caller`（调用方本地凭据执行并回填）** 三种模式。通过 `ToolContract` 将传输状态与业务结果（`completed` / `accepted` / `rejected` / `unknown` 及回执）解耦，用 `matches` 拦截查询错配；敏感写操作支持调用方逐动作审批，**审批等待期间自动释放会话执行位**，不阻塞同一会话的其他咨询。
- **声明式任务与可溯源记忆（Verifiable State & Memory）**
  原生支持多参与者会话（区分 `case` 与不同 `sender_id`）。事实记忆支持版本号、TTL、**`depends_on` 依赖链自动失效**（例如更正设备型号后，基于旧型号的派生结论自动失效）以及消息原文/工具返回路径溯源校验；结合 Skill 的 `collection` 声明动态计算已知与待补项，无需写死表单流。
- **零外部向量库运维的混合检索与证据护栏（Embedded RAG & Guardrail）**
  内嵌 Apache Lucene，融合 **CJK 全文 + 型号/单号字面召回 + KNN 向量 + RRF + 独立 Rerank**，支持按库预检索与按分段 ID 回读当前有效版本原文。可选独立安全护栏模型在交付前审查回复，并在提交事务内复核证据快照与权限未变更，拦截后仅允许一次**只读纠错**，防止纠错引发二次写入。
- **渐进式 Skill 体系与多模态输入（Skills & Multimodal）**
  支持通过标准 `SKILL.md` ZIP 包分发业务方法、适用/禁用边界、分页参考资料与随包测试用例，工具权限独立授予；支持按需激活或常驻加载，默认不执行任意脚本确保安全可控。支持 OpenAI 兼容的 Chat Completions、视觉图片输入、音频文件转写与 JSON Schema 结构化输出。
- **配置治理、可观测与评测（Governance & AgentOps）**
  Agent、模型、工具、Skill、策略与平台设置均采用**不可变版本发布**（仅影响新会话）；配置预览与真实运行共用同一请求组装器；提供全链路执行时间线、工具模拟、多轮断言与单因素对比，并内置单租户成员角色、操作审计与资源用量查看。

## 运行机制

**Session** 保存多轮历史并冻结配置快照；每次提交新消息创建一个 **Run**；一次 Run 可包含多次模型推理与多个业务工具动作（**Action**）。

```mermaid
flowchart TD
    app["业务应用 / 渠道平台"] -->|"提交消息 + 可选 execution_context"| run["PowerHarness Runtime<br/>检查点 · 记忆 · 任务 · 预算 · 租约"]
    run -->|"上下文 + 工具契约 + Skill"| model["大模型 API（私有 / 公有）"]
    model -->|"工具调用"| tools{"执行与审批路由"}
    tools -->|"Java SPI / HTTPS"| local["服务端受控执行<br/>契约校验 · 幂等 · 未知屏障"]
    tools -->|"Embedded Lucene"| rag["混合检索与原文回读<br/>全文 + 字面 + 向量 + Rerank"]
    tools -->|"caller / 需逐动作审批"| pause["保存检查点并返回 needs_action<br/>等待审批期间释放会话执行位"]
    pause -->|"审批 / 认领执行并回填"| run
    local -->|"结构化业务结果与回执"| run
    rag -->|"有效版本分段证据"| run
    model -->|"最终答复 / 结构化结果"| guard["输出契约校验 + 可选证据安全护栏"]
    guard -->|"completed / needs_input / handoff"| app
```

- **清晰的状态边界**：`completed` 表示本轮运行结束（业务是否办结以工具回执与业务系统为准）；`needs_input` 表示需用户补充信息；`needs_action` 表示需调用方审批、认领执行或核实未知写入，回填后继续同一个 Run；`handoff` 携带结构化交接信息无缝转人工。
- **极简基础设施**：MySQL 持久化会话、运行轨迹、检查点与配置版本；Redis 负责限流、会话热快照与短期事件；Apache Lucene 索引保存在本地持久化目录，无需部署独立向量数据库。

## 典型适用场景

PowerHarness 专注做通用的企业级 Agent 运行时底座；行业规则、主数据、渠道连接与人工坐席留在业务系统、Tool 与 Skill 中：

- **售后技术支持与工单办理**：多轮故障排查、型号更正、文档/适配查询、确认后建单与进度核实（见[多轮验收基线](docs/agent-acceptance.md)）。
- **保险、金融与政务受理**：报案查勘补资料、影像核验指导、合规条款问答、材料收齐确认与无损转人工（见[工具契约与核验](docs/agent-verification.md)）。
- **企业内部事务助手（IT / HR / 行政 / 财务）**：制度检索、多条件信息收集、结合逐动作审批完成受控写操作。
- **多人协作群聊助手**：按 `sender_id` 隔离归属记忆与任务，同一会话中自然处理多位参与者的独立事项。

## 30 秒一键启动与演示

无需本机安装 JDK、Maven 或 Node.js，仅需 Docker（支持 **macOS Apple Silicon / Intel** 与 **Linux**）与 Python 3，零外部模型密钥即可启动并运行完整 4 幕 Harness 演示：

```bash
# 方式一：直接使用 GHCR 多架构预构建镜像（ghcr.io/allenzhanga/power-harness:latest）
docker compose -f compose.quickstart.yaml up -d

# 方式二：从当前源码在容器内本地构建并启动（网络受限可附加 MAVEN_MIRROR_URL）
docker compose -f compose.quickstart.yaml up -d --build

# 2. 运行零密钥 4 幕端到端演示：
#    Act 1: X200 报修并写入记忆与任务
#    Act 2: 中途改口 X300 -> ToolContract 实时拦截错配文档（INAPPLICABLE_RESULT）并保留故障描述
#    Act 3: 确认建单触发写操作逐动作审批，且释放会话执行位允许同会话并发咨询
#    Act 4: 独立审批密钥批准 -> 从检查点恢复生成持久化业务回执
python3 scripts/demo-harness.py
```

演示结束后打开 [Web 控制台](http://localhost:8080/console/) 查看本次完整执行时间线（默认租户 `default`，账号 `admin`）：

```bash
# 查看自动生成的本地管理员密码与 API Key
docker compose -f compose.quickstart.yaml exec iris cat /run/secrets/admin-password
docker compose -f compose.quickstart.yaml exec iris cat /run/secrets/iris-api-key

# 清理演示数据或彻底移除临时体验环境
python3 scripts/demo-harness.py --cleanup
docker compose -f compose.quickstart.yaml down -v
```

> 如需在 **Linux x86_64** 从源码初始化开发工具链或升级已有生产实例，请参阅 [快速开始](docs/quickstart.md) 与 [部署与升级说明](docs/deployment.md)。

## 扩展与业务集成

| 集成目标 | 实现方式 | 文档 |
| --- | --- | --- |
| 接入私有化 / 自托管模型 | 配置 OpenAI 兼容端点、模型 ID、凭据引用、白名单与私有 CA | [私有模型接入](docs/private-model-and-tool-context.md) |
| 调用已有业务 API | 配置 HTTPS 工具地址、输入输出 Schema 与 `ToolContract` 业务契约 | [HTTPS 工具](docs/extensions.md#http-工具) |
| 在应用侧执行或审批写操作 | 使用 `caller` 认领回填，或启用写工具执行前逐动作审批 | [外部动作与审批协议](docs/api-guide.md#工具执行与外部动作) |
| 扩展高性能本地 Java 工具 | 实现 [ToolExecutor](iris-spi/src/main/java/dev/iris/spi/ToolExecutor.java) 并注册为 Spring Bean | [Java 工具示例](docs/extensions.md#java-工具) |
| 沉淀领域知识与操作规范 | 绑定内置知识库，导入含 `SKILL.md`、资料与测试用例的 ZIP 包 | [知识库](docs/knowledge.md) · [Agent 配置](docs/agent-config-and-api.md) |

## 路线图与演进方向

PowerHarness 坚持**以真实失败案例驱动内核演进**，不做华而不实的复杂度堆砌：

- **已交付**：极简自主运行时、持久化检查点与 `unknown` 屏障、逐动作审批、多参与者可溯源记忆与依赖失效、内嵌 Lucene 混合检索与按库预检索、常驻/按需 Skill、证据安全护栏、单租户角色审计、合成多轮验收基线（50 组 / 208 轮全通过）。
- **近期重点**：真实客户模型与行业场景对照验收、从线上错答一键沉淀测试案例与跨版本批量回归对比、上下文与 Token 成本精细化优化。
- **审慎评估（按真实生产需求引入）**：长耗时异步结果回调恢复、跨会话受控实体记忆、以及面向外部工作流/多 Agent 协作的标准化桥接。

详见 [产品路线图](docs/product-roadmap.md) 与 [Open Core 边界说明](OPEN_CORE.md)。

## 参与开发

推荐从以下核心类开始阅读源码：

- [AgentRuntime](iris-core/src/main/java/dev/iris/core/AgentRuntime.java) — 核心自主执行循环
- [RunExecution](iris-server/src/main/java/dev/iris/server/RunExecution.java) — 检查点、流式交付、安全护栏与有限纠错
- [RunTools](iris-server/src/main/java/dev/iris/server/RunTools.java) — 工具调度、契约校验、审批暂停与知识预检索
- [iris-spi](iris-spi) — 模型、工具与运行时扩展接口
- [iris-console](iris-console) — Vue 3 + TypeScript Web 控制台

完成环境初始化后，按改动范围运行相关测试：

```bash
# 核心执行循环、版本边界与模型适配器单元测试
source scripts/env.sh
mvn -pl iris-identity,iris-model-adapters,iris-core -am test

# 任务状态、证据审核和知识检索（使用临时 MySQL 容器）
./scripts/test-agent-runtime.sh --quality
```

## Open Core 与开源协议

PowerHarness 社区核心版（单租户运行时与控制台）以 [Apache-2.0](LICENSE) 协议开源；企业级多租户、组织架构 RBAC、OIDC SSO 与商业配额管控由 PowerHarness Enterprise 提供，边界说明见 [OPEN_CORE.md](OPEN_CORE.md)。

## 文档导航

[快速开始](docs/quickstart.md) · [Open Core 边界](OPEN_CORE.md) · [部署与升级](docs/deployment.md) · [身份与权限](docs/identity.md) · [多轮验收报告](docs/agent-acceptance.md) · [贡献指南](CONTRIBUTING.md) · [安全策略](SECURITY.md) · [完整文档索引](docs/quickstart.md#文档导航)

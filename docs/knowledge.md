# 内置知识库与 RAG

Iris 自建可选的 `iris-knowledge` 模块，不引入 Spring AI。管理端、外部检索 API、Agent Java 工具共用 `KnowledgeService.search/read`，统一处理权限、召回、融合、rerank 与来源回读。Agent 内核、模型工具循环、记忆、返回格式和 SSE 不增加知识库专用流程。

## 配置和使用

1. 在模型配置中分别注册并发布 Embedding、rerank 模型；两者不承担 Chat 决策。
2. 在“知识库”页面创建知识库，选择 Embedding 和可选的 rerank 模型，填写资料覆盖范围。
3. 上传 PDF、Word（DOC / DOCX）、Markdown、TXT、CSV、Excel（XLS / XLSX）。页面显示排队、索引进度、失败原因。
4. 用页面的关键词、语义、混合检索及 rerank 开关进行对照，回读命中文档。
5. 在 Agent 中按需勾选一个或多个知识库，按库决定是否开启「每轮预检索」，发布 Agent。实际请求预览会显示新增的工具定义和资料说明。

未绑定知识库时，不添加检索工具，不自动检索或注入文档。绑定后生成普通只读 Java 工具 `search_knowledge`、`read_knowledge`，模型自行决定是否检索、修改查询或回读。工具说明在「系统管理 → 默认配置」的 `tool_descriptions.search_knowledge/read_knowledge` 中管理，可在实际模型请求中查看；未配置说明时不添加固定指令，资料用途来自知识库名称和说明。Skill 仍用于可配置的方法指导，可在 required_tools 声明 search_knowledge/read_knowledge 依赖；Agent 绑定知识库后满足依赖，未绑定时校验拒绝。

### 文档适用范围和使用限制

在导入或替换文档时可填写两项说明。管理接口 `POST /admin/v1/knowledge/{id}/documents` 的 multipart 字段为 `applicability` 和 `limitations`，各最多 500 个字符。两项均可省略。访问权限仍仅由应用授权和受信 `scope` 等条件决定。

资料说明随文档版本保存。重建索引沿用原说明。替换时页面会带入原值，可修改或清空，直接调用上传接口时传入本版所需说明。新版本就绪前，查询仍返回旧版本正文与旧说明。说明不拼入原文或向量，不影响召回和重排。

文档列表、检索命中的每条 `matches[]` 及回读顶层可带如下对象。未填写的字段省略。预检索与模型主动检索使用相同结构。

```json
{
  "guidance": {
    "applicability": "X300 开机故障",
    "limitations": "只列出可观察的现象，未提供接线方法或诊断依据。"
  }
}
```

说明与资料一起作为数据交给模型，不会成为系统指令。建议在工具说明或 Skill 中说明如何按文档核对适用范围。一次搜索没有命中，只能说明本次未找到匹配内容。

### 可选的每轮预检索

- `prefetch_knowledge_bases` 仅从已绑定的库中选择，每个 Run 首次请求模型前合并为一次只读搜索。仍使用库中配置的检索方式、候选数、重排和阈值。执行身份、租户、应用、文档范围与知识工具一致，消耗一次工具预算，向量化和重排另计。
- 查询只用本批最后一条用户消息的文本片段，不拼其他人消息、历史、附件引用或受信参数。没有正文或超过 2000 个字符时跳过，工具预算不足时不发起请求。指代不明、结果为空、查询失败或内容不适用时，保留模型重新检索、回读、澄清或直接答复的能力。检索异常与无命中状态分开记录。
- 搜索以真实 Action 留痕，检查点保留准备结果，同一 Run 的后续请求和恢复不重复预检索。原文按排序整段放入剩余输入空间，不挤掉当前任务消息。运行详情中 `context_usage.prefetch` 记录状态、动作标识、返回数和实际纳入数。审核只采纳模型看到过的候选，并复核授权与有效版本。


## 模型协议

Embedding 配置示例（使用百炼时替换业务空间和地域）：

```json
{
  "provider": "openai-compatible-embedding",
  "base_url": "https://YOUR_WORKSPACE.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
  "model_id": "text-embedding-v4",
  "secret_ref": "bailian-api-key",
  "dimensions": 1024,
  "batch_size": 10,
  "timeout_seconds": 45
}
```

请求 `POST {base_url}/embeddings`，使用 `model/input/encoding_format=float`，可选 `dimensions`；解析 `data[].index/embedding`，校验数量、顺序、维度、有限数值和非零向量。`query_prefix`、`document_prefix` 是模型需要时配置的文本前缀，默认不添加。

rerank 配置示例：

```json
{
  "provider": "openai-compatible-rerank",
  "base_url": "https://YOUR_WORKSPACE.cn-beijing.maas.aliyuncs.com/compatible-api/v1",
  "model_id": "qwen3-rerank",
  "secret_ref": "bailian-api-key",
  "rerank_path": "/reranks",
  "timeout_seconds": 45
}
```

rerank 请求使用平级的 `model/query/documents/top_n/return_documents=false`；解析 `results[].index/relevance_score`，只按索引关联原候选，不信任供应商回传的文档内容。可显式选择 `/rerank` 路径适配使用该协议的其他服务；不做自动端点探测或失败回退。可选 `rerank_instructions` 作为供应商支持的 `instruct` 传入。

在控制台选择对应的模型适配器，使用实际业务空间和地域的公网 HTTPS 基础地址，直接填写 API Key 即可，无需调整部署变量。上例中的 `secret_ref` 是可选的部署端引用。若使用该引用、内网地址或 HTTP，需要将对应完整基础地址加入 `IRIS_MODEL_ALLOWED_ENDPOINTS`，并保留原有条目。使用文件引用时，将密钥放在对应租户的密钥目录中，文件权限为 600。

本机可将允许列表等非密钥参数保存到被 Git 忽略的 `.env`，执行 `./scripts/start-local.sh` 保留这些参数并重建容器。模型配置的草稿保存、校验、探测与发布是不同步骤；地址未获部署允许时，校验/发布会拒绝，保存草稿并不会修改部署白名单。修正允许列表后，分别校验和探测两个模型，再发布版本。

知识库固定创建时已发布的 Embedding 模型配置，避免已有向量与新查询进入不同空间。需要更换时新建知识库重新导入，再修改 Agent 绑定。rerank 可以在知识库设置中更换已发布版本。

官方协议：[Embedding](https://docs.bailian.console.aliyun.com/zh/model-studio/text-embedding-synchronous-api)、[rerank](https://docs.bailian.console.aliyun.com/zh/model-studio/text-rerank-api)。

## 检索链路

MySQL 保存原文、分段位置、权限、版本和每个分段的 Float32 向量。导入器按批写入向量，按版本提交 Lucene 索引及其版本清单，最后在 SQL 事务中切换生效版本。导入失败时，新版本不会参与检索。

`KnowledgeIndex` 是检索后端接口，默认实现为进程内的 `LuceneKnowledgeIndex`。接入其他检索服务时实现版本枚举、原子更新和按授权版本检索，注册自定义 Spring Bean。每路只返回名称、分段 ID 和原始得分。分段、权限、RRF、重排及原文回读由 Iris 负责。共享式后端需自行隔离实例写入，防止多个节点清理对方尚未发布的版本。

| 模式 | 召回过程 |
| --- | --- |
| `keyword` | CJK 分析器与 BM25 匹配正文、标题，标题权重为 2，最多处理 256 个不同词项，无需查询向量 |
| `semantic` | 使用知识库固定版本的 Embedding 模型生成查询向量，按余弦相似度检索 |
| `hybrid` | 同时使用上述两路。查询含数字或带连接符的标识符时增加 `exact` 路，按完整词项匹配 |

精确匹配对标题、正文和查询做相同的 Unicode NFKC 和大小写归一化，保留内部的 `._:/+@-`。查询最多取 128 个不同标识符，每个最长 256 个字符。没有行业词典、固定型号、意图分类或额外的模型请求。

每路在可见版本内取前 `candidates` 条，默认 40。RRF 以分段 ID 去重，每路只贡献一次 `1/(60+rank)`，同分按分段 ID 升序。批量回查 SQL，复核当前文档版本和可见范围。各路排名最高的有效分段优先进入候选池，同段只占一个位置。剩余位置按 RRF 分数补足，候选总数不超过 `candidates`。若各路首条去重后仍超过预算，按 RRF 排名取舍。池内维持 RRF 顺序，配置了重排模型时再按模型分数排序。最终默认返回 5 条。响应里的 `diagnostics[].routes` 记录各路命中数，`matches[].retrieval` 记录分路名次和分数。

- 多知识库分别检索和重排。所有有结果的库使用同一版本的 rerank 模型时按重排分数统一排序；其他情况按库内名次交错，避免直接比较不同模型空间的分数。返回 `merge_strategy` 标明实际合并方式。
- 可配置 `min_rerank_score`；不同模型的分数范围不同，需要用实际样本选择阈值。没有达到阈值时返回空结果。
- 明确配置了 rerank 时，调用失败会报错，不默默改成未重排结果。无资料返回 `matched=false`，不代替模型生成“答案”。
- 工具和外部 API 都返回相同的检索证据。通过正常 `/runs` 调用 Agent 即组成 RAG：检索、回读和最终回答由模型决定，没有额外隐藏的回答模型或固定回答提示词。

## 表格与文档导入约定

- CSV：支持 UTF-8 BOM、UTF-16 BOM、GB18030，标准 CSV 引号、逗号及多行字段；保留逻辑记录号。首条非空记录作为表头。
- Excel：支持 XLS、XLSX、多工作表、格式化数值；每个工作表首个非空行作为表头，保留工作表名及实际行号。不执行宏、公式、外部链接；公式使用文件内缓存值，上传前应在原应用保存计算结果。
- 表格逐行生成 `列名: 值` 文本；长记录分段时重复紧凑表头，不把相邻业务行拼成一个事实。空列名使用列号，额外数据列仍保留。
- PDF 保留页码；Word 保留段落或表格块/行位置。切分保留原段内字符范围，长段可重叠。
- 首期限制：单文件10MB、提取文本200万字符、5000分段、每表20000行/256列、Excel 100个工作表、PDF 2000页、单库默认 2000 个有效文档（可用 `IRIS_KNOWLEDGE_MAX_DOCUMENTS` 调整）。超限明确失败，不静默丢弃后续数据。
- 扫描件 OCR、复杂版式/合并单元格重建、视频理解、通用网页抓取与数据库同步连接器不在首期内；接口仍可接入经过处理的文件。

## 版本、恢复与权限

导入在独立后台执行器运行，任务及文件持久化在 MySQL，租约失效后可重新认领。每个版本冻结切分参数，分段ID确定，批量索引幂等；任务令牌与发布时条件校验防止失效任务覆盖新版本。只有完整建立索引的新版本才发布。替换失败时旧版本继续可检索；页面可以重试或重建。

删除文档先在 MySQL 撤销可见性，再后台清理旧向量和来源文件。搜索前在 SQL 中筛选授权的当前版本，并将版本集合过滤应用到所有召回路径；返回前再次检查当前状态。旧版本、未发布分段和删除记录均不可回读。

权限同时受以下条件限制：

- 外部 API 需要应用 API Key 的 `knowledge:read` scope；不能借用管理 Cookie。指定 Agent 时还需应用对该 Agent 的授权。
- Agent 工具只检索已绑定的 `knowledge_bases`。外部 API 可直接传 `knowledge_ids` 独立检索；同时传 `agent` 时进一步限定为该 Agent 已绑定的子集。
- 知识库的租户、环境必须与调用应用一致；`app_ids` 非空时进一步限制应用。空数组表示同租户/环境共享，仍需 Agent 绑定。
- 每份文档可以配置 `scope`，例如 `{"site_id":"A","customer_id":"C1"}`。所有字段必须与平台验证后传入的 `execution_context` 一致。
- 内部工具从服务生成的工具执行上下文获取应用、租户、环境及受信属性；模型只提供查询词和原文ID，不能提供权限。

## 对外 API

```http
POST /api/v1/knowledge/search
Authorization: Bearer YOUR_APPLICATION_KEY
Content-Type: application/json
```

```json
{
  "agent": "support-agent",
  "query": "X200出现E102时应检查什么？",
  "execution_context": {"site_id": "A", "customer_id": "C1"},
  "mode": "hybrid",
  "rerank": true,
  "top_k": 5
}
```

`agent` 和 `knowledge_ids` 至少提供一种。只传 `knowledge_ids` 时可作为独立知识库 API 使用，仍受应用、租户、环境及文档范围限制；同时指定 `agent` 时，`knowledge_ids` 只允许选择 Agent 绑定的子集。返回：

```json
{
  "query": "X200出现E102时应检查什么？",
  "matched": true,
  "matches": [{
    "chunk_id": "chunk_...",
    "knowledge_id": "kb_...",
    "revision_id": "rev_...",
    "title": "故障资料.xlsx",
    "filename": "故障资料.xlsx",
    "content": "型号: X200\n故障码: E102\n…",
    "location": {"type":"excel","sheet":"故障说明","row":2},
    "fusion_score": 0.032,
    "rerank_score": 0.91,
    "rank_in_knowledge": 1,
    "retrieval": {"keyword":{"rank":1,"score":2.1},"semantic":{"rank":1,"score":0.8}}
  }],
  "diagnostics": [{"knowledge_id":"kb_...","mode":"hybrid","candidates":10,"rerank":true}],
  "duration_ms": 300
}
```

调用方按需将原文证据送入自己的模型，或使用 Iris Agent `/runs` 获取回答。空结果明确表示没有当前检索证据，不能据此推断业务答案为否。

`POST /api/v1/knowledge/read` 使用相同应用和 Agent 鉴权，传入 `agent/chunk_id/execution_context` 及可选的 `before/after`（0–2），返回当前仍可见的该版本原文和相邻分段，以及 `total_chunks/returned_range/complete`。`complete` 仅表示当前文档版本的分段是否全部返回，不表示检索覆盖整个知识库。

管理入口：`/admin/v1/knowledge`（创建、列表、设置、删除；删除前需从已发布Agent解绑）、`/{id}/documents`（multipart文件上传、列表）、`/{id}/documents/{document}/reindex`、文档删除，以及相同的 `/knowledge/search/read`。管理检索需要显式传入 `knowledge_ids`，可模拟受信属性；底层检索方法与外部 API 一致。

## 部署

应用仅依赖 MySQL、Redis 和已配置的模型端点。Java 直接运行时索引路径默认为 `.run/knowledge-index`，也可通过 `IRIS_KNOWLEDGE_INDEX_DIR` 设置。容器使用独立的 `/app/knowledge-index` 卷，需对 UID 1000 可写。每个实例独占自己的索引目录，同一实例内每个知识库一个子目录。MySQL 需要 `max_allowed_packet=64M`。

每个实例的知识库后台任务定期比较本地已提交版本清单与数据库当前版本，增量补齐缺失版本并清除已撤销版本。正常约每 10 秒检查一次，导入期间可能延后。SQL 即时撤销可见性。同步未完成时返回 `KNOWLEDGE_INDEX_SYNCING`，避免把不完整检索当成无答案。若索引损坏，停止受影响实例并切换至空目录后重启，后台任务会从 MySQL 重建，无需再次调用模型。管理台的“重建索引”则会重新解析原文件并调用模型。

## 重新上传资料

首次升级到 Flyway V8 时，内嵌索引从空目录开始。请先备份 MySQL，停止旧服务，确保没有新旧实例同时写入。知识库配置、应用授权和 Agent 绑定保留。旧文档和未完成的导入任务会归档，MySQL 中的原件和分段保留。归档数据不参与检索、回读和配额统计，仍占用数据库磁盘空间。系统不会自动调用模型处理旧文件。

在管理台打开原知识库，选择「文档 → 导入资料」，重新选择文件并核对访问范围。重新上传会创建新的文档和分段 ID，文档级权限需要重新指定。等导入状态变为就绪后，使用有权访问的账号验证检索。后续正常重启会复用已上传资料。

## 针对性检查

`./scripts/test-agent-runtime.sh --knowledge` 使用临时 MySQL 和临时索引检查导入、回滚、归档隔离、重新上传、同步、删除和召回。可选的百万向量容量检查只测本地索引，需要预留磁盘和 CPU。以下命令运行 128 维合成数据，修改维度可评估其他规格。

```bash
source scripts/env.sh
IRIS_LUCENE_CAPACITY=true IRIS_LUCENE_DIMENSIONS=128 mvn -pl iris-knowledge -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dtest=LuceneCapacityTest \
  '-DargLine=-Xmx2g --add-modules=jdk.incubator.vector' test
```

## 本机真实模型验收

没有百炼凭据时，可用 `scripts/fixtures/knowledge-models` 的 Docker 测试服务运行真实 BGE 中文Embedding和rerank模型；这是可选验收依赖，不是产品内置模型或对百炼联调通过的替代声明。启动后将其基础地址加入允许列表，执行 `python3 scripts/knowledge-api-tests.py`。也可通过 `IRIS_TEST_EMBEDDING_JSON/IRIS_TEST_RERANK_JSON` 指定已配置密钥引用的真实服务。报告位于 `.run/knowledge/report.json`，分别记录工程分组、固定样本的单因素检索对照及真实多轮原始对话。

复用已发布的模型时，优先传配置标识，避免创建重复模型；支持 `config_key` 或 `config_key@version_key`。例如本机百炼配置：

```bash
IRIS_TEST_EMBEDDING_REF=config-dee1183c \
IRIS_TEST_RERANK_REF=config-8a030d86 \
IRIS_KNOWLEDGE_TEST_DIR=.run/bailian \
python3 scripts/knowledge-api-tests.py
```

脚本会创建合成资料和临时应用，调用真实 Embedding/rerank；对话使用当前启用的 DeepSeek Chat。包含12行CSV跨批次导入、来源回读和固定检索对照。工程工具循环另用受控Mock Chat验证接线，不用于回答质量结论。每次重跑会创建新的测试数据，报告目录可独立指定；试验结束后按报告标识停用临时配置和应用。保留的合成知识库和调试Agent见百炼验收记录。

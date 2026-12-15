# 部署、配置与调试

Kubernetes 环境请使用 [Iris 镜像和环境变量部署手册](../deploy/k8s/README.md)。本地单机体验推荐直接使用根目录 [compose.quickstart.yaml](../compose.quickstart.yaml)。

已有外部 MySQL 和 Redis 时，可参考 [deploy/external](../deploy/external) 中的模板并导入 [初始化 SQL](../deploy/external/iris-init.sql) 后启动 Iris；全新容器化部署可使用根目录 [compose.yaml](../compose.yaml) 或 [deploy/online](../deploy/online) 模板。

部署默认使用 `IRIS_EDITION=lite`，企业私有化选择 `enterprise`，SaaS 选择 `saas`。三种模式共享引擎及 MySQL、Redis。部署变量、HTTPS、OIDC、租户密钥目录和升级注意事项见[租户、身份与权限](identity.md)。

## 制作外部数据库部署包

构建人员在干净的源码提交中完成前端构建及 Maven 打包后执行以下命令。服务器直接使用成品包。每次数据库结构变化后，在独立的 MySQL 5.7 空库核对 `iris-init.sql` 的最终表结构与迁移后的结构一致，并单独评估存量库升级步骤。

```bash
set -euo pipefail
out=$(mktemp -d)
pkg="$out/iris-external"
mkdir -p "$pkg/iris-server/target"
cp iris-server/target/iris-server-0.1.0-SNAPSHOT.jar "$pkg/iris-server/target/"
cp Dockerfile deploy/online/iris.nginx.conf.example deploy/external/{compose.yaml,.env.example,init.sh,iris-init.sql} "$pkg/"
cp docs/{api-guide,identity,extensions,agent-config-and-api,private-model-and-tool-context,knowledge}.md "$pkg/"
git rev-parse HEAD > "$pkg/REVISION"
printf '*\n!iris-server/target/iris-server-0.1.0-SNAPSHOT.jar\n' > "$pkg/.dockerignore"
(cd "$pkg" && sha256sum .dockerignore .env.example Dockerfile REVISION *.yaml *.sh *.example *.md *.sql iris-server/target/*.jar > SHA256SUMS)
(cd "$out" && tar -czf iris-external.tar.gz iris-external && sha256sum iris-external.tar.gz > iris-external.tar.gz.sha256)
echo "$out"
```

## 本地运行

开发脚本通过宿主 Docker 创建专用 `iris-dev` 网络、三个具名容器和持久化卷。重新执行 `start.sh` 只替换应用容器，保留 MySQL、Redis、媒体和本机 Lucene 索引。`scripts/docker.sh logs --tail 100 iris-server` 查看日志，`scripts/docker.sh stop iris-server` 停止服务。不运行删除持久化卷的命令即可保留数据。

需要保留本机模型白名单、CA、工具域名等部署参数时，将 shell 格式的 `IRIS_*` 设置写入仓库根目录的 `.env`，使用 `./scripts/start-local.sh` 启动。该入口显式加载 `.env` 后调用原 `start.sh`；直接运行 `start.sh` 仍只使用当前进程环境。`.env` 已被 Git 忽略，仅由本机运维维护；Key 正文继续存放在 `.secrets`，不要写进 `.env`。本轮百炼配置已按此方式保存，实际重启后核对了允许列表及原有工具/CA参数。

配置在环境变量、`.secrets` 和已发布业务配置三层维护：

| 变量/文件 | 用途 |
| --- | --- |
| IRIS_MYSQL_URL / USER / PASSWORD | JDBC 连接、账号与密码 |
| IRIS_REDIS_HOST / PORT / PASSWORD | Redis 连接 |
| IRIS_PORT | 服务端口，默认 8080 |
| IRIS_RUN_WAIT_SECONDS | POST /api/v1/runs 默认 HTTP 等待秒数，默认60，范围0–300；请求可用 Prefer: wait=秒数 覆盖，respond-async 不等待 |
| IRIS_SECRETS_DIR | Secret 文件目录，本地 `.secrets`，容器 `/run/secrets` |
| IRIS_KNOWLEDGE_MAX_DOCUMENTS | 每个知识库的有效文档数量上限，默认 2000，调整前先验证分段规模和查询延迟 |
| IRIS_KNOWLEDGE_INDEX_DIR | 实例私有的 Lucene 索引目录，容器默认 `/app/knowledge-index` |
| IRIS_MEDIA_DIR | 媒体目录，容器 `/app/media` |
| IRIS_MEDIA_REGISTRY_DIR | 运维挂载的受信媒体清单与文件目录 |
| IRIS_MODEL_ALLOWED_ENDPOINTS | OpenAI 兼容模型的内网、HTTP 或部署端密钥引用授权地址，填写完整基础 URL，用逗号分隔。公网 HTTPS 直接填写 API Key 时无需设置 |
| IRIS_MODEL_CA_FILE | 私有模型服务可选 CA 文件，保留系统根证书与主机名校验 |
| IRIS_TOOL_ALLOWED_HOSTS | 允许的 HTTPS 工具域名，逗号分隔，默认无外部域名 |
| IRIS_TOOL_PRIVATE_HOSTS | 明确允许的私网业务主机，还须同时在 ALLOWED_HOSTS 中 |
| IRIS_TOOL_CA_FILE | 可选受信 CA 文件，增补系统信任，保留 TLS 主机名验证 |
| IRIS_SECURE_COOKIE | HTTPS 管理登录应设 true |
| admin-password | 管理员登录密码 |
| deepseek-api-key | DeepSeek 模型与 ASR 的 secret_ref |
| iris-api-key | 初始开发应用 Key；后续使用管理台签发 |
| encryption-key | 幂等响应/认领恢复加密，不可随意更换或丢失 |

源码中的 `iris_dev` 等数据库密码专用于本机开发容器；公网环境使用独立密码。应用 Key 在数据库中只存哈希，首次签发和幂等恢复需要返回明文时，其恢复副本使用 AES-GCM 加密。`.secrets`、`.run`、数据库和媒体卷不提交源码库。

## Compose 和公网

仓库提供 `compose.yaml`，适用于已安装 Compose 插件的机器。本机通过 Docker CLI 脚本运行，因为宿主没有 Compose 插件。先构建前端和 jar，再设置 `IRIS_MYSQL_PASSWORD`、`IRIS_MYSQL_ROOT_PASSWORD`、`IRIS_REDIS_PASSWORD`，运行 `docker compose up -d --build`。Compose 只将应用绑定 `127.0.0.1:8080`，MySQL 和 Redis 留在内部网络。

公网接入部署 HTTPS 反向代理，将 API 路径转发给 Iris。管理台与 `/admin/v1` 应放在运维访问域/网络；使用独立生产应用 Key，开启 Secure Cookie，并由代理保留正确 Host 和协议。Spring Boot 需设置 `SERVER_FORWARD_HEADERS_STRATEGY=framework`，仅允许受信代理访问后端。当前启动脚本没有发布公网域名。

HTTP 工具需配置允许域名，执行器拒绝私有地址和重定向；凭据通过 secret_ref 读取，不在配置里写 token。按实际业务替换示例工具、输入输出 Schema 和知识数据；需要回复拦截时显式配置安全护栏。普通调用只能选择被应用授权的 Agent，不能传入自己的工具和预算。

默认禁止私网工具地址；只有部署显式配置 PRIVATE_HOSTS 时才允许指定的内部主机。`scripts/check.sh` 会启动独立 HTTPS 测试容器，设置开发主机与测试 CA；生产应替换为自己的域名、证书和 Secret。普通 `start.sh` 默认不会允许测试域名。工具扩展步骤见 [extensions.md](extensions.md)。

SSE 路径 `/api/v1/runs/*/stream` 和 `/admin/v1/runs/*/stream` 需要代理关闭缓冲（如 Nginx 的 proxy_buffering off）并设置至少 300 秒读超时。服务设置 Cache-Control: no-cache 和 X-Accel-Buffering: no，每 15 秒发送心跳。不要由代理缓存 SSE 响应；有压缩配置时确认压缩不会积攒多个增量后才发出。外层事件 data 为 JSON，文字由 reply.delta 传输，完整 result 在最终事件返回。

## 持久化与恢复

同步调用的客户端和反向代理读超时应大于实际 HTTP 等待时间并留网络余量；如允许 wait=300，可设为330秒或更长。HTTP 等待到期或连接断开不取消 Run，也不延长模型超时或运行预算；使用原 run_id 查询/SSE，网络重试保持原 Idempotency-Key 和请求体。

MySQL 是事实源。Flyway 自动执行兼容 5.7 的迁移，不修改已应用迁移。Worker 先持久化模型尝试和预算，再请求供应商；租约丢失的发出中请求记为 unknown。60 秒 DB 租约与 fencing token 防止旧 Worker 提交。恢复后继续时仍累计调用次数。

V7 移除 Session 上的 case_id 列，原始补充信息仍保留在 Run 中。写入按 Action 幂等，未决写入由数据库中的动作状态保护。网络结果未知时先查业务系统，管理核实接口提交最终状态和证据；不能通过取消/重启绕开。数据库事务不会覆盖模型网络等待。Redis 丢失后从数据库重建版本化热快照；新 Run 在 Redis 不可用时返回可重试 503。

定期备份 MySQL、媒体卷和加密密钥，恢复时作为一组处理。Redis 数据可重建，但管理登录会话失效，需要重新登录。首次真实接入前应再以目标部署环境测试 TLS、代理、备份恢复和业务系统幂等，当前验收范围是本机 Docker。

## 本地断点调试

`./scripts/dev.sh` 使用同一组本机数据库和 Redis，在 8080 启动 jar，JDWP 只监听 `127.0.0.1:5005`。先停止 Docker 应用避免端口与 Worker 并用，再从 IDE 以 Remote JVM 连接 5005。运行前用 `build.sh` 构建最新 jar；前端单独开发可执行 `npm run dev --prefix iris-console`，Vite 已配置后端代理。

测试日志、模型调用证据和页面 trace 可包含业务测试数据，应按私有调试材料保存。供应商 Key 不进入请求快照；媒体 data URI 在轨迹中只保留摘要，原图/音频位于媒体卷。没有记录供应商隐藏推理。

## 已明确的首版范围

文件 ASR、文本/图片输入、Java/HTTPS/caller 工具、声明式 Skill、配置版本、SSE UI、记录回放已交付。实时 ASR/视频、MCP、隔离脚本、网络文件服务适配仍是扩展项。长历史采用摘录和回读，达到无法压缩的上限时明确停止；费用数据取供应商用量，未报告金额不会虚构估价。

## 受信媒体登记

开发脚本只读挂载 `.run/media-registry` 至 `/run/media-registry`。调用方仅传资源 ID，不能传本地路径或下载 URL。运维/文件服务为资源 `asset-001` 写入 `asset-001.bin` 与 `asset-001.json`，清单格式：

```json
{"app_id":"app_bootstrap","filename":"manual.txt","mime_type":"text/plain","size_bytes":123,"sha256":"文件内容的 SHA-256"}
```

通过 `POST /api/v1/media/registrations` 提交 `{"provider":"local-registry","resource_id":"asset-001"}`。服务验证归属、摘要和类型，将文件复制到 Iris 持久化卷并保存来源；应用之后使用返回的 resource_ref。文件服务应使用不可变资源 ID，挂载目录仅允许运维或受信服务写入。未配置目录的部署会明确拒绝登记。Compose 如需该能力，增加自己的只读挂载和 `IRIS_MEDIA_REGISTRY_DIR` 环境变量。

`POST /admin/v1/sessions` 可为指定应用与 Agent 预创建空会话，不运行模型；首次实际消息仍走公共 runs 接口。

私有 Chat/视觉与文件 ASR 的协议和实际参数见 [私有模型接入](private-model-and-tool-context.md)。线上部署的模型、ASR、护栏应统一选择批准的内网服务；通用适配不会自动保证客户的数据驻留。原始视频不处理，MCP 与 QMS 功能由已有平台负责。

## 知识库依赖

完整部署由 Iris、MySQL 和 Redis 组成。Iris 进程内运行 Lucene，开发卷为 `iris-dev-lucene`，Compose 卷为 `lucene-data`。不同实例必须使用各自可写的目录。备份 MySQL 时包含文档原文、分段、权限、模型版本和向量，恢复数据库后使用空索引目录重新同步。MySQL 需要 `max_allowed_packet=64M`。Embedding 和可选 rerank 需分别发布模型配置并加入端点允许列表。从 V7 或更早版本升级时，请提前备份数据库并准备[重新上传资料](knowledge.md#重新上传资料)。

## 专项调试命令

在仓库根目录按需选择命令。首次安装可用 `IRIS_DEEPSEEK_KEY_FILE` 指向含供应商 Key 的私有文件。`setup.sh` 仅在显式指定该路径且尚未配置密钥时读取文件。应用容器以 UID 1000 运行，需能读取挂载的密钥文件。Dockerfile 使用构建好的 jar，单独执行镜像构建前需先打包。

浏览器测试首次运行前，执行 `source scripts/env.sh`，在 `iris-console` 下运行 `npx playwright install chromium` 并准备 Linux 共享库。依赖完整示例集的开发测试需在独立测试环境先运行 `python3 scripts/publish-example-configs.py`，该命令会发布示例并切换工作空间默认模型。以下命令会使用本机服务或改变测试环境，运行前确认目标实例，按[贡献指南](../CONTRIBUTING.md)清理测试数据。

| 命令 | 用途与影响 |
| --- | --- |
| `./scripts/check.sh` | 构建、镜像、API 集成与浏览器检查，涉及本机开发服务 |
| `./scripts/test-fixtures.sh` | 下载 Ubuntu 软件包并合成语音样本 |
| `python3 scripts/recovery-tests.py` | 中断和重启开发容器验证恢复，先排空任务，勿与其他测试并行 |
| `python3 scripts/verify-dialogue-memory.py` | 根据已有的对话测试记录复查恢复后的记忆 |

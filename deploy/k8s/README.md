# Iris · Kubernetes 部署

**首次启动只需手填 5 项连接参数。** Redis 需要密码时再填 1 项。下文适用于 `iris:0.1.4`（Linux amd64），复用现有 MySQL 5.7 和 Redis。已准备好镜像和数据库时，直接看第 3 节。

**从 0.1.3 或 0.1.2 升级到 0.1.4**。排空任务，停止旧实例写入，备份 MySQL 和数据卷。保留原有 Secret（尤其是 `IRIS_ENCRYPTION_KEY`）、版本开关及数据卷。更新镜像为 `registry.example.com/your-org/iris:0.1.4`，使用模板中的 Recreate 策略。无需额外 SQL 或环境变量，勿重新导入初始化 SQL。

新租户的环境默认为 `default`，旧请求中的 `test` 仍兼容为 `default`。环境名只用于区分数据和配置。`default`、`prod` 和自定义环境执行规则一致，无需为真实接入改名。模型由 Agent 配置决定，配置为 Mock 的模型仍返回模拟内容。

**升级后请注意真实写入。** 业务 API 和工作台默认按配置执行工具，可能写入业务系统。由接入应用执行的工具需要应用认领并回传结果。工作台若需手动模拟，请在新会话首次发送前勾选「模拟业务工具」。此时 HTTP、Java 业务工具和接入应用工具均暂停，等待手动填写模拟结果。模型和知识库仍按配置调用，可能产生费用。会话创建后不能切换执行方式，旧记录中的 `sandbox` 标记不允许手动模拟。

首次启动时，服务会在同一个事务中把各租户原有的 `test` 环境及关联数据改为 `default`，同步重新加密模型密钥。租户标识、应用 Key 和已有运行记录的模式保持原值，`prod` 和其他自定义环境不迁移。遇到目标环境数据冲突或密钥校验失败，事务回滚，服务停止启动。修复原因后再重试。升级成功后若要退回旧版，请先停止写入，配套恢复升级前的数据库备份和原镜像。

**0.1.3 起的控制台删除功能**

- 配置详情可删除整项配置，在「版本记录与接入标识」中可单独删除草稿和历史版本。当前发布版本、仍被引用的资源和平台默认设置受到保护。
- 应用需先停用，密钥需先撤销。工作台的历史会话支持一次删除最多 50 个调试会话。测试执行记录可在报告中删除，再删除用例。删除报告仅联动清理能确认归属的独立测试会话，保留回放来源和已继续使用的会话。
- 工作台的「附件管理」可删除未被引用的附件。新增的控制台临时上传满 24 小时且无引用时自动清理。旧附件和业务 API 上传不参与定时清理。
- 删除不可撤销。系统保留审计、用量和防止重复执行所需的幂等标记。回退镜像无法还原已删除的数据。

**从 0.1.1 升级**时，保留现有配置和卷，排空任务后更新镜像即可。数据库结构不变。百炼等公网 HTTPS 模型可直接在控制台填入基础地址和 API Key。

**从 0.1.0 升级**时，先备份数据库和原有 Secret。手工建库的环境只需在原库执行一次 [模型密钥建表 SQL](../../iris-storage-jdbc/src/main/resources/db/migration/V12__model_credentials.sql)。不要重复导入初始化 SQL。保留原来的 `IRIS_ENCRYPTION_KEY`、版本类型、开关和卷，排空任务后更新镜像。回退到旧镜像前，需要先将使用控制台密钥的模型切回可用的部署端引用。旧镜像无法读取新密钥。

## 1. 准备镜像

镜像已在仓库时跳过本节。需要离线导入时，在可访问企业镜像仓库的机器上执行。将镜像压缩包和同名校验文件放在一起，把仓库地址改成实际值。如果平台直接接收 Docker 归档，可以直接上传镜像文件。

```bash
sha256sum -c iris-0.1.4-linux-amd64.tar.gz.sha256
docker load -i iris-0.1.4-linux-amd64.tar.gz
repo=registry.example.com/your-org/iris
docker tag iris:0.1.4 "$repo:0.1.4"
docker push "$repo:0.1.4"
```

镜像包含控制台、Java 运行时和服务程序，不含数据库、Redis、密钥、已发布业务配置或客户数据。不要覆盖镜像的启动命令。镜像内入口负责校验并读取环境变量。

## 2. 初始化外部服务

- **MySQL**。首次部署选一个独立空库，字符集 utf8mb4，建议 `max_allowed_packet` 至少 64 MB。仅执行一次 `iris-init.sql`，应有 32 张表及默认租户。已导入同版 SQL 则跳过。运行账号只需该库的 SELECT、INSERT、UPDATE、DELETE。镜像关闭 Flyway，后续升级由 DBA 核对结构差异。
- **Redis**。设置 Pod 可达的单节点或兼容代理地址，使用独立逻辑库，支持 Streams 和 Lua。无需清库。模板未配置原生 Redis Cluster 或 Sentinel。
- **网络**。放通 Pod 到数据库、Redis 和批准的模型端点。建议使用服务 DNS 名。容器内的 localhost 只指向本 Pod。

## 3. 填写 5 项连接参数

首次安装在模板目录执行 `bash init-env.sh`。脚本用 OpenSSL 生成权限为 600 的 `iris.env`。编辑这个文件开头的 5 项，以下地址和库号仅为示例。每行填写 `名称=值`，不加 export、引号或行尾注释。

```dotenv
IRIS_MYSQL_URL=jdbc:mysql://mysql.internal:3306/iris?characterEncoding=UTF-8&serverTimezone=UTC
IRIS_MYSQL_USER=iris_app
IRIS_MYSQL_PASSWORD=替换为数据库密码
IRIS_REDIS_HOST=redis.internal
IRIS_REDIS_DATABASE=7
```

`IRIS_REDIS_DATABASE` 必须指定。若使用已分配的 0 号库，填 `0`，不要留空。Redis 需要密码时，在文件里取消 `#IRIS_REDIS_PASSWORD=` 行的注释并填值。

### 自动生成和预填的 6 项

使用脚本时保留下列内容即可。若在 K8s 控制台录入，可直接导入完整的 `iris.env`。只录入上面的 5 项会缺少密钥和部署设置。已有实例更新时沿用原来的密钥、版本、开关和存储路径，不要重新初始化。

| 变量 | 来源和用途 |
|---|---|
| IRIS_ADMIN_PASSWORD | 自动生成，默认租户 default 的 admin 登录密码 |
| IRIS_ENCRYPTION_KEY | 自动生成，加密主密钥，随数据库备份并跨版本保留 |
| IRIS_BOOTSTRAP_API_KEY | 自动生成，初始化应用的 Key，业务后端单独签发 Key |
| IRIS_MULTI_TENANT | 预填 true，以便创建生产租户。轻量版默认关闭多租户 |
| IRIS_MEDIA_DIR | 预填 /data/media，使用清单挂载的 PVC。镜像默认 /app/media |
| IRIS_KNOWLEDGE_INDEX_DIR | 预填 /data/knowledge-index，使用同一 PVC。镜像默认 /app/knowledge-index |

### 按需追加的变量

其余设置已从模板中省略。使用默认端口和普通密码认证时，无需填写 Redis 用户名、端口或 TLS 开关。

| 场景 | 设置 |
|---|---|
| Redis 非标准端口、ACL 或 TLS | 分别追加 `IRIS_REDIS_PORT`（默认 6379）、`IRIS_REDIS_USERNAME`（默认空）、`IRIS_REDIS_TLS`（默认 false） |
| 选择版本及组织功能 | `IRIS_EDITION` 默认 lite，轻量版 `IRIS_ORGANIZATION` 默认 false。企业版填 enterprise，自动启用组织功能 |
| 自定义模型或工具 | OpenAI 兼容模型使用内网、HTTP 或部署端密钥引用时，在 `IRIS_MODEL_ALLOWED_ENDPOINTS` 填写完整基础 URL。工具主机名填在 `IRIS_TOOL_ALLOWED_HOSTS`。多项用英文逗号分隔 |
| 其他内置默认值 | HTTPS 管理登录 `IRIS_SECURE_COOKIE=true`，自动迁移 `SPRING_FLYWAY_ENABLED=false`，HTTP 等待 `IRIS_RUN_WAIT_SECONDS=60`，服务端口 `IRIS_PORT=8080` |

**直接填写模型 API Key**。登录目标租户，打开「系统管理 → 模型服务」，选择 DeepSeek Flash。已发布的模型先点「新建版本」，在表单中粘贴 API Key，点击「保存并发布」，再点「探测连接」验证凭据。也可先保存草稿并探测，确认后再发布。发布时只校验配置，未调用服务商。无需新增环境变量或重启 Pod。密钥由现有 `IRIS_ENCRYPTION_KEY` 加密后存入 MySQL，保存后不可查看。新版本留空沿用当前密钥，更换供应商或 API 地址时应重新填写。旧版本保留原密钥。请使用 HTTPS，避免网关记录管理接口请求正文。

**可选的部署端密钥引用**。需要由运维统一管理凭据时，展开表单的「高级设置」。例如租户数字 ID 为 2，模型配置的 `secret_ref` 为 `deepseek-api-key`，就添加 `IRIS_SECRET_2__DEEPSEEK_API_KEY=实际密钥`。数字后有两个下划线。默认租户 ID 为 1。其他引用同理，使用小写字母、数字及连字符，例如 `bailian-key` 对应 `IRIS_SECRET_2__BAILIAN_KEY`。不要把租户名称当作数字 ID。未配置的可选引用整行省略。引用不跨租户共享。入口将这些值按原有租户目录规则写入 /tmp 内存卷，文件权限 600。OIDC 启用时另设 `IRIS_OIDC_CLIENT_SECRET` 与对应的 OIDC 参数。

## 4. 创建工作负载

已有平台可以直接按下表填写，也可用随包的 `iris.yaml`。替换其中的镜像仓库地址。私有仓库按集群配置拉取凭据。混合架构集群需调度到 amd64 节点。

| 设置 | 值 |
|---|---|
| 端口与入口 | TCP 8080，ClusterIP Service 名为 iris，保持镜像默认 ENTRYPOINT |
| 副本与更新 | 1 个副本，Recreate。媒体和 Lucene 索引在本地卷，避免并发挂载同一索引 |
| 安全上下文 | UID / GID / fsGroup 均为 1000，根文件系统只读 |
| 存储 | /data 挂载可写 PVC，样例为 20 Gi、ReadWriteOnce，按实际容量和 StorageClass 调整。/tmp 使用内存 emptyDir，样例 256 Mi |
| 资源起点 | 请求 0.5 核 / 1 Gi，上限 2 核 / 3 Gi，按并发和文档规模调整 |
| 启动及存活 | HTTP GET /actuator/health/liveness |
| 就绪 | HTTP GET /actuator/health/readiness，包含 MySQL 和 Redis 可用性 |
| 环境变量 | 从名为 iris-env 的 Secret 通过 envFrom 注入。关闭 Service Links，防止同名服务自动生成的 IRIS_PORT 干扰端口 |

确认 kubectl 上下文和目标命名空间。下例假定命名空间 `iris` 已存在。所有操作需使用同一个命名空间。请限制对 Secret 的读取权限，勿把生成的 iris.env 提交到 Git。

```bash
set -o pipefail
kubectl config current-context
ns=iris
kubectl -n "$ns" create secret generic iris-env --from-env-file=iris.env \
  --dry-run=client -o yaml | kubectl -n "$ns" apply --server-side -f -
kubectl -n "$ns" apply -f iris.yaml
kubectl -n "$ns" rollout status deployment/iris --timeout=6m
kubectl -n "$ns" get pods -l app.kubernetes.io/name=iris
kubectl -n "$ns" get pvc iris-data
kubectl -n "$ns" get svc iris
```

修改 Secret 后重新执行创建 Secret 的命令。先暂停新消息并排空任务，核实未决业务写入，然后执行 `kubectl -n "$ns" rollout restart deployment/iris`。重新确认 rollout 状态。单副本替换会短暂停机，重启后检查健康、已发布配置、媒体和业务记录。参考 [Kubernetes 的 Secret 环境变量说明](https://kubernetes.io/docs/tasks/inject-data-application/distribute-credentials-secure/)。

## 5. 登录与业务接入

- 使用已有 HTTPS Ingress 或网关，保留 Host、外部协议和完整路径，转发到 `iris:8080`。只允许受信代理设置转发头。限制 `/console/` 和 `/admin/v1/` 仅供运维访问。探针留在集群内。业务后端只需访问 `/api/v1/`。SSE 关闭代理缓冲，长请求读超时建议 360 秒。
- 在 `https://你的域名/console/` 以 default / admin 和 IRIS_ADMIN_PASSWORD 登录。新装时在「系统管理 → 成员与权限」创建目标生产租户（如 acme），环境填 prod。记录实际数字 ID，在该租户设置模型凭据、发布真实模型和 Agent。初始化仅创建示例资源。
- 在「系统管理 → 应用与密钥」为业务应用单独签发 Key，授权目标 Agent 及 `runs:read`、`runs:write`。绑定知识库时另授 `knowledge:read` 并加入知识库允许名单。写工具或 caller 需 `tools:execute`。正式联调调用 `POST /api/v1/runs`。
- 监控就绪状态、队列、存储和额度。分别备份 MySQL、媒体卷、Secret 及部署配置。回滚时确保旧镜像兼容当前数据库结构。保留 PVC，勿重新导入初始化 SQL。

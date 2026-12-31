# Spring 主后端与 MySQL 账号运维

浏览器和 Cloudflare Tunnel 的 HTTP 源站均应连接 Spring 公共端口。默认端口为 8000。Spring 托管 Vue 构建，处理 `/auth/*`、`/v1/admin/users*`、`/v1/admin/operations/*`、`/v1/me/*` 并转发业务请求。内部 Python 服务、账号目录、指标端点、MySQL、Redis、PostgreSQL、RabbitMQ 和 Milvus 仅供服务器内部访问。

已使用 Spring 账号的部署直接升级到 Flyway V5、Alembic `0023_platform_outbox`。发布步骤、频率与容量配置、可选 RabbitMQ 接入、监控端口和死信处理见[平台服务运维](platform-services.md)。不要重跑旧账号导入流程。

## 服务与数据

| 服务 | 本机端口 | 数据职责 |
| --- | --- | --- |
| storeagent-api | 8000 | Java 21 / Spring Boot，登录、用户管理、同源入口与 SSE 转发 |
| storeagent-engine | 18083 | FastAPI，Thread、Run、Checkpoint、Event、文档与检索 |
| storeagent-reranker | 127.0.0.1:8091 | 使用服务器 GPU 为已召回的知识库片段打分 |
| Spring 内部账号目录 | 18120 | 后台任务按不可变账号 ID 复查当前角色和启用状态 |
| storeagent-mysql | 3306 | MySQL 8.4，账号、密码哈希、角色、会话和管理审计 |
| storeagent-indexing、storeagent-evaluation | 无公共端口 | 处理持久化任务，沿用 PostgreSQL、Redis 和 Milvus |

管理员登录后从侧栏进入“用户管理”，可搜索账号、变更角色、停用或启用账号、重置密码。停用、改角色和重置密码都会撤销该账号会话。系统拒绝管理员停用或降级自己，且保持至少一个有效管理员。用户注册沿用现有页面和管理员邀请码配置。

## Windows 服务器

后续版本发布到这台 Windows 服务器，公网入口为 [store.wdp.codes](https://store.wdp.codes/)。发布后用未登录的浏览器打开首页，确认能看到“登录知识助手”表单，并检查同域名的 `/health/ready` 返回 HTTP 200 且 `status` 为 `ready`。

工作区为 `E:\StoreAgent`。运行服务位于 Ubuntu-22.04 的 systemd 中。服务器的 SSH 本地转发仍可映射 Windows 侧的 `127.0.0.1:8000`。在 WSL 下检查服务或重启已构建的入口：

```bash
cd /mnt/e/StoreAgent
systemctl is-active storeagent-api storeagent-engine storeagent-indexing storeagent-evaluation storeagent-mysql storeagent-reranker
curl --fail http://127.0.0.1:8000/health/ready
sudo systemctl restart storeagent-api
```

重新构建 Java 使用 Java 21 与 Maven。构建前端使用 Node 22 和锁定的 npm 依赖。完成两端构建后重启对应服务。

```bash
export JAVA_HOME=/opt/storeagent-jdk21
export PATH="$JAVA_HOME/bin:/opt/storeagent-maven/bin:/opt/node-v22.23.5-linux-x64/bin:$PATH"
mvn -B -f identity/pom.xml clean verify
(cd frontend && npm ci && npm run build:check)
```

运行环境由 `/etc/storeagent-identity/live.java.env` 与 `live.engine.env` 分别注入。JVM 需要 `IDENTITY_JDBC_URL`、`IDENTITY_DB_USER`、`IDENTITY_DB_PASSWORD`、`ACCESS_SIGNING_KEY`、`ENGINE_SIGNING_KEY`、`DIRECTORY_KEY`、`DIRECTORY_PORT`、`ENGINE_PORT`、`FRONTEND_DIST`、`REDIS_URL` 和 `RATE_LIMIT_HMAC_KEY`。公开令牌、内部令牌、限流与账号目录各用独立随机密钥。Python 共享内部签名密钥和账号目录配置，仅在 MySQL 持有账号 credential。正式 HTTPS 域名接入时同步设置对应的精确 Origin 和 Secure Cookie。限流按直接对端计费，隧道和端口转发中的多个用户可能共用 IP 配额。

### 本地 GPU 重排

知识库检索使用服务器的 `storeagent-reranker`。模型文件位于 `E:\StoreAgent\.deployment\models\bge-reranker-v2-m3`。GTX 1060 使用独立环境 `/opt/storeagent-reranker-pascal` 中的 PyTorch 2.7.1+cu118 和 Transformers 4.57.6。模型版本和 HTTP 协议见[本地 GPU Reranker](multihop-rag-benchmark.md#本地-gpu-reranker)。

引擎与评测 Worker 启动时会拉起重排服务。`live.engine.env` 中的 `RERANK_BINDING_HOST` 指向 `http://127.0.0.1:8091`。systemd 从 `/etc/storeagent-identity/rerank-credential.env` 向服务端和调用方注入同一个 `RERANK_API_KEY`，该文件由 root 持有，权限为 `0600`。

在服务器的 WSL 中运行 `curl -fsS http://127.0.0.1:8091/health`，确认 `ready=true`、`device=cuda`。公共入口的 `/health/ready` 应显示 `provider_runtime.rerank.enabled=true`。要确认某次知识库检索实际调用了模型，检查该次 RAG Trace 的 `rerank_applied=true` 和 `rerank_fallback_applied=false`。

## 首次迁移与恢复

### 模型连接的密钥与验收

模型连接由 PostgreSQL 迁移 `0022_model_connections` 引入，当前版本应继续升级到 head。Windows 自托管环境的引擎与 Worker 通过 systemd 的 `EnvironmentFile=/etc/storeagent-identity/model-credentials.env` 加载 `MODEL_CREDENTIAL_KEY`。首次安装使用密码学随机生成的 32 字节独立密钥，按 URL-safe Base64 编码，文件仅允许 root 读写。将密钥纳入独立受保护的备份，随业务数据库配套恢复。重新生成密钥会使原有密文无法解密。直接运行在线评测的进程也须从受保护的部署环境加载相同密钥。

从两个账号的「我的模型」分别检查配置，确认保存时仅返回地址、模型名与配置状态。普通账号访问评测连接接口应返回 403。管理员在「模型中心」维护评测裁判连接；移除个人或评测连接会撤销对应范围内的全部历史 Key。

### 账号迁移

1. 等待进行中的 Run、索引与评估任务结束，暂停公共入口、两个 Worker 和旧会话清理定时器。保留源数据库、应用版本、环境文件和静态资源。用 `pg_dump -Fc` 做一致备份，用 `pg_restore --exit-on-error` 还原到独立的 `storeagent_identity_live_<批次>` 业务数据库。
2. 为账号建立专用 MySQL schema 与只管理该 schema 的应用账号。`compose.identity.yml` 要求配置独立数据卷 `ACCOUNT_MYSQL_DATA` 和 root 密钥文件路径 `ACCOUNT_MYSQL_ROOT_FILE`。MySQL 与 PostgreSQL 的数据库用户各自独立。
3. 对还原的 0019 数据库运行 `java -jar identity/target/identity-1.0.0.jar import-accounts`。通过运行环境注入只在迁移时使用的 `MIGRATION_JDBC_URL`、`MIGRATION_DB_USER`、`MIGRATION_DB_PASSWORD` 和与还原库相符的 `MIGRATION_COPY_NAME`。导入器按行比对账号 ID、用户名、角色、原密码哈希、会话哈希和时间戳，校验后写迁移凭据。空白安装可使用 `java -jar ... schema` 初始化 Flyway 表。
4. 将 Python 的 `DATABASE_URL` 指向还原库，在该库运行 `python -m alembic upgrade head`。0020 验证导入凭据并保留 PostgreSQL 的账号归属引用。逐表核对业务行和拥有者、启动各服务，验证登录、禁止普通用户管理账号、旧会话轮换、对话及知识库，再开放入口。
5. 此次发布的切换前 PostgreSQL 备份与服务定义存放在 `/srv/storeagent-persistence/identity-backups/`。开放入口前若验收失败，可恢复切换前服务、配置、前端和源数据库。一旦有新写入，先冻结两个存储并保留新数据，再做增量对账或向前修复。日常恢复点须成套覆盖 MySQL、业务 PostgreSQL、文档卷与 Milvus 存储。


## 个人知识库与管理员评测

0021 迁移将知识库名称约束调整为 Tenant、账号 ID 和库名的组合。它保留现有知识库、文档版本、向量索引和归属，并为已有业务账号补齐默认库。新账号首次访问业务服务时，身份引用和个人库在同一事务中建立。

发布前暂停入口和发布任务，备份业务 PostgreSQL 并核对文档与知识库的 owner_id。完成 Alembic 升级后，用两个普通账号验证同名文件、任务详情、删除和问答隔离。管理员和普通用户的聊天都只检索自己的库。评估工作台与评测 API 仅向管理员开放，评测使用创建者的资料。受控命令行实时评测需提供 `--owner-id`，运行环境须能访问内部账号目录。两个账号已有同名默认库时，降级会被拒绝；发布后应向前修复以保留个人数据。

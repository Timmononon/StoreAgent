# StoreAgent

知识库优先的 AI Agent 平台，前端名称为「知识助手」。支持文档问答、可恢复执行、
人工确认（HITL）和 RAG 效果评测。Spring Boot 提供网站入口和账号管理，FastAPI 运行 Agent 和知识库服务。

## 核心能力

- **个人知识库**：每个账号独立上传和管理文档。知识库问答结合 Dense + BM25 混合检索、Rerank 和来源引用。
- **可恢复执行**：Thread / Run / Event 持久化，支持流式重连、取消和 HITL 暂停恢复。
- **对话工作台**：登录后可选择「智能对话」或「知识库」，在「历史对话」页面继续已有会话。
- **我的模型**：每个账号可配置自己的 OpenAI 兼容 HTTPS 地址、模型名和 API Key，也可使用平台默认模型。个人 Key 加密保存在服务器，提问和检索到的相关片段会发送至所选模型服务。
- **管理员工具**：管理员可管理用户、访问「能力中心」、配置评测裁判模型并在自己的知识库上运行评测。Run 和评测任务在创建时冻结模型快照。
- **账号与审计**　管理员在「用户管理」里按账号、操作者、动作和时间查操作记录，设置个人提问与上传频率。用户在提问和上传后能看到窗口剩余次数与重置时间。
- **消息与用量**　启用平台事件后，每个人可以查看文档发布或索引最终失败通知，按北京时间查看每天完成、失败、取消的问答数，标记已读并重新鉴权打开文档。每日统计使用按账号和版本隔离的 Redis 缓存，并合并并发查询。见[缓存与压力测试](docs/runbooks/java-performance.md)。
- **运行状态**　管理员可查看主入口、引擎、索引进程、MySQL、Redis、GPU 重排服务的状态，以及提问、重连和上传的连接占用与拒绝次数。

**技术栈**　Java 21 · Spring Boot / Security / Data JPA · MyBatis-Plus · MySQL 8.4 / Flyway · Spring Cloud Stream / RabbitMQ · Resilience4j · Micrometer / Actuator · Python 3.12+ · FastAPI · LangGraph · PostgreSQL · Redis · Milvus · Vue 3 / TypeScript

## 快速启动

需要 Java 21、Maven、Python 3.12+、uv、Node.js 22.12+、npm 10+ 和 Docker Compose。
以下命令在仓库根目录执行，使用 Bash（Windows 建议 WSL）。

### 1. 配置环境

```bash
cp .env.example .env
```

编辑 `.env`：

- 配置 `ARK_API_KEY`、`BASE_URL`、`MODEL`、`FAST_MODEL`、`GRADE_MODEL`、`EVALUATION_MODEL`。
- 为 MySQL 账号库配置 `IDENTITY_JDBC_URL`、`IDENTITY_DB_USER` 和 `IDENTITY_DB_PASSWORD`。使用仓库的 MySQL Compose 时，同时指定持久化目录 `ACCOUNT_MYSQL_DATA` 和 root 密码文件路径 `ACCOUNT_MYSQL_ROOT_FILE`。
- 为 `JWT_SECRET_KEY`、`ACCESS_SIGNING_KEY`、`ENGINE_SIGNING_KEY`、`DIRECTORY_KEY` 和 `RATE_LIMIT_HMAC_KEY` 分别生成至少 32 字符的随机值。个人模型凭据使用独立的 `MODEL_CREDENTIAL_KEY` 加密，取 32 个随机字节并以 URL-safe Base64 编码。
- 首次注册管理员时设置 `ADMIN_INVITE_CODE`；留空将禁用公开管理员注册。
- 多进程部署将 `RATE_LIMIT_BACKEND` 设为 `redis`。站内通知和每日统计默认关闭，启用时需单独部署 RabbitMQ。参考[运行配置、故障排查与恢复](docs/runbooks/platform-services.md)设置各进程，已有账号与文档无需重新导入。

平台模型配置用于首次初始化，之后由管理员在「模型中心」维护。其余配置见 [.env.example](.env.example)。

### 2. 安装与初始化

首次启动时，Compose 会用 BuildKit 从固定版本的上游源码构建 MinIO 和健康检查客户端。请允许构建环境访问 GitHub、Go 模块源和 Docker 镜像源。已有数据卷及端口保持不变。详见[存储启动说明](docs/runbooks/deployment.md#1-校验并启动基础依赖)。

```bash
docker compose -f docker-compose.yml -f compose.identity.yml up -d
uv sync --frozen
mvn -B -f identity/pom.xml package

cd frontend
npm ci
npm run build
cd ..
```

首次安装时，在 MySQL 中创建配置所指的数据库和应用账号，授权该账号管理这个库。已经使用 Spring 账号的实例升级前应备份两套数据库并暂停写入。只有首次从旧版 Python 账号迁移到 MySQL 才需要[离线导入账号](docs/runbooks/spring-identity.md#账号迁移)。以下命令要求将相应的账号库环境变量注入当前进程。

```bash
java -jar identity/target/identity-1.0.0.jar schema
uv run --frozen alembic upgrade head
uv run --frozen python -m backend.tools.registry_cli validate
```

如需 NVIDIA GPU Embedding，安装时使用 `uv sync --locked --extra gpu`，并设置 `EMBEDDING_DEVICE=cuda`。后续 `uv sync` 和 `uv run` 也需携带 `--extra gpu` 以保留 CUDA 依赖。

### 3. 启动应用

```bash
bash scripts/start.sh
```

启动器统一管理 Spring 公共入口、FastAPI 业务引擎、索引 worker 和 RAG 评估 worker。业务引擎与索引 worker 共享持久化的 `UPLOAD_DIR`。

- 应用：[http://127.0.0.1:8000](http://127.0.0.1:8000/)
- API 文档：[http://127.0.0.1:8000/docs](http://127.0.0.1:8000/docs)
- 就绪检查：[http://127.0.0.1:8000/health/ready](http://127.0.0.1:8000/health/ready)

前端开发可另开终端执行 `cd frontend && npm run dev`，访问端口 3000。
生产配置和多进程托管见[部署指南](docs/runbooks/deployment.md)。

## 项目结构

| 目录                      | 内容                                   |
| ------------------------- | -------------------------------------- |
| `identity/`               | Spring 公共入口、MySQL 账号与会话管理  |
| `backend/`                | Agent、RAG、持久运行与后台 worker      |
| `frontend/`               | 前端与管理控制面                       |
| `contracts/`              | 跨端协议与生成类型的 Schema 真源       |
| `evals/rag/`              | 评测数据集、baseline 与质量 Gate       |
| `tests/`、`frontend/e2e/` | 后端测试与浏览器回归                   |
| `docs/`                   | 架构决策与运维指南                     |

## 详细文档

- **开发与部署**：[Spring 主后端与 MySQL 账号运维](docs/runbooks/spring-identity.md) · [部署指南](docs/runbooks/deployment.md) · [仓库质量门禁](docs/runbooks/repository-quality-gates.md) · [前端质量门禁](docs/runbooks/frontend-quality-gates.md)
- **知识库与评测**：[索引 worker](docs/runbooks/persistent-indexing-worker.md) · [RAG 评测](evals/rag/README.md) · [MultiHop-RAG 基准](docs/runbooks/multihop-rag-benchmark.md) · [CRUD-RAG 基准](docs/runbooks/crud-rag-benchmark.md)
- **能力配置**：[Skill / Tool](docs/runbooks/skill-tool-registry.md) · [SQL Assistant](docs/runbooks/sql-assistant.md)
- **架构**　[领域术语](CONTEXT.md) · [架构决策](docs/adr/) · [账号、消息与运行状态](docs/adr/0030-platform-governance.md)
- **性能与故障复盘**　[MySQL 查询、入口过载、消息恢复与熔断实测](docs/architecture/java-interview-review.md)

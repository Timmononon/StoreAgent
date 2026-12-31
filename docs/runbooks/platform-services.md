# 账号治理、站内消息和运行状态运维

从仓库根目录执行以下命令。服务部署在同一台主机，公网只指向 Spring 公共端口。分进程部署时按下表注入变量，使用受保护的环境文件或 Secret 管理器。不要把真实凭据写入 Git、命令行参数、截图或问题记录。

## 升级已有 Spring 实例

1. 先在隔离副本验收。备份 MySQL、PostgreSQL、文档卷、向量库和原密钥，记录当前发布版本。暂停公共写入，等待执行中的 Run 与索引、评测任务结束，再停入口、引擎与 Worker。已有 Spring 账号不要运行 `import-accounts`。
2. 在目标机准备 Java 21、Maven、Python 3.12、uv、Node 22 和 npm。在依赖环境中构建。使用 CUDA 的机器将 Python 安装命令改为 `uv sync --locked --extra gpu`，后续使用 `--no-sync` 保留该环境。
3. 为迁移进程注入受控的 `IDENTITY_JDBC_URL`、`IDENTITY_DB_USER`、`IDENTITY_DB_PASSWORD` 和 `DATABASE_URL`。发布包需包含 `contracts/platform_event_v1.json`、迁移、JAR、Python 工程、构建后的前端和原有运行资产。

```bash
uv sync --locked
mvn -B -ntp -f identity/pom.xml verify
(cd frontend && npm ci && npm run build:check)
java -jar identity/target/identity-1.0.0.jar schema
uv run --no-sync alembic upgrade head
uv run --no-sync alembic current
```

4. 确认 Flyway V2 至 V5 成功，Alembic 当前为 `0023_platform_outbox`。即使关闭消息功能也要完成迁移。现有 Run Event 不会转成站内通知。V2、V4 需要创建索引，给大审计表预留维护时间。V5 创建按账号和 Tenant 区分的缓存版本表，已有用量不需要补录。0023 使用 PostgreSQL 并发索引，若中断，应先确认没有相同迁移在运行，再重新执行升级。脚本会检查特定失效索引。
5. 按原[进程启动方式](spring-identity.md)恢复。可选消息功能先启动 RabbitMQ 与 Spring 消费者，再启动引擎与索引进程。使用两个测试账号验收后才恢复公共写入。

```sql
SELECT version, success FROM flyway_schema_history ORDER BY installed_rank;
SHOW INDEX FROM account_admin_events;
```

第一条查询在 MySQL 应看到 1 至 4 均成功。账号、原会话、Thread 与文档归属不重建。新增账号时间按 UTC 写入。旧数据如果有时差，先核对原 JVM 时区与账号导入来源，避免批量平移。

## 入口和账号策略

| 变量或配置 | 默认 | 使用位置和调整方法 |
| --- | --- | --- |
| `ENGINE_MAX_RUN_CREATES` | 20 | Spring 单实例新建问答，含普通与流式创建 |
| `ENGINE_MAX_RECONNECTS` | 10 | Spring 单实例观察重连，与新建分开 |
| `ENGINE_MAX_UPLOADS` | 3 | Spring 单实例上传连接 |
| `ENGINE_RESPONSE_TIMEOUT` | 90s | Spring 等待响应及响应体空闲超时。应大于正常上传和引擎心跳间隔 |
| `RATE_LIMIT_BACKEND` | 开发环境 memory | 多实例及生产使用 redis，同时设置 `RATE_LIMIT_ENABLED=true`、认证 `REDIS_URL` 和稳定的 `RATE_LIMIT_HMAC_KEY` |
| `RERANKER_HEALTH_PORT` | 0 | Spring 未配置独立重排探测。仅对本机 GPU 服务设置 8091 |
| `METRICS_READ_KEY` | 空 | Spring 独立的只读指标密钥，空值拒绝所有抓取 |

「用户管理 → 管理 → 请求频率」设置每分钟提问 1 至 600 次、每小时上传 1 至 1,000 次。每项留空分别恢复 30 和 10。保存后下一次请求读取该版本，已用次数保留，已有会话不撤销。409 表示表单已过期，重新加载再决定。角色变更、停启账号与密码重置会撤销凭据。用「操作记录」按本地时间、操作者 ID 和动作筛选。

遇到 429 先看 `Retry-After` 的相对秒数与 `RateLimit-Reset` 的 Unix 秒数。503 且 `CAPACITY_EXCEEDED` 表示本进程许可用完，检查慢连接。限流存储不可用也可能返回 503，按错误码检查 Redis。重连只使用原 Run 与游标，避免重发创建请求。未知结果的创建保留原幂等键。

## 可选 RabbitMQ

默认 `PLATFORM_EVENTS_ENABLED=false`。停用期间没有新通知和统计，已经落库的历史仍可读。启用之前的问答不会自动补齐。每套部署使用专用 vhost。多个实例共享同一 vhost、MySQL 账号库和 Tenant。不要让不同环境消费同一个组。

| 进程 | 环境变量 |
| --- | --- |
| Spring、引擎、索引与评测进程 | 一致的 `DEFAULT_TENANT_ID`，启用时统一设置 `PLATFORM_EVENTS_ENABLED=true` |
| Compose 首次初始化 | `PLATFORM_RABBIT_DATA` 指向独立持久目录，`PLATFORM_RABBIT_PASSWORD_FILE` 指向只含密码的一行受保护文件，另设置用户名、端口和 vhost |
| Spring 消费端 | `SPRING_RABBITMQ_HOST=127.0.0.1`、`SPRING_RABBITMQ_PORT=5672`、`SPRING_RABBITMQ_USERNAME`、`SPRING_RABBITMQ_PASSWORD`、`SPRING_RABBITMQ_VIRTUAL_HOST=storeagent` |
| FastAPI 发布端 | 进程变量 `PLATFORM_AMQP_URL`，结构为 `amqp://<user>:<编码后的密码>@127.0.0.1:5672/storeagent`。用户和密码中的保留字符须分别按 URL 规则编码。Worker 不需要 AMQP 连接凭据 |

首次部署使用[独立 Compose 文件](../../compose.platform.yml)，在命令运行前将初始化变量注入当前环境。默认账号与密码文件仅用于空数据目录的引导。已有 broker 应通过其账号管理流程轮换密码，不能只更换文件。生产建议分配仅限专用 vhost 的服务账号。管理端口、数据库和 broker 不加入公网隧道。

```bash
docker compose -p storeagent-platform -f compose.platform.yml config --quiet
docker compose -p storeagent-platform -f compose.platform.yml up -d
docker compose -p storeagent-platform -f compose.platform.yml exec -T platform-rabbitmq rabbitmq-diagnostics -q check_running
docker compose -p storeagent-platform -f compose.platform.yml exec -T platform-rabbitmq rabbitmqctl -q list_bindings -p storeagent source_name destination_name routing_key
docker compose -p storeagent-platform -f compose.platform.yml exec -T platform-rabbitmq rabbitmqctl -q list_queues -p storeagent name consumers messages_ready messages_unacknowledged
```

Spring 启动后，topic exchange `storeagent.platform.v1` 应绑定到持久队列 `storeagent.platform.v1.identity`，三个 routing key 为 `document.published`、`document.failed`、`run.finalized`。主队列的消费者数应大于零。另有 `storeagent.platform.v1.identity.dlq`。单纯收到 broker 的发布确认不意味着 MySQL 已完成消费。

## 排查消息延迟

1. 检查各进程开关、Tenant、vhost、迁移和时钟。索引仍在重试、上传文件与当前发布版本相同，均不应产生新的完成通知。按文档版本、账号和 Run 终态判断是否预期有事件。
2. 在 PostgreSQL 查看积压，不打印 payload。正常投递后 `published_at` 非空。领取后进程中断时，30 秒租约到期才可能重新领取。持续失败时按行退避，最大 60 秒。

```sql
SELECT count(*) AS pending, min(created_at) AS oldest_utc,
       min(next_attempt_at) AS next_due_utc, max(attempts) AS max_attempts
FROM transaction_outbox
WHERE topic='platform_event.v1' AND published_at IS NULL;
```

3. `AMQP_UNROUTABLE` 先查绑定，`AMQP_UNAVAILABLE` 或 `AMQP_TIMEOUT` 查连接、认证、磁盘和服务状态。恢复后观察自动补发。未发送时禁止人工填写 `published_at`。若 PostgreSQL 无积压但主队列增长，检查 Spring 消费者数、连接池、账号外键与 MySQL 事务。
4. 消费写库最多尝试 3 次，失败后进入死信。死信本身无法确认会导致原投递回队，可能反复报错。先恢复死信队列、路由与凭据，再恢复消费。保留原始 Outbox 事实，便于核对。

### 单条重放

仅由一位操作者处理专属 vhost。先解决根因。下面的命令使用当前进程已注入的 `PLATFORM_AMQP_URL`、`DEFAULT_TENANT_ID`，重放另需可只读查询原始 Outbox 的 `DATABASE_URL`。不要把凭据放进命令参数。

```bash
uv run --no-sync python -m scripts.replay_platform_dead_letter
# 仅当上一步显示 PENDING，且已逐条核对归属和故障原因，设置核对过的标识
uv run --no-sync python -m scripts.replay_platform_dead_letter --event-id "$VERIFIED_EVENT_ID"
```

默认检查队头并放回。重放会重新核对队头 ID、Tenant、契约、已确认的唯一源事件和全部业务字段。仅在重新发布得到路由确认后才 ACK 原死信。出现不匹配、未确认或 `SOURCE_NOT_VERIFIED` 时保留原消息。若为 `INVALID_PLATFORM_EVENT`，其内容只剩诊断标记，没有可恢复的业务载荷。记录并排查生产者版本，由管理员在隔离维护窗口核实处理，不要批量清空队列。

`REPLAYED` 代表重新送达 broker。再核对消费者、死信数量与所属账号页面，确认同一条通知没有重复，已读状态没有回退，或该 Run 只计一次。禁止用另一个账号的访问令牌做代查。

## 运行状态、内部指标和外部验证

管理员通过「运行状态」查看。服务探测合并 2 秒内的刷新，入口连接数实时读取。引擎和 GPU 探测固定回环地址，不跟随重定向。各服务探测超时 1.2 秒，最近 4 次中至少 3 次取样且失败率达到 75% 时短路 15 秒，半开仅放行一次。引擎明确返回未就绪时仍可读取其可信 Worker 状态。遇到重排故障，结合单次问答的 `rerank_applied`、`rerank_fallback_applied` 判断实际影响。

仅在需要 Prometheus 时为 Spring 设置独立的随机 `METRICS_READ_KEY`，使用 32 至 256 个无空白可打印 ASCII 字符。通过受保护的凭据文件交给抓取端。下例为 Prometheus 的单个 job，按实际内部目录端口设置，不使用网页账号或 `DIRECTORY_KEY`。

```yaml
scrape_configs:
  - job_name: storeagent-identity
    metrics_path: /internal/metrics/prometheus
    authorization:
      type: Bearer
      credentials_file: /run/secrets/storeagent_metrics
    static_configs:
      - targets: ["127.0.0.1:18120"]
```

检查 `storeagent_proxy_active`、`storeagent_proxy_capacity`、`storeagent_proxy_rejected_total` 及 `storeagent_admin_audit_seconds_bucket`。这些值来自当前进程，重启会重置。公开端口访问内部指标应返回 404。无有效管理员凭据时状态页不可用，MySQL 登录状态无法验证时从主机检查服务。

在源站检查本机，再从独立外网主机执行后两项检查。只检查首页 HTML 和就绪标记，不输出服务配置。公网与回环结果不一致时检查 Tunnel 指向、静态资源和 CDN 缓存规则。仅对带内容哈希的静态资源长期缓存，认证、业务 API 和 SSE 避免缓存。

```bash
curl -fsS --max-time 5 http://127.0.0.1:8000/health/live
curl -fsS --max-time 8 https://store.wdp.codes/ | grep -q 'id="app"'
curl -fsS --max-time 8 https://store.wdp.codes/health/ready | python -c 'import json,sys; assert json.load(sys.stdin)["status"]=="ready"'
```

## 恢复边界

如果消息链路出现问题，优先恢复 broker 和消费者。若必须停采，先停止新增工作，等待待发布、主队列和死信处理完，再同步关闭所有相关进程的开关。停采期间不会自动回填。不要仅降级单套数据库。0023 拒绝在有未确认平台事件时降级。已有新写入时以一致备份和增量对账为前提，优先采用向前修复。保留审计与已读记录，避免在运行时增加临时双写路径。

## 隔离验证

个人用量的 Redis、并发、JFR 和 k6 验证见[单机性能验证](java-performance.md)。MySQL 第 5 版迁移只增加缓存版本，已入库的统计仍从原表读取。

只在可丢弃的测试环境使用以下开关。命令在仓库根目录的 Bash 中运行。测试数据包含注册账号与会话，Rabbit 测试会主动撤销、重建独立 vhost 内的测试死信队列，严禁共用生产资源。

- Java 测试需要 `IDENTITY_JDBC_URL` 指向回环 MySQL 的 `127.0.0.1:3306/storeagent_identity_test`，连接时区为 UTC，另设测试专用的库账号、密码、访问令牌密钥、内部委托密钥、限流密钥、目录密钥、引擎和目录端口、前端目录及认证的 `REDIS_URL`。测试基准需要 Flyway V5 已应用。测试启动不依赖真实模型。运行前不要将生产环境文件加载到当前进程。
- Java 消息测试须设置 `SPRING_RABBITMQ_HOST=127.0.0.1`、实际端口、测试用户名和密码。创建单独、无其他消费者和积压的 vhost `storeagent_projection_test` 并将访问权限授予测试账号。
- Python 集成测试需要显式的回环地址、端口和凭据。将 `TEST_PLATFORM_DATABASE_URL` 指向 `supermew_ci` 或 `storeagent_test`，将 `TEST_PLATFORM_REDIS_URL` 指向独立实例的数据库 2，将 `TEST_PLATFORM_AMQP_URL` 指向另一个无其他绑定的 vhost `engine` 或 `storeagent_test`。不要指向 Java 测试的 vhost。
- 使用 Linux 或 WSL 运行完整 Python 测试。前端测试见[前端质量门禁](frontend-quality-gates.md)。

```bash
mvn -B -ntp -f identity/pom.xml "-Dtest=MySqlSessionTest" test
SPRING_RABBITMQ_VIRTUAL_HOST=storeagent_projection_test \
STOREAGENT_RABBIT_TEST=isolated \
STOREAGENT_AUDIT_BENCHMARK=true \
STOREAGENT_PROXY_BENCHMARK=true \
STOREAGENT_PROBE_BENCHMARK=true \
mvn -B -ntp -f identity/pom.xml clean verify
uv run --no-sync pytest -q -rs tests/test_platform_*.py tests/test_identity_boundary.py tests/test_rate_limit_http.py
uv run --no-sync python -m scripts.benchmark_platform_outbox --run --samples 100
```

检查 Maven 和 pytest 实际跳过的数量。故障注入会故意制造拒绝、断开连接、不可路由和死信，判断依据是测试最终断言及数据库和队列状态。另用两个合成账号实测操作记录、频率修改、SSE 重放、通知鉴权和统计隔离。测量方法与样本见[实测复盘](../architecture/java-interview-review.md)。

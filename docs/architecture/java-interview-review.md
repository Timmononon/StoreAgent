# StoreAgent 实测与故障复盘

本轮从 `7a8f777` 开始。这里区分开发时实际发生的问题、隔离环境中的故障演练和本机基准。没有线上流量或生产可用性数据。复述性能时应同时说明数据规模、分位数、请求边界和代价。

## 面试怎么讲

**项目介绍，约半分钟**　StoreAgent 是一个多用户知识库问答平台。Spring Boot 负责账号、权限和公共入口，Python 负责检索与可恢复的问答执行。这个版本解决了三个问题。管理员可以追溯账号变更，慢上传不会占满提问和重连的入口名额，文档处理结果可以在消息系统恢复后补送给所属用户。主要验证手段是真实数据库并发测试、查询计划对照和消息故障注入。

| 面试官的追问 | 先讲哪个案例 | 能拿出什么证据 |
| --- | --- | --- |
| 为什么加了索引反而慢 | 操作者稀疏，优化器沿时间索引回表筛选 | [MySQL 计划和样本](assets/mysql-audit-100k.txt)中 25,985 行降到 26 行，同时说明写入变慢 |
| 为什么已经有 Redis 还要信号量 | 请求速率和占用连接的时间是两个维度 | [慢上传实验](assets/engine-admission.txt)中 8 个模拟槽位如何分配，断线后如何回收 |
| 如果业务已提交，消息没有确认怎么办 | 分开发送方和消费方的两个中断点 | [发布方租约测试](../../tests/test_platform_integration.py)与[消费方提交后断连测试](../../identity/src/test/java/storeagent/identity/RabbitProjectionTest.java) |
| 探测页会不会让故障更严重 | 合并并发刷新，按依赖熔断，一项故障不影响其他探测 | [两次探测实测](assets/operations-probes.txt)中每个端点从 480 次降到 15 次 |
| 缓存为什么不会把旧结果写回新版本 | 统计投影与版本同事务，读取按已提交版本分组，晚到结果仅能写旧键 | [用量缓存与故障复盘](java-usage-performance.md)的事务回滚、迟到读取和缓存错位实验 |
| JVM 调参到底改变了什么 | 固定最大堆，对照初始堆，按请求量归一化 GC 停顿 | [18 轮 k6 原始汇总](assets/java-usage-load.csv)中的初始堆对照与内存代价 |

**建议先演示一条完整路径**　管理员给测试用户设置每分钟 3 次提问，在「操作记录」查到调整，再切换到普通账号观察剩余次数。接着打开「消息与用量」，解释请求被拒时为何不会增加已结束的问答数。最后展示一次重连或消息恢复的测试证据。面试时把参与的工作、亲自复跑的实验与测试脚本模拟的结果分开说明。

## 先明确哪些行为不能改变

- MySQL 保存账号和管理操作。管理员锁、账号锁、会话撤销和审计处于同一事务。频率变化不撤销会话。
- Spring 的许可代表当前进程正在转发的请求，Redis 代表账号在窗口内的请求次数。连接断开不会取消 Run，重连不会再计为一次提问。
- PostgreSQL 保留文档版本发布、索引失败和 Run 结束的事实。Java 的通知和用量只消费最小事件，重复投递不增加同一笔结果。
- 管理员探测与用户请求分开。探测异常不能引起聊天重发。配置了重排、重排接口可达、某次查询确实执行了重排，是三个不同的判断。

## 开发环境排障

### Docker Desktop 启动失败

本机执行 `docker desktop start` 后报找不到 Docker Desktop 安装注册表项。进程退出，`docker version` 也无法连接 Linux Engine 的命名管道。应用目录仍然存在，启动日志在加载后端程序路径时失败。排查由此停在本机容器引擎层。

为避免变更电脑上的安装和已有数据，在 WSL 中启动独立的 Docker Engine 28.5.2，使用独立 Unix socket、容器数据目录和临时资源。用 `docker info` 确认可访问该引擎。原 Desktop 安装未做修复。这条记录只说明实验环境如何恢复，不作为业务故障案例。

## 1. MySQL 审计记录查询

**问题**　管理员可以按目标账号、操作者、时间、动作筛选。旧表只有自增主键。即使只显示 25 条，按时间倒排也可能扫描整表。我们用第 26 条判断是否还有下一页，避免为了“加载更多”额外做一次总数查询。

**实验条件**　2026-12-31，本机 i7-13650HX，Windows 上的 Temurin 21.0.13.1 与 Maven 3.9.12，MySQL 8.4.13 在本机 WSL 2 的独立容器中。JDBC 单连接，三个 InnoDB 临时表分别模拟 V1、V2、V4 索引。相同的两次账号关联、相同的十万条合成记录，每 10 条记录共用一个时间戳，热点目标占一半，另 1,000 个目标各 50 条，1,000 位操作者各 100 条。每组预热 5 次，再交错执行 60 次。P95 取从小到大第 57 个样本。计时含 JDBC 本地往返和结果集读取，不含 HTTP、鉴权和浏览器渲染。

[完整 927 个耗时样本和 15 份 EXPLAIN ANALYZE](assets/mysql-audit-100k.txt) · [可执行实验](../../identity/src/test/java/storeagent/identity/MySqlAuditBenchmarkTest.java) · [正式查询](../../identity/src/main/java/storeagent/identity/AuditEventMapper.java)

| 查询场景 | 仅主键 P95 | 加目标和时间索引 P95 | 再加操作者索引 P95 | 最终执行计划读取审计行数 |
| --- | ---: | ---: | ---: | ---: |
| 单个普通目标账号 | 20.515 ms | 2.627 ms | 2.120 ms | 26 |
| 60 秒时间段 | 24.439 ms | 1.873 ms | 2.137 ms | 26 |
| 单个操作者 | 21.455 ms | 33.784 ms | 1.730 ms | 26 |
| 热点账号，跳过 40,000 条 | 74.987 ms | 94.989 ms | 99.126 ms | 40,026 |
| 同一页，按上一页末尾的时间和 ID 续查 | 21.781 ms | 1.917 ms | 1.761 ms | 52 |

表中行数取审计表扫描节点的 `actual rows`，不含关联账号的查找。每个查询的每次执行都检查返回 ID 和顺序。深分页还交叉比较了偏移量和游标方案的完整结果。

### 坑一　建立索引后部分查询更慢

先加 `(target_id, created_at, id)` 和 `(created_at, id)`。第一轮操作者查询 P95 从 13.092 ms 升到 22.718 ms。检查执行计划发现 MySQL 为省去排序，按时间倒扫并逐条筛选操作者，读了 25,985 行才凑齐 26 条。随机回表足以抵消扫描更少行的好处。

[Flyway V4](../../identity/src/main/resources/db/migration/V4__admin_actor_history.sql) 增加 `(actor_id, created_at, id)`。复测将三种结构放在同一轮交错对比，出现了表中的 21.455 → 33.784 → 1.730 ms。V4 能从操作者的连续索引区间中逆序取 26 行。面试时比较同一轮数据，并说明电脑负载和数据分布都会改变耗时。

**写入代价**　每张表预热 1 次，再轮换顺序各做 9 批 `INSERT ... SELECT`，每批十万行，中位耗时依次为 201.839、403.761、507.682 ms。最终方案相对只有主键的表约为 2.52 倍。管理写操作相对低频，选用三条索引支持三个筛选入口。临时表批量插入不涵盖生产持久化刷盘开销，不能换算成登录或单次变更的线上延迟。

### 坑二　有索引仍要丢弃四万行

同一套最终索引下，`OFFSET 40000` 的查询读 40,026 行。将上一页末尾的 `(created_at, id)` 放入游标，使用 `created_at < t OR (created_at = t AND id < lastId)` 定位下一页。热点数据的本次计划走全局时间索引，筛选 52 行返回 26 条，P95 从 99.126 ms 降至 1.761 ms。正式接口采用这种续查方式，不能随意跳转第 N 页。相同时间戳的记录由 ID 定序。集成测试在两页之间插入同时间的新数据，验证旧记录不重复、不漏掉。

**复现**　在仓库根目录，先按[账号运维](../runbooks/spring-identity.md)准备专用测试库和测试环境变量。运行以下 PowerShell 命令。基准仅接受 `127.0.0.1:3306/storeagent_identity_test`，在当前 JDBC 会话创建合成数据，断开连接即清理。

```powershell
mvn -B -ntp -f identity/pom.xml "-Dtest=MySqlSessionTest" test
$env:STOREAGENT_AUDIT_BENCHMARK = "true"
try {
  mvn -B -ntp -f identity/pom.xml "-Dtest=MySqlAuditBenchmarkTest" test
} finally {
  Remove-Item Env:STOREAGENT_AUDIT_BENCHMARK
}
```

## 2. 账号并发与审计事务

[MySqlSessionTest](../../identity/src/test/java/storeagent/identity/MySqlSessionTest.java) 使用专用 MySQL，HTTP 层的来源限流在本组测试中用替身隔离。

- 两名管理员同时要求将对方降级。事务先取管理员串行锁，再锁定并重新验证操作者，最后锁目标账号。实测只有一个操作成功，另一个因操作者权限已变化而被拒，两人保留一名管理员且只有一条变更记录。
- 管理员重置密码与用户刷新令牌从同一屏障出发。不论谁先拿到账户锁，旧密码对应的 Access Token 和竞争期间签发的凭据随后都不可用，目标账号有效会话数为 0，对照账号为 1。
- 主动回滚一次同时修改角色和停用账号的事务。回滚前看到两条事件、零个有效会话，回滚后看到零条事件、一个有效会话。正常提交时同一变更只撤销一次凭据。历史 `account_changed` 仍按“账号变更”展示，不能从旧数据推断具体改了哪个字段。
- 频率设置采用独立版本。并发编辑遇到旧版本返回 409。恢复默认值仍保留递增版本，防止老表单在恢复后再次生效。变更不会把用户踢下线。

### 实际缺陷　账号时间比会话早了 8 小时

在东八区开发机上，三个新注册的测试账号与其首条会话的 `TIMESTAMPDIFF(SECOND, ...)` 均为 28,800。数据库连接时区已是 UTC，直接用 JDBC 写入的会话、审计、通知时间也正确。问题只出现在 JPA 写入的 `accounts.created_at`。

应用已经构造了 UTC 的 `LocalDateTime`，Hibernate 再经过旧式时间戳转换，叠加了 JVM 默认时区。将[账号时间字段](../../identity/src/main/java/storeagent/identity/Account.java)指定为 [Hibernate 的 LOCAL_DATE_TIME](https://docs.hibernate.org/orm/6.6/javadocs/org/hibernate/type/SqlTypes.html#LOCAL_DATE_TIME)，用 JDBC 直接读写时区无关的 MySQL `DATETIME(6)`。数据库列不变。历史导入记录和不同时区写入的数据没有统一偏移量，未执行批量平移。

运行 `mvn -B -f identity/pom.xml "-Duser.timezone=Asia/Shanghai" "-Dtest=MySqlSessionTest#accountAndAuditTimestampsShareTheSameUtcClockAsJdbcSessions" test`。修复前 `account_time` 落在测试时间区间外，修复后直接查出的三个字段都在操作的 UTC 起止区间内，JPA 读回值也与数据库一致。另抽查修复后连续四个合成账号，账号与首次会话的实际时间差分别为 2,001、2,000、2,010 和 2,001 微秒。

## 3. 入口过载与断线

**容量和频率回答不同的问题。** Java 的三个 `Semaphore` 分别限制本进程正在转发的提问、重连和上传。拿不到许可时，入口直接返回 503 与 `Retry-After`，不访问引擎。取得许可后，由 Python 在原有业务入口按账号和动作调用 Redis Lua。触及账号频率时返回 429。已转发的请求即使后来校验失败也可能计数。窗口内请求次数不能用作已完成的问答次数。

### 并发实验

[原始样本](assets/engine-admission.txt) · [EngineProxyTest](../../identity/src/test/java/storeagent/identity/EngineProxyTest.java)

使用 JDK 21 回环 HTTP 服务模拟一个只有 8 个共享处理名额的上游。先用 8 个同时发起的慢上传占位，等明确的同步信号后，启动 5 轮预热与 60 轮测量。每轮各发一次上传、提问、重连和取消。对照组把本机上传上限设成此次流量无法打满的 100，实验组设为 3。触发过载的上传在两组都得到 503。这里比较的是拒绝发生在哪一层。

| 观察值 | 上传上限 100 | 上传上限 3 |
| --- | ---: | ---: |
| 初始 8 次上传占用的上游名额 | 8 | 3 |
| 到达上游的上传次数，含预热与初始占位 | 73 | 3 |
| 入口拒绝的上传次数 | 0 | 70 |
| 测量期提问、重连、取消合计成功数 | 0 / 180 | 180 / 180 |
| 上传拒绝延迟 P50 | 1.294 ms | 0.062 ms |
| 上传拒绝延迟 P95 | 2.260 ms | 0.093 ms |

两组释放慢上传后，全部许可均已归还。对照组将拒绝成本留给上游，实验组在转发前挡住了 70 次请求。本实验只计代理方法及回环调用，使用模拟 Servlet 和策略读取，没有发送大文件，也没有模型推理。8 个名额是人为设定的瓶颈。默认 20 / 10 / 3 是部署起点，需根据真实负载和下游能力复核。可在仓库根目录设 `STOREAGENT_PROXY_BENCHMARK=true` 后运行 `mvn -B -ntp -f identity/pom.xml "-Dtest=EngineProxyTest" test`。

### 实际缺陷　上游给了响应头后不再发心跳

**复现**　回环上游发 HTTP 200 和一段 SSE 后阻塞，将响应超时设为 500 ms。此前 3 秒后等待代理结束仍抛出 `TimeoutException`，唯一的重连名额一直不能归还。

**根因与处理**　[Java 21 的 ofInputStream](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpResponse.BodyHandlers.html#ofInputStream()) 在响应头到达时已交付输入流。只给发起请求的步骤设置超时，无法约束后续一直没有数据的读取。[EngineProxy](../../identity/src/main/java/storeagent/identity/EngineProxy.java) 给受限连接增加独立空闲计时，收到任意数据包括心跳后续期。超时关闭上游读取，退出转发作用域时归还许可。已提交的 SSE 直接结束，不伪造终态，不重发提问。

**复测**　`halfOpenStreamAfterHeadersCannotHoardTheLastPermit` 由失败变为通过。另一次真实 Spring → FastAPI → PostgreSQL 联调，分别查看一条失败和一条取消的 Run。完整序列为 1、2、3、4。带 `Last-Event-ID: 1` 后只返回 2、3、4，内容和原序列后缀逐条相同。第 3 条是 `message.completed`，第 4 条才是 Run 终态。

### 账号限流和前端恢复

- 真实 Spring、FastAPI、Redis 7.4.12 联调，两个临时账号共用出口。账号 A 的提问上限 3，连续提交三个故意缺少必填字段的请求，均在路由校验时返回 422，剩余次数为 2、1、0。第 4 次在限流层返回 429，账号 B 首次请求仍剩 29 / 30。同窗口把 A 的上限调到 4，只多放行一次。上传使用另一小时窗口。上述实验验证了真实计数位置，未调用模型。
- [Redis 并发集成测试](../../tests/test_platform_integration.py) 让两个限流实例同时接收同一账号的 32 个请求，共放行 3 个。上限值和策略版本不参与桶的标识，因此调整频率不会清空已用次数。
- 前端注入 429 和 `CAPACITY_EXCEEDED` 后，旧逻辑仍保留待创建记录，输入框一直锁住。现在仅对首次且明确未受理的请求恢复草稿。若此前网络中断导致受理结果未知，仍保留幂等键。
- Vitest 人为延迟首次 Thread 创建，然后从账号 A 切到 B。修复前迟到结果会继续调用 1 次新建聊天流，修复后为 0 次。迟到的 SSE 帧原本会将游标从 0 推到 1，现在保持 0。测试只使用合成账号。这些问题在测试中复现，没有据此推断线上发生过跨账号事件。

## 4. 文档通知与问答用量

**如何解释可靠性**　索引发布或最终失败、问答终结时，Python 在原 PostgreSQL 事务中追加一条小事件。API 进程领取到期事件后释放数据库连接，等待 RabbitMQ 路由与发布确认。Spring Cloud Stream 消费者在 MySQL 事务提交后确认。进程可能在提交后、确认前中断，因此系统允许重复传输，用唯一键约束一次业务结果。

文档通知按租户、账号和事件 ID 去重。用量按租户、账号和 Run ID 去重。按北京时间的终结日期统计完成、失败、取消。首次启用前的历史工作没有自动补录。索引重试中和重复发布相同版本不发完成通知。消息不含文件名、原文、问题、回答、连接配置或凭据。

### PostgreSQL 轮询优化

[基准程序](../../scripts/benchmark_platform_outbox.py) · [样本与计划](assets/postgres-outbox-100k.txt) · [0023 迁移](../../migrations/versions/0023_platform_outbox.py)

在原有 3 个索引之外，增加 `(topic, next_attempt_at, id)` 部分索引，只收录尚未发布且有下次尝试时间的记录。合成 10 万行，9 万条已投递的 Run Event、9,980 条已投递的平台事件、10 条到期、10 条租约中。此时新索引只有 20 条记录，占用 16 KiB。

| 本机操作 | 原 P95 | 增加部分索引后 P95 |
| --- | ---: | ---: |
| 无到期事件的轮询 | 3.2098 ms | 0.6168 ms |
| 加行锁选出一条到期事件 | 4.2157 ms | 0.6403 ms |
| 每批插入 250 条待发事件 | 1.6980 ms | 2.1604 ms |

PostgreSQL 15.20、Python 3.12.15、psycopg 3.3.4。单连接临时表，同事务内各预热 10 次、交错采样 100 次。领取查询原先先取同一主题的 10,000 行，过滤 9,990 行后排序。复测用新索引读取 1 行。领取延迟下降约 84.8%，插入 P95 增加约 27.2%。没有计算真实 WAL、刷盘、跨事务锁争用或消息传输。指定 `TEST_PLATFORM_DATABASE_URL` 为隔离的回环 `supermew_ci` 库后，在仓库根运行 `uv run --no-sync python -m scripts.benchmark_platform_outbox --run --samples 100`。

### 故障演练与现场证据

| 故障注入位置 | 预防或恢复做法 | 实际观察 |
| --- | --- | --- |
| 迁移期间索引并发创建失败 | 检查 PostgreSQL 目录，仅清理本表指定的失效索引，重跑迁移 | 主动制造重复键错误后 `indisvalid=false`，重建后为 true，两条原有 Run Event 保留 |
| 多个投递进程争抢 | 短事务、`FOR UPDATE SKIP LOCKED`、30 秒租约及 attempts 版本条件 | 先锁住首行，两个投递者取得不同记录。过期记录被重新领取后，旧确认无法再修改新租约 |
| 队列路由被移除 | 发布启用 mandatory 和确认，未路由时保留待发送记录并退避 | 文档失败事务仍完成，第一次投递后 `published_at` 为空。恢复路由约 0.91 秒后观察到第二次投递已确认，只有所属账号收到一条通知 |
| 发布确认后、写回前崩溃 | 租约到期补发同一 event_id | 隔离 RabbitMQ 收到两次同标识事件，最终确认完成 |
| 重复投递和消费后断线 | MySQL 唯一键与事务，已读时间只在首次标记时设置 | 重复投递 10 次只保留一条结果。另一次在 MySQL 提交后、ACK 前重置消费者连接，第二次投递后仍为一条，已读状态保留 |
| 连续写库失败 | 由消费端统一重试，共 3 次。失败后确认脱敏死信，修复后单条重放 | 合法事件修复后可以入库，非法事件只留下 `INVALID_PLATFORM_EVENT` |
| 死信队列也不可用 | 没有确认死信时原投递回队 | 主动撤掉专用测试死信队列，出现 `NO_ROUTE`，恢复后第 4 次投递成功 |

对应 [Python 集成测试](../../tests/test_platform_integration.py) 与 [Java 消费者集成测试](../../identity/src/test/java/storeagent/identity/RabbitProjectionTest.java)。上表均为隔离服务故障注入。0.91 秒是单次观测值，退避可达 60 秒，不能承诺固定恢复时间。

**跨端复核**　两个真实测试账号各自通过 Spring → FastAPI 上传一个有效 HTML，返回 202 并进入索引队列。在其中一个 Job 的真实租约上注入最终失败，解除并恢复该消息的队列绑定。本人未读数由 1 变 0，两次标记已读返回相同时间，其他账号尝试操作返回 404。在两条真实 Thread 上，通过正式 Run Repository 模拟成功、失败和取消并重复终结，账号 A 的结果为 1 / 1 / 0，账号 B 为 0 / 0 / 1，管理员查自己为 0 / 0 / 0。该演练没有运行真实大模型或向量索引服务。

### 实际缺陷　消息头白名单仍会泄露到错误日志

测试用唯一标记检查错误日志。写库连续失败、畸形输入、短消息三组场景下，原始 AMQP 头标记出现 3 行，短正文标记出现 1 行。原因是 Binder 的 `sourceData` 仍然持有原始消息。禁用原始来源绑定后，这组标记清零。进一步移除死信队列，又在 `amqp_raw_message` 复现一次原始头泄漏。

修复将处理位置前移到[消息监听容器](../../identity/src/main/java/storeagent/identity/PlatformEventConsumer.java)，在进入 Binder 前重建消息属性，只保留路由、投递标签、重投状态。验证失败时不传播原始异常。相同四组演练中，敏感头、正文和模拟数据库异常标记命中数均为 0。结果只覆盖用例构造的标记，不代表对所有日志渠道的保证。

Python 发布端也做了实际拒绝连接实验。外层已经返回稳定错误码，底层 AMQP 驱动仍在抛错前打印地址。对驱动日志做定向处理后，复测日志从 128 字节的含地址文本变为 63 字节的分类记录，保留 `AMQP_DRIVER_ERROR` 和上层的 `AMQP_UNAVAILABLE`。运维工具对照 PostgreSQL 原始事件后才能重放，未确认的消息仍留在队列。

### 实际缺陷　节点可回应，应用还没就绪

容器冷启动时 `rabbitmq-diagnostics ping` 已成功，随后 `rabbitmqctl list_vhosts` 却提示 Rabbit 应用尚未运行。等启动日志出现服务启动完成后，`rabbitmq-diagnostics check_running` 才给出应用完整就绪的结果。可选 Compose 和验收命令已改用后者。接下来还要检查消费组、绑定和待确认数量，单个探针无法证明端到端已经可用。

## 5. 管理员状态页

**问题**　32 个管理员同时刷新状态，如果每个请求都去探测引擎和 GPU，会在依赖已经变慢时放大其负载。用 2 秒短缓存合并同一轮探测，每次仍实时读取上传、提问和重连的许可占用。各探测有独立的 Spring Cloud CircuitBreaker 和 Resilience4j 超时。

[探测测试](../../identity/src/test/java/storeagent/identity/OperationsServiceTest.java) · [实测数据与复核命令](assets/operations-probes.txt)

32 个虚拟线程同时开始，两个方案交替预热 2 对，再各跑 15 轮，每轮使用新缓存。每种方案 480 个样本。一次直接调用 service，一次走 controller 合并。引擎和 GPU 各自从 480 次实际回环请求降至 15 次，减少 96.875%。第一次 P95 为 26.745 → 3.485 ms。另一次保留 960 个原始耗时的复核为 30.594 → 5.312 ms。HTTP 端点为本机测试桩，MySQL 和 Redis 为模拟对象。该方法级基准不包括登录、浏览器、真实 GPU 和公网延迟。

故障演练连续 3 次让 GPU 返回 503，下一次 GPU 探测被熔断，实际调用为 0，引擎累计仍被调用 4 次。用测试控制切到半开后，一次成功探测恢复。聊天、上传、取消均不经此重试逻辑。实际联调中 FastAPI 存活检查为 200，但嵌入模型未加载，就绪检查为 503。状态页据此补充了具体原因。即使 GPU 端点健康，判断某条问答是否使用了重排仍须查看它的 RAG Trace。

### 隔离环境实操　停止 Redis 会发生什么

先用普通账号和管理员登录，核对两个业务接口和探测结果。仅停止本次实验专用的 Redis 容器，使用仍有效的 Access Token 再发请求，恢复容器后重新检查。全程未重启 Spring 或 FastAPI。

| 观测点 | 正常时 | Redis 停止 | Redis 恢复 |
| --- | --- | --- | --- |
| 经 Spring 转发的 `GET /v1/threads` | 200 | 503，RATE_LIMIT_UNAVAILABLE | 200 |
| Spring 直连的 `GET /v1/me/usage?days=1` | 200 | 503，RATE_LIMIT_UNAVAILABLE | 200 |
| 管理员 `GET /v1/admin/operations/overview` | 200 | 200，Redis 不可用，耗时 1,201 ms | 200，Redis 正常 |
| 普通账号访问管理员状态页 | 403 | 403 | 403 |

限流器不能确认能否放行时拒绝业务请求。状态页保留 MySQL 登录状态和角色检查，同时避开依赖 Redis 的来源计数，避免监控跟着被监控的服务一起失效。此结论需要管理员已登录且 MySQL 仍可验证账号。无法据此推断 Redis 宕机期间可以新登录，也不能把它当作整套服务的可用率。

## 6. 前端体积

Node 24.18.0、Vite 8.1.5，按入口可达的同步 JS 分块去重并分别 gzip。原分支初始 JS 为 75.77 KiB，本轮新增功能后为 78.49 KiB，净增 2.72 KiB。另用 Vite 内存构建，只把用户管理、消息与用量、运行状态改成静态引入，交替构建各 3 次。功能相同的静态引入版为 87,228 B，当前按需加载版为 80,375 B，少 6,853 B，约 7.86%。这组数值只描述首屏脚本体积。

## 7. 哪些结论能复查

本机 Chromium 访问 Spring 托管的正式前端构建，连接隔离 FastAPI、MySQL、PostgreSQL、Redis 和 RabbitMQ。通过真实登录表单进入管理员页面，搜索目标账号、调整请求频率并查看对应的操作记录。普通账号使用另一浏览器上下文，能看到自己 2 次已结束的问答和文档失败通知，能按现有权限打开文档，没有管理入口。公开端口读取内部指标为 404，内部端口配独立凭据返回 200。未连接外部域名、生产数据、真实 GPU 或付费模型。

完整复现从[运行手册](../runbooks/platform-services.md#隔离验证)开始。面试中若需解释为什么限流次数和完成次数不相同、断线如何恢复或消息何时确认，可对照[跨服务流程图](../adr/0030-platform-governance.md#决策)。

## 8. 单实例性能实验

本轮只调整 Java 查询路径和本机并发，在[单机用量查询实测](java-usage-performance.md)中另列两种数据规模、关闭缓存对照、JFR 首轮偏差、GC 停顿和实际故障处理。所有数字来自同机合成负载，不能当作线上容量或模型推理速度。

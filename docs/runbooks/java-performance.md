# 单机用量缓存、并发保护与 JVM 验证

这些步骤只操作一台机器上的一个 Spring 进程。个人中心仍调用 `GET /v1/me/usage?days=7`。上线前在隔离副本运行 Flyway V5。旧统计表不搬迁，没有版本行的账号读取版本 0。所有改动用量的正式写入都经过 `PlatformProjection.project`，不要用临时 SQL 修改运行中的业务数据。

## 配置和故障处理

| Spring 环境变量 | 默认值 | 范围与作用 |
| --- | --- | --- |
| `USAGE_CACHE_ENABLED` | `true` | 设为 `false` 后重启可关闭 Redis 聚合缓存，保留认证、限流、版本查询和并发合并 |
| `USAGE_QUERY_WORKERS` | `4` | 1 至 32，仅供本进程用量查询的后台工作线程数。给登录、管理和消息消费预留 JDBC 连接 |
| `USAGE_QUERY_QUEUE` | `16` | 1 至 256，待处理的不同查询数。已满时返回 503 和 `Retry-After` |
| `USAGE_QUERY_TIMEOUT` | `4s` | 大于零且不超过 30 秒，限制每个请求等待共享任务的时间，不包含登录校验和读取版本。聚合事务另有 3 秒超时 |

同一账号的 1 至 7、8 至 30、31 至 90 天查询分别复用 7、30、90 天结果，返回时按请求裁切。每个缓存键都有进程私有命名空间、Tenant、账号、北京时间的自然日、窗口、采集开关和 MySQL 版本。键名只暴露配置前缀和摘要。重启后重新预热。自然日切换立即使用新键。每日统计中无任何历史时缓存 5 至 9 秒，有历史时保留 45 至 60 秒，实际失效时间随机分散。

1. **用量滞后**　先确认是否开启事件、对应 Run 是否终结、Outbox 是否已发布，按[消息排障](platform-services.md#排查消息延迟)检查队列。在 MySQL 核对入库记录与对应账号版本。投影提交后新请求立即选用新键。旧值由 TTL 回收，无须清库。
2. **聚合缓存异常**　从[内部 Prometheus 端点](platform-services.md#运行状态内部指标和外部验证)查看 `storeagent_usage_cache_total` 的 `result`。命中、未命中、格式异常、读失败和写失败依次为 `hit`、`miss`、`invalid`、`read_error`、`write_error`。格式异常会回源重建。读失败会跳过写回。写失败仍可返回已确认的 SQL 结果。排查 Redis 延迟、键类型和资源上限。必要时暂时关闭可选缓存，修复后再启用。
3. **入口 503**　`RATE_LIMIT_UNAVAILABLE` 表示无法完成强制限流。即使已缓存也拒绝访问。优先恢复 Redis 连接和授权。`CAPACITY_EXCEEDED` 要结合 `storeagent_usage_active`、`storeagent_usage_queued`、`storeagent_usage_pending`、`storeagent_usage_rejected_total`、`storeagent_usage_timeouts_total` 判断。检查 MySQL 慢查询、Hikari 等待和 Redis 时延。等待超时只结束当前请求，不会取消其他等待者。
4. **读取压力**　`storeagent_usage_joined_total` 是加入同一查询的请求数。`storeagent_usage_aggregate_seconds_count` 是真实聚合执行次数。缓存命中数加上合并等待数不能直接当成 Redis 命中数。真实业务仍然要查账号和当前版本。

## 可选 JVM 参数

单机用量查询实验对照了两组 G1 参数。默认启动方式不变。只有在确认进程可用内存足够、并在目标负载下测过 GC 停顿后，再考虑[固定堆示例](../../identity/jvm/usage-g1-384m.args)。该文件设置 384 MiB 初始堆和最大堆，仍须为线程、类元数据、直接内存、JFR 与其他进程留出空间。它不限制整个进程的工作集。

在仓库根目录由 PowerShell 运行。第一条只检查 JDK 能否解析参数。第二条用于已配置好凭据、依赖和前端路径的隔离环境。一次只启动一个实例。若总内存紧张、容器被杀或延迟退化，去掉参数文件后按原方式重启。

```powershell
java '@identity/jvm/usage-g1-384m.args' -XshowSettings:vm -version
java '@identity/jvm/usage-g1-384m.args' -jar identity/target/identity-1.0.0.jar
```

## 隔离验证

以下命令在仓库根目录的 PowerShell 运行。使用 JDK 21、Maven、专用 MySQL 8.4、专用 Redis，按[平台服务验证](platform-services.md#隔离验证)预先注入测试用凭据。数据库使用 `127.0.0.1:3306/storeagent_identity_test`，Redis 必须是 `127.0.0.1` 的测试实例，URL 以 `/13` 结尾。13 号逻辑库本身不能隔离共享 Redis 的 CPU 和内存。不要连接生产服务。MySQL 和 Redis 端口均只允许回环访问。

```powershell
$env:STOREAGENT_REDIS_TEST = 'isolated'
mvn -B -ntp -f identity/pom.xml "-Dtest=UsageCacheTest,UsageServiceTest,MySqlUsageCacheTest,MySqlSessionTest" test
```

检查没有意外跳过。单元测试强制交错并发读、事务后旧结果迟到、等待中断、超时和拒绝。集成测试验证历史数据、真实 Redis TTL、已提交版本与回滚、账号隔离、令牌撤销和每分钟 120 次的常规防滥用策略。

## 用 k6 压测并采集 JFR

确认本机安装了 k6，可通过 `k6 version` 验证。也可以设置 `K6_BIN` 指向本机可信的 k6 可执行文件。测试仅向当次 Spring Boot 测试进程的随机回环端口发送请求，不接收目标网址。其余服务只使用 MySQL 和 Redis，不需要模型、向量数据库或 RabbitMQ。

```powershell
$env:STOREAGENT_USAGE_LOAD = 'isolated'
$env:STOREAGENT_USAGE_PER_DAY = '1000'
$env:STOREAGENT_USAGE_DAYS = '30'
$env:STOREAGENT_USAGE_VUS = '12'
$env:STOREAGENT_USAGE_OWNERS = '1'
$env:STOREAGENT_USAGE_WARMUP = '25'
$env:STOREAGENT_USAGE_SECONDS = '15'
$env:STOREAGENT_USAGE_ROUNDS = '3'
$env:USAGE_CACHE_ENABLED = 'true'
$gc = '-Xlog:gc*,safepoint:file=target/p0-gc.log:time,uptime,level,tags:filecount=2,filesize=8M'
mvn -B -ntp -f identity/pom.xml "-Dtest=UsageLoadTest" "-DargLine=-Xms192m -Xmx384m -XX:+UseG1GC $gc" test
```

测试创建随机账号，插入 90 天的合成数据，结束后按这些账号清除明细、会话和账号。默认所有虚拟用户读取同一个热点账号。`STOREAGENT_USAGE_OWNERS` 可设为 1 到 4，不能多于虚拟用户数。多账号按虚拟用户编号轮流分配，各账号的每日成功和失败比例不同。每次响应都校验日期、天数及每天三种状态的计数。测试进程只对这个 GET 请求使用测试专属的高配额，仍执行 HMAC、Redis Lua、令牌校验与账号查询。普通启动不加载测试配置。每分钟允许的真实请求数与压测吞吐量不能互换。

- 每天 10 至 1,000 条，须为 10 的倍数。查询天数 1 至 90。虚拟用户 1 至 32。每轮与预热各 1 至 120 秒。正式轮数 1 至 10。跨北京时间零点时本批结果作废，重新运行。
- 每次切换设置前保存本轮的 `identity/target/usage-load/` 与 `identity/target/p0-gc.log*`。预热也启用 JFR。正式结果只比较本次成功的 `round-1` 至 `round-N`。失败时先看对应的 `.log` 和 Maven 报告，核对 k6 路径、专用数据库、测试开关与端口。
- 关闭缓存对照可设 `USAGE_CACHE_ENABLED=false`，同一窗口并发仍会合并。JVM 对照保持数据、脚本、轮数、GC、最大堆完全相同，仅改变初始堆。确认机器留有足够可用内存。禁止同时构建或执行其他压测。
- `.json` 含每轮检查、延迟、GC、CPU、线程快照、内存和聚合计数。`.csv.gz` 是 k6 的逐样本记录。`.jfr` 仅启用所需的 JVM 事件。录制文件、GC 日志和原始测试日志留在受保护的本机目录。对外仅使用复核过的无身份汇总。不要提交原始凭据、命令行、环境转储或堆转储。

```powershell
jfr summary identity/target/usage-load/round-1.jfr
jfr print --events jdk.GarbageCollection,jdk.GCPhasePause,jdk.VirtualThreadPinned identity/target/usage-load/round-1.jfr
Get-Content identity/target/usage-load/round-1.json -Raw
Remove-Item Env:STOREAGENT_USAGE_LOAD
```

运行下列命令可以从每轮逐请求数据重新核对分位数、状态和业务断言，并导出 CSV。把轮数设为这次实际值。每个 `--case` 指向只含这批结果的目录。不同实验使用不同目录。不要把失败或遗留的轮次混入成功轮次。

```powershell
uv run --no-sync python -m scripts.summarize_java_load --rounds 3 --case local=identity/target/usage-load
```

JVM 进程 CPU 秒除以实测秒数得到平均逻辑核占用。每 200 毫秒采一次已用堆和已提交堆，峰值属于采样结果。平台线程快照不等同于全部虚拟线程。JFR 的对象分配权重用于定位热点，跳过各线程首个样本，不能当作精确分配字节。GC 停顿比较要同时看请求量和每千次请求的停顿。具体案例见[项目实测复盘](../architecture/java-interview-review.md)。

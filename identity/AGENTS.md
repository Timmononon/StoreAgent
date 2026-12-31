# Spring 主后端

继承根目录指南。先读 [ADR 0027](../docs/adr/0027-spring-mysql-accounts.md)、[ADR 0030](../docs/adr/0030-platform-governance.md) 和[隔离验证](../docs/runbooks/platform-services.md#隔离验证)。

- `UserAdministration` 拥有管理员事务和锁顺序。角色、状态及密码变更撤销会话。频率策略单独版本化。审计在提交事务中写入，MyBatis-Plus Mapper 只查安全字段。不要在切面输出入参、返回值或异常正文。
- `SecurityConfig` 和 `EdgeGuard` 共同保护浏览器入口和回环目录。新增公开路由同步 `src/main/resources/accounts-openapi.json`、前端及 HTTP 权限回归。指标与目录的内部凭据分开。
- `EngineProxy` 的许可覆盖完整响应流。不在 Spring 重复扣 Python 的业务额度。断开 SSE 不得推断 Run 终态或重试创建请求。
- `PlatformEvent` 与 [Platform Event v1](../contracts/platform_event_v1.json) 一致。事务提交后才确认消费。消息投递测试使用专用 vhost，避免与其他服务共享测试队列。
- `PlatformProjection` 在 Run 用量入库的原事务中同步推进缓存版本。`UsageService` 只合并相同账号、Tenant、版本、窗口及日期的读取。不要缓存授权。真实缓存与 [k6 实验](../docs/runbooks/java-performance.md) 只使用隔离数据库和回环 Redis 13 号库。
- MySQL 表变更使用新的 `src/main/resources/db/migration/V*.sql`，保持现有 Flyway 校验和。PostgreSQL 迁移在根目录 `migrations/`。
- 从仓库根运行 `mvn -B -ntp -f identity/pom.xml verify`，需要 Java 21。未配置专用服务时先看实际跳过数量。并行构建使用不同工作目录，避免共享同一 `target/`。

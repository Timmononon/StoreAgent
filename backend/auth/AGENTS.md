# 身份与入口安全

浏览器登录、用户管理、MySQL 账号与 refresh 账本由 `identity/` 中的 Spring 服务拥有。先读 [ADR 0027](../../docs/adr/0027-spring-mysql-accounts.md) 和[运维说明](../../docs/runbooks/spring-identity.md)。

- Access Token 只驻留浏览器内存。Refresh Token 只通过 HttpOnly、Path=/auth Cookie 传输，MySQL 只保存 SHA-256 摘要。
- 注册、登录、轮换、登出、重置密码在数据库事务中执行。先锁账号，再处理会话。自然过期优先于重放判断。账号写操作以 MySQL 为唯一事实来源。
- `backend/auth/principal.py` 只验证由 Spring 签发的、指定 audience 的短期委托。后台工具授权从内部目录复查当前角色。PostgreSQL 外键使用不可变账号 ID。
- 入口先检查 Origin、Fetch Metadata、媒体类型和声明长度，再限流和读取有界请求体。限流身份使用独立 HMAC，Redis 故障返回 503。密钥、Cookie、密码、Bearer 不进入日志。
- 修改时运行 Java 单测、专用 MySQL 并发轮换及认证 HTTP 测试、`tests/test_identity_boundary.py` 和浏览器会话单测。

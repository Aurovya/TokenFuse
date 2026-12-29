# TokenFuse 技术架构设计

目标是让接入大模型的研发与运营团队清楚掌握每一次模型调用由谁发起、为何放行或阻断、预扣与实际花费多少、以及发生异常时由谁值班兜底。

## 1. 运行结构

```mermaid
flowchart LR
    U["值班研发 / 运营"] --> W["Vue 控制台 / Nginx"]
    W -->|"会话 Cookie"| C["console 控制面与值班引擎"]
    S["业务调用方 (OpenAI SDK)"] -->|"Bearer 子凭证"| R["relay 流式代理网关"]
    R -->|"预扣与终结"| D[("MariaDB")]
    C -->|"策略 / 事故 / 投递任务"| D
    R -->|"普通 JSON 或 SSE 流"| P["上游大模型 / 模拟器"]
    C -->|"带批次号的异步投递"| H["一线 / 二线告警通道"]
    C -. "仅沙箱演练" .-> R
```

- [relay](../relay/src/main/java/dev/tokenfuse/ProxyApi.java) 单独部署，隔离上游模型等待和控制台操作。使用 Spring MVC 与 Java 17 `HttpClient` 逐帧透传 SSE，按空行刷新，禁用反向代理缓冲。请求和回复各限制 1 MiB。
- [console](../console/src/main/java/dev/tokenfuse) 在单进程内按身份访问、策略配置、运营查询、告警投递与沙箱演练分责。后台定时任务与 Web 同进程，远程 HTTP 告警投递不持有数据库长事务。
- [ledger](../ledger/src/main/java/dev/tokenfuse) 是 `relay` 与 `console` 共同依赖的核心 Java 库，承载模型计价、凭证加密、事务预扣、流结束终结和事故归并规则。两进程共用独立 MariaDB 实例，在 `READ COMMITTED` 隔离级别下按业务线显式行锁防并发超卖；`console` 负责运行 Flyway 迁移。
- 业务线策略每次请求直读数据库强一致校验：停用后立刻拒绝后续新请求，在途请求按实际执行模型收尾，避免多级缓存失效窗口与跨存储双写不一致。

## 2. 调用准入、预算预扣与流式结算

[表结构](../ledger/src/main/resources/db/migration/V1__operations.sql) 中 `provider` 保存加密后的上游主凭证，`business_line` 绑定子凭证摘要、模型与预算红线，`model_call` 记录每笔调用的预扣与终结结果，`incident` 保存去重归并后的事故状态，`delivery` 保存告警待投递任务与批次号。

1. 调用方传入 `Authorization: Bearer <子凭证>`、`X-End-User-Id` 与可选 `Idempotency-Key`。`Idempotency-Key` 在同一业务线内唯一，重发同一编号返回 `409` 不重复调用上游。网关同时生成独立 `X-Request-Id` 贯穿日志与账本。同一业务线行锁内原子检查：访客近 60 秒频控（RPM）、北京时间当日预算、滚动 5 分钟突发额度。
2. 预扣微元 = `max(1000, 请求体字节数) × 输入单价 + max_tokens × 输出单价`（1 元 = 1,000,000 微元）。默认输出上限 500，限定 1 到 8192。参考单价示例：`deepseek-chat` 为 2 / 8 微元每 Token，`qwen-turbo` 为 1 / 2 微元每 Token。额度设 0 表示不限制。
3. 日预算不足时可按业务线策略选择**硬阻断（BLOCK）**或**柔性降级（FALLBACK）**：仅当备用模型预扣更低且累计不超过日预算的 150% 安全阀时才放行降级；访客限频和 5 分钟突发红线不参与放宽。阻断时落库 `BLOCKED`（成本为 0）并返回 `429`。放行时先落库 `RESERVED` 提交事务再请求上游，并在响应头返回 `X-TokenFuse-Actual-Model` 与 `X-TokenFuse-Fallback` 标识实际路由。
4. [用量观察器](../relay/src/main/java/dev/tokenfuse/Observation.java) 旁路提取完整累计用量快照，在收到结束标记或连接关闭后的 `finally` 中终结账单。按业务线加锁，仅 `RESERVED` 允许转为 `SETTLED` 或 `REVIEW`。已知用量按实际模型重算成本（JSON 格式异常等静默故障同样保留真实成本）；流中断或缺少用量时 `cost` 置 `NULL` 并转 `REVIEW` 待核对。进程异常退出遗留超过 180 秒的 `RESERVED` 由后台任务自动转入待核对。
5. 缺少或无效凭证返回 `401`，上游已停用返回 `403`，参数非法返回 `400`，上游错误返回 `502`，等待响应头超时返回 `504`。

## 3. 静默故障归并与值班升级

同一业务线、同一异常原因在最近 5 分钟内未归档异常达到 3 次时自动建单，并将前 3 条调用统一关联至该事故编号。活跃事故单依靠数据库唯一约束保证同一指纹仅存在 1 张，后续同类报错只原子累加命中次数，彻底消除告警风暴；值班人标记恢复后清空活跃键，后续复发将开启新事故单。

调用终结、事故状态更新与首次告警任务在同一事务中原子提交。后台定时扫描到期未认领的 `OPEN` 事故单并生成二级升级任务（模拟升级仅限沙箱）。告警投递前通过条件更新获取 15 秒租约并刷新批次号，回执必须匹配当前批次；投递失败按 2、4、8、16 秒指数退避重试，第 5 次失败后标记 `FAILED`。

## 4. 身份安全与控制面接口

控制台在同源 `/api` 下使用 `HttpOnly`、`SameSite=Strict` 会话 Cookie，所有写请求校验自定义头 `X-TokenFuse-Console: 1`。随机生成的业务线子凭证仅在创建响应中展示一次，数据库只存哈希摘要与末六位提示；上游主 API Key 使用环境变量注入的 32 字节 `MASTER_KEY` 加密落库，页面与接口永不回显明文。

| 操作 | 接口路径 |
|---|---|
| 登录、当前会话、退出 | `POST /api/login`，`GET /api/me`，`POST /api/logout` |
| 业务线、上游、模型单价与白名单 | `GET /api/config` |
| 添加、停用上游主凭证 | `POST /api/providers`，`DELETE /api/providers/{id}` |
| 签发、修改业务线红线与通道测试 | `POST /api/lines`，`PUT /api/lines/{id}`，`POST /api/lines/{id}/test` |
| 运营总览（业务线水位与访客排行） | `GET /api/overview`（支持 `sandbox` 筛选） |
| 分页查询调用、事故与投递回执 | `GET /api/calls`、`incidents`、`deliveries` |
| 事故值班闭环操作 | `POST /api/incidents/{id}/ack`、`resolve`、`escalate` |
| 三类内置故障演练 | `POST /api/drills/{scenario}?provider={id}` |

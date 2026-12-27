# Sentinel 性能测试与复测指南

**当前仓库尚无 MySQL 8.0 微服务栈的通知吞吐量和延迟基线。** 主干已记录 Nginx 到网关的连接复用验证。仓库中另外两组性能数据分别来自早期微服务的通知提交测试和旧后端的只读接口测试，两者测量的工作量不同。

| 要回答的问题 | 已有证据 | 适用范围 |
|---|---|---|
| Nginx 是否复用了到网关的连接？ | 启用连接池后，追加 5 个顺序请求，新增连接数为 0 | 当前主干的连接行为抽查 |
| 并发提交通知有多快？ | 200 并发，900 次请求，74.35 次 HTTP 200/秒，P95 为 4.87 秒 | 历史微服务栈，MySQL 5.7.44，模型降级，短信模拟器 |
| 上游连接池对读请求有什么影响？ | 100 并发下，吞吐量从 1,914 增至 3,282 req/s | 旧后端的三个只读接口，不能用于估算通知写入能力 |

以下数据均来自仓库保留的本机测试记录。测量环境、请求类型和成功条件决定了每组数据能支持的结论。

## 1. 当前主干验证了什么

[主干提交 0b28529](https://github.com/Aurovya/Sentinel/commit/0b28529a33bcd7246ad084add4461d1e6f0bfd6b) 将 [Nginx 上游连接池](../frontend-vue/nginx.conf) 迁移到 `gateway:8080`。提交记录给出了约 40～70 次请求后，Nginx 到网关的 TCP 连接快照。

| 观察时点 | TIME_WAIT | ESTABLISHED |
|---|---:|---:|
| 启用连接池前 | 121 | 0 |
| 启用连接池后 | 0 | 17 |

随后追加 5 个顺序请求，没有新建连接。这个结果验证了连接复用。提交没有给出当前网关在持续负载下的吞吐量、延迟分位数或错误率。

当前 [Compose 配置](../infra/docker/compose.infra.yml) 使用四个 MySQL 8.0 实例、Redis 6、Kafka 2.6 和 Nacos 2.2.0。通知流程已经接入服务发现、Feign 调用、失败重试和异步渠道回执。[CI](../.github/workflows/ci.yml) 运行 Maven 测试和部署冒烟验收，未运行并发压测。

## 2. 历史微服务通知压测

原始依据为 [通知压测记录](https://github.com/Aurovya/Sentinel/blob/86a5f86317f4448b6a532dfeb6f09f6d3e61b52c/microservices/docs/BENCHMARKS.md) 和[同一版本的工程验证汇总](https://github.com/Aurovya/Sentinel/blob/86a5f86317f4448b6a532dfeb6f09f6d3e61b52c/README.md)。测试在 Windows 11 和 Docker Desktop 上进行，使用 JDK 21.0.8 虚拟线程客户端、Spring Boot 2.7.18、MySQL 5.7.44、Redis 6 和 Kafka 2.6。未配置模型密钥，短信发往模拟器。

### 2.1 客户端测得的请求延迟

负载经网关提交到 `POST /api/logistics/notify/send`。每个请求使用不同订单号，最多同时执行 200 个请求。

| 请求总数 | HTTP 200 | 平均成功吞吐量 | P50 | P95 | P99 |
|---:|---:|---:|---:|---:|---:|
| 900 | 900/900 | 74.35 次/秒 | 2.11 秒 | 4.87 秒 | 6.20 秒 |

[压测客户端](../infra/tools/bench/ClosedLoopLoadTest.java) 以返回 HTTP 200 的次数除以整轮耗时计算 `success_qps`。因此 74.35 表示整轮平均值。延迟计时到 HTTP 调用结束为止，后续 Kafka 消费、短信渠道处理和回执回传不在等待范围内。

### 2.2 数据库汇总与故障注入

| 观察项 | 历史记录 |
|---|---|
| 物流通知 | 1,000/1,000 条为 `SENT` |
| Agent 调用 | 1,000/1,000 条为 `degraded` |
| 短信模拟器 | 1,000/1,000 条成功 |
| Kafka 消费积压 | 测试结束后观测到 lag 为 0 |
| 单独停止 `agent-service` | 100/100 次 HTTP 成功，100/100 条通知为 `SENT`，100/100 条模拟短信成功 |

**客户端记录了 900 次请求，数据库汇总覆盖 1,000 条记录。** 原始报告没有给出两者对应的订单范围、采样时间或逐条明细，也没有说明停机测试是否计入汇总。因此不能将 1,000 条记录直接归因于这 900 次请求，也无法据此计算该轮端到端成功率。

模型降级和服务停机是两种情况。前者由 Agent 返回默认文案并记录 `degraded`，后者由物流服务自行生成默认文案，可能没有 Agent 日志。两组数据都没有测量在线模型的推理延迟或真实手机收信率。

## 3. 历史 Nginx 只读接口对照

[原始 JMeter 报告与测试计划](https://github.com/Aurovya/Sentinel/tree/5247a7037670d881bb4bec5d24fcce0bedc7695b/docs/benchmarks) 使用旧拓扑 `Nginx:5173 → backend:8080`。每个虚拟用户登录一次，随后循环查询渠道分布、工单列表和通知列表。当前网关没有这三条业务路由。

测试使用 JMeter 5.6.3，每档持续 60 秒，包含 10 秒爬坡。压测器和服务共用一台 i5-13500H 主机，Docker Desktop 的 WSL2 虚拟机配置为 16 核、8 GB。样本库只有 42 笔订单、17 条工单和 20 条通知。测试同时检查 HTTP 200 和响应体中的 `"status":"0"`。

| 100 并发下的访问路径 | 吞吐量（req/s） | 平均延迟 | P95 | P99 | 错误率 |
|---|---:|---:|---:|---:|---:|
| 直连旧后端 | 3,584 | 25 ms | 未记录 | 未记录 | 未记录 |
| 经 Nginx，未配置上游连接池 | 1,914 | 48.0 ms | 105 ms | 148 ms | 0% |
| 经 Nginx，启用上游连接池 | 3,282 | 28.1 ms | 47 ms | 79 ms | 0% |

在同一档并发下，两组代理配置相比，吞吐量提高约 71.5%，平均延迟下降约 41.5%。旧报告还记录了 300 并发时的 4,242 req/s 和 500 并发时的 3,173 req/s。测试期间宿主机 CPU 已达 90%～100%，这组数据无法确定服务独立部署时的容量上限。

## 4. 如何复测当前通知链路

以下步骤用于建立新基线。示例沿用 900 个请求和 200 并发，明确限定订单范围，便于对账。历史记录没有保存原始起始下标。

### 4.1 准备独立测试数据

使用 JDK 21、Maven、Docker Compose v2、Bash 和 curl。在仓库根目录按 [Quick start](../README.md#quick-start) 启动本地测试栈，等待 `SMOKE PASS`。冒烟脚本只抽查一笔订单，运行成功后仍需单独启动压测客户端。

仅在**独立、可丢弃且使用短信模拟器的测试库**中导入[压测订单](../infra/tools/seed_benchmark_orders.sql)。脚本会删除并重建辅助表 `benchmark_digits`，以 `INSERT IGNORE` 写入编号 `0000` 到 `0999` 的 1,000 笔订单。重复执行不会清除旧通知、短信或 Redis 去重记录。

```bash
docker exec -i sentinelms-mysql-logistics sh -c \
  'exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD" sentinel_logistics' \
  < infra/tools/seed_benchmark_orders.sql
```

确认输出的 `benchmark_orders` 为 1,000。下方对账查询在压测前应返回空集。若已有数据，换用独立的干净测试环境。避免用同一批订单预热或连续比较多个并发档位，旧记录可能触发去重。

### 4.2 登录并提交负载

下列示例直连网关 `8080`，绕过前端 Nginx。使用本地演示管理员登录，运行期间保持默认短信模板 `3`。客户端的六个参数依次为入口地址、订单前缀、起始下标、请求数、并发上限和登录令牌。

```bash
(
  set -e
  GW=http://localhost:8080
  TOKEN=$(curl -fsS "$GW/api/auth/login" \
    --data 'username=%E5%BC%A0%E4%BC%9F&password=Admin@123' \
    | grep -oE '"token":"[a-f0-9]+"' | head -1 | cut -d'"' -f4)
  test -n "$TOKEN"
  java infra/tools/bench/ClosedLoopLoadTest.java \
    "$GW" BENCH20260911- 0 900 200 "$TOKEN"
)
```

本轮只使用 `BENCH20260911-0000` 至 `BENCH20260911-0899`。客户端固定提交 `node=LOADTEST`、`role=buyer` 和 `channel=sms`。如果要比较 Nginx 与直连网关的差异，另起一轮，将入口改为前端发布端口（默认 `5175`），并保持其他条件一致。

| 客户端输出 | 统计口径 |
|---|---|
| `success`、`failed`、`http_other` | `success` 仅统计 HTTP 200。`failed` 包括非 200 响应和客户端异常，`http_other` 只统计非 200 响应。 |
| `elapsed_ms`、`success_qps` | 整轮耗时及每秒 HTTP 200 数。登录在计时前完成。 |
| `p50_ms`、`p95_ms`、`p99_ms`、`max_ms` | 对全部尝试计时，包含失败请求，排除等待并发许可的时间。连接超时 5 秒，单次请求超时 20 秒。 |

**客户端丢弃响应体。** [网关降级](../gateway/src/main/java/com/aroura/gateway/web/FallbackController.java) 可以返回 HTTP 200 和业务码 `B0001`，重复通知也可能返回 `notification: null`。两者都会计入 `success`。仅凭客户端输出无法判断实际产生了多少条通知。

### 4.3 按相同订单范围对账

在三个数据库中分别执行对应查询。压测开始前、客户端结束时和异步处理稳定后各记录一次结果及时间。保留未完成状态，记录最后一次采样距客户端结束的间隔。

```sql
-- sentinel_logistics
SELECT status, COUNT(*) AS row_count, COUNT(DISTINCT order_no) AS order_count
FROM sentinel_logistics.notification_record
WHERE order_no BETWEEN 'BENCH20260911-0000' AND 'BENCH20260911-0899'
  AND node = 'LOADTEST' AND role = 'buyer' AND channel = 'sms' AND is_deleted = 0
GROUP BY status;

-- sentinel_agent
SELECT status, COUNT(*) AS row_count, COUNT(DISTINCT trace_id) AS trace_count
FROM sentinel_agent.agent_call_log
WHERE trace_id BETWEEN 'BENCH20260911-0000|LOADTEST|zh|buyer'
                   AND 'BENCH20260911-0899|LOADTEST|zh|buyer'
  AND trace_id LIKE '%|LOADTEST|zh|buyer' AND is_deleted = 0
GROUP BY status;

-- sentinel_msg
SELECT status, COUNT(*) AS row_count, COUNT(DISTINCT phone) AS phone_count
FROM sentinel_msg.sms_record
WHERE message_template_id = 3 AND phone BETWEEN 19900000000 AND 19900000899
GROUP BY status;
```

- **物流库**按订单核对 `PENDING`、`SENT`、`DISPATCHED`、`FAILED` 和 `SKIPPED`。`SENT` 表示消息服务受理，`DISPATCHED` 表示渠道受理回执已写回。缺少回执时，记录可能停留在 `SENT`。
- **Agent 库**分别统计 `success` 和 `degraded`。停机实验应单独记录缺失的调用日志。
- **消息库**的状态 `10` 表示渠道接口调用成功。短信表没有业务追踪 ID，示例利用种子订单的一对一手机号和模板范围近似关联。相同号码的重试可能产生多行，不能将行数直接当成成功订单数。
- **Kafka**记录 `sentinelBusiness` 各消费组的积压和回落时间。lag 为零只能说明对应消费组已追上当时的消息进度。渠道结果仍需查库。

复测报告应附 Git 提交、机器与容器资源、模型模式、短信提供方、请求入口、负载参数、客户端原始输出和各次对账结果。若统计渠道受理率，分子使用本批已确认受理的去重订单数，分母使用本批提交的唯一订单数，示例为 900。另见[通知状态与恢复机制](ARCHITECTURE.md#3-status-and-recovery)。

## 5. 其他验证的适用范围

- 历史 [Redis Lua 去重检查](../services/msg-service/src/main/resources/limit.lua) 在窗口上限为 1 时验证了首次放行、窗口内重复拦截、新键放行和过期后放行。历史的 19/19 单元测试结果也只覆盖当时的三个模块。这两项都属于功能验证。
- [Outbox 索引实验](https://github.com/Aurovya/Sentinel/blob/39315772e00ede59f9a3aafdab8d3325b7ad1592/docs/benchmarks/outbox-index.md) 在 MySQL 5.7.44 的 20 万行隔离表上比较查询计划。[建表脚本](../infra/tools/benchmark_outbox_index_setup.sql) 仍在仓库中。当前通知补偿查询使用 [notification_record 的重试索引](../services/logistics-service/src/main/resources/db/migration/V4__notification_retry.sql)，不能沿用该实验的耗时或收益。

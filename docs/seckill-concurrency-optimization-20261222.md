# 并发性能优化与实机压测报告（2026-12-22）

本文依据 [秒杀压测口径与对照](seckill-benchmark-methodology.md) 记录 2026-12-22 并发架构优化后的单元测试、实库集成测试及六轮真机 JMeter 压测数据，并与 [2026-11-15 库存热点对照](seckill-stock-throughput-20261115.md) 基线作同持久化口径对照。

> **测量范围与口径声明**：受现有 [prepare_seckill_users.py](../scripts/prepare_seckill_users.py) 单轮 60,000 独立用户上限约束，本轮六组发压时长为 **25–60 秒短时持续探测（probe）**，用于验证并发优化幅度与定位新瓶颈，**不等同于 300 秒持续稳定档验收**，也不能直接外推至生产多机集群 SLA。

---

## 1. 环境、拓扑与基线配置

| 项目 | 本轮实测配置（2026-12-22） | 2026-11-15 历史基线对照 |
|---|---|---|
| 源码版本 | `fd3fc5a` + 本轮并发优化改动（可执行包 `mall-server-1.0.0.jar`） | `fd9a53f` 时期 4 桶版本 |
| 主机与 JDK | 同机 Windows（Ryzen 7 7840H，8 核 16 线程，约 15.2 GiB 内存），OpenJDK 22.0.2 | 同主机，Java 22 |
| 数据库与持久化 | 本机 MySQL 8.0（已应用复合索引迁移），**`innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`**、`max_connections=151` | 同机 MySQL 8.0，原有严格持久化配置 |
| Redis / RabbitMQ | WSL Ubuntu Docker：`redis:7-alpine`（DB1）、`rabbitmq:3-management-alpine` | 同环境 |
| 应用拓扑 | **1 台 API（`18083`，关闭消费）+ 1 台独立消费端（`18084`，`batch-size=32`、`batch-receive-timeout-ms=10`）**，各 `-Xmx512m`，`loadtest` profile | 2 台 API（轮询代理）+ 1 台独立消费端，各 `-Xmx384m` |
| 消费与连接池 | `concurrency=8`、`prefetch=100`、`hikari.maximum-pool-size=32`（`minimum-idle=16`）、限流关闭（`0`） | `concurrency=8`、`prefetch=100`、`hikari.maximum-pool-size=32`、限流关闭 |
| 压测端与并发模型 | 同机 JMeter 5.6.3，200 线程 + `PreciseThroughputTimer` 恒定到达，隔离商品 + 独立用户（初始库存 `1,000,000`），真实 JWT 与 `/path` 预检 | 同机 JMeter 5.6.3，200 线程，300 秒窗口 |

---

## 2. 本轮核心并发优化摘要

1. **秒杀消费端吞吐突破（核心收益项）**
   - **批量消费与事务内聚合**：[SeckillRabbitConfig.java](../mall-server/src/main/java/com/mall/module/seckill/mq/SeckillRabbitConfig.java) 启用批量监听（`batch-size=32`、`receive-timeout=10ms`）并接通主队列与死信队列的 `prefetch` 配置；[SeckillConsumer.java](../mall-server/src/main/java/com/mall/module/seckill/mq/SeckillConsumer.java) 在单事务内通过 [SeckillBatchOrderMapper.xml](../mall-server/src/main/resources/mapper/SeckillBatchOrderMapper.xml) 多行批量插入 `order`/`order_item`/`seckill_order`，并按 `(itemId, bucketNo)` 排序聚合库存扣减、整批一次 `COMMIT` 与累积 `basicAck`，遇冲突或单桶余量不足时自动回滚并降级单单处理与跨桶兜底。
   - **批量 MySQL 咨询锁与管道化 Redis**：[SeckillOrderLock.java](../mall-server/src/main/java/com/mall/module/seckill/mq/SeckillOrderLock.java) 的 `acquireBatch` 将每批咨询锁加锁/释放合并为单条多列 `SELECT GET_LOCK(?, 0), ...` / `SELECT RELEASE_LOCK(?), ...`（32 单批次由 64 次 RTT 降至 2 次）；[SeckillRedisStateService.java](../mall-server/src/main/java/com/mall/module/seckill/redis/SeckillRedisStateService.java) 新增单 RTT 管道化 `claimBatch` / `finalizeSuccessBatch` 并限制补偿扫描单批 200 条。
   - **动态分桶与入口/轮询减负**：消费端缓存 `bucketCount` 移除每单 `SELECT SUM(stock)` 及硬编码 4 桶上限（配套 [2026-12-22-seckill-bucket-expand.sql](../mall-server/src/main/resources/db/migration/2026-12-22-seckill-bucket-expand.sql)）；[SeckillServiceImpl.java](../mall-server/src/main/java/com/mall/module/seckill/service/impl/SeckillServiceImpl.java) 增加 `getPath`/`getCountdown` 3 秒进程内元数据缓存、`pollResult` 基于 `orderIdKey` 的零库查读通缓存；[SeckillMetrics.java](../mall-server/src/main/java/com/mall/module/seckill/monitor/SeckillMetrics.java) 缓存热路径仪表实例。
2. **基础设施、安全认证与运行时热路径**
   - [SecurityConfig.java](../mall-security/src/main/java/com/mall/security/config/SecurityConfig.java) 移除 `JwtAuthFilter` 的 `@Bean` 声明，修复其作为全局 Servlet Filter 泄漏至商家/管理/白名单路径的问题；[JwtUtil.java](../mall-security/src/main/java/com/mall/security/utils/JwtUtil.java) 与 [MerchantJwtUtil.java](../mall-security/src/main/java/com/mall/security/utils/MerchantJwtUtil.java) 缓存 `SecretKey`/`JwtParser`，三条认证链消除每请求双次验签，并用 `try/finally` 防止 `UserContext` 泄漏。
   - [BusinessException.java](../mall-common/src/main/java/com/mall/common/exception/BusinessException.java) 覆写 `fillInStackTrace()` 消除热点拒绝路径栈追踪；[GlobalExceptionHandler.java](../mall-server/src/main/java/com/mall/common/handler/GlobalExceptionHandler.java) 将预期业务异常日志降级为 `debug`。
   - [application.yml](../mall-server/src/main/resources/application.yml) 关闭 MyBatis `StdOutImpl`（改用 `NoLoggingImpl` 消除全局 `System.out` 锁）、日志级别改为 `info`、补齐 MySQL JDBC 超时/预编译缓存/`rewriteBatchedStatements=true`、预热 HikariCP 与 Tomcat 线程、扩大 RabbitMQ 信道缓存至 `128`、配置 4 线程调度池。
   - [RedisService.java](../mall-infra/src/main/java/com/mall/infra/redis/RedisService.java) 用 `SCAN` + 批量 `UNLINK` 替换 `KEYS`；[CouponStockRedisService.java](../mall-infra/src/main/java/com/mall/infra/redis/CouponStockRedisService.java) 改为单 RTT 原子 Lua 脚本与 `MGET`。
3. **核心电商并发正确性与读扩展**
   - 订单按 `skuId ASC` 原子条件扣库存与取消回补、行锁对齐支付/物流锁序、事务提交后 `afterCommit` 异步删缓存；优惠券免 `COUNT(*)` 领券快路径与分布式锁分批过期；购物车原子累加；商品/分类/SKU 防穿透缓存；商家订单消除相关三表连接子查询；新增 [2026-12-22-concurrency-indexes.sql](../mall-server/src/main/resources/db/migration/2026-12-22-concurrency-indexes.sql) 复合索引。

---

## 3. 测试与实库回归验证

- **全量单元测试（`mvn clean test`）**：**44 个测试类，345 个测试**（较基线新增 76 个），**0 失败 / 0 错误 / 0 跳过**；`mvn package -DskipTests` 打包通过。
- **实库与真实 Redis 集成测试**：**16 / 16 全部通过**（`SeckillBucketDatabaseIT` 3/3、`SeckillConsumerDatabaseIT` 12/12 含真实 MySQL + Redis 提交后 finalize 故障恢复、`SeckillRateLimitRedisIT` 1/1）。

---

## 4. 六轮真机秒杀压测结果

全部六轮均为 `HTTP 200 / code=0 / WAITING` 100% 接收，**0 传输错误、0 业务失败、0 取消、0 未完成、0 重复订单、0 孤立明细、0 pending、0 死信**，MySQL 与 Redis 剩余库存完全一致（`consistent=true`），API 与消费端日志均 **0 条 WARN / ERROR**。

### 4.1 入口吞吐、延迟与落库吞吐

| 轮次与场景 | 库存模式 | 计划 / 实际窗口（s） | 准备用户 | 有效下单 / 落库单数 | 实际到达 / 完成（req/s） | 窗口提交 TPS（秒级峰值） | 入口 Avg / P95 / P99（ms） | 提交排空 / MQ 统计清零（s） |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| `smoke320`（目标 320） | 4 桶 | 30 / 30.04 | 10,500 | 9,712 / 9,712 | 323.52 / 323.32 | 314.65（480.2） | 42.43 / 125 / 413 | 0.99 / 5.00 |
| `600r60s`（目标 600） | 4 桶 | 60 / 60.09 | 38,000 | 36,191 / 36,191 | 602.43 / 602.25 | 601.39（1,118.4） | 31.67 / 88 / 329 | 0.39 / 6.40 |
| `900r60s`（目标 900） | 4 桶 | 60 / 60.02 | 57,000 | 54,272 / 54,272 | 904.35 / 904.20 | 900.67（1,133.9） | 20.61 / 41 / 77 | 0.40 / 7.41 |
| `nobucket1000`（目标 1,000） | **无桶单行** | 30 / 30.04 | 32,000 | 30,257 / 30,257 | 1,007.56 / 1,007.09 | 1,001.40（1,341.3） | 46.67 / 199 / 272 | 0.50 / 6.52 |
| `1500r30s`（目标 1,500） | 4 桶 | 30 / 30.03 | 48,000 | 45,466 / 45,466 | 1,514.32 / 1,513.82 | 1,496.92（1,931.1） | 29.67 / 88 / 164 | 0.41 / 3.42 |
| `2200r25s`（目标 2,200） | 4 桶 | 25 / 25.05 | 58,000 | 55,590 / 55,590 | 2,221.73 / 2,218.81 | 2,208.65（**2,985.0**） | 77.26 / 164 / 295 | 0.57 / 6.57 |

> 注：「提交排空」指从 JMeter 最后一笔请求完成到消费端 Actuator `mall.seckill.orders.committed` 达到最终总单数的耗时（每秒采样一次）；「MQ 统计清零」指 RabbitMQ Management HTTP API（默认约 5 秒刷新一次统计）回报 `ready=0, unacked=0` 的时间差。

### 4.2 消费端批处理效率、锁竞争与资源消耗

| 轮次 | MySQL 事务数 | 平均批大小（单/tx） | Ready / Unacked 峰值 | 批均 UPDATE / 提交回调（ms/tx） | **单均提交回调 / 锁释放（ms/单）** | 热点行锁等待样本 | 消费端 CPU / 堆峰值 | MySQL 与 Redis 剩余库存 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `smoke320` | 3,296 | 2.95 | **0** / 45 | 9.00 / 8.05 | 2.734 / 0.145 | 6 / 23（26%） | 25.73% / 77.5 MiB | 990,288 |
| `600r60s` | 4,861 | 7.45 | **0** / 77 | 12.74 / 7.14 | 0.959 / 0.043 | 24 / 50（48%） | 9.79% / 109.7 MiB | 963,809 |
| `900r60s` | 3,484 | 15.58 | **0** / 214 | 14.46 / 7.21 | 0.463 / 0.023 | 20 / 51（39%） | 7.65% / 127.6 MiB | 945,728 |
| `nobucket1000` | 1,772 | 17.08 | **0** / 190 | 10.99 / 7.61 | 0.446 / 0.025 | **3 / 25（12%）** | 8.45% / 122.0 MiB | 969,743 |
| `1500r30s` | 1,843 | 24.67 | **0** / 244 | 16.44 / 7.47 | 0.303 / 0.020 | 7 / 24（29%） | 9.14% / 125.5 MiB | 954,534 |
| `2200r25s` | 1,914 | **29.04** | **2,493** / 800 | 29.20 / 8.32 | **0.286 / 0.022** | 12 / 18（67%） | 15.80% / 118.2 MiB | 944,410 |

*(六轮采样期间 `metrics.csv` 读取错误均为 `0`，死信队列峰值均为 `0`。)*

---

## 5. 与 2026-11-15 基线的对照分析

| 对比维度 | 2026-11-15 基线（2 API + 1 Consumer，300s） | 2026-12-22 优化后（1 API + 1 Consumer，25–60s probe） | 变化倍数与原因 |
|---|---|---|---|
| 单行无桶提交能力 | 120 档失稳，提交封顶 **105.07 TPS**（取消 944、ready 峰值 2,908） | 1,000 档零积压通过，窗口提交 **1,001.40 TPS**（ready 峰值 0、取消 0） | **~9.5×**；批量聚合将单行扣减合并为 ~59 tx/s |
| 单商品 4 桶提交能力 | 300 档通过（**300.49 TPS**），320 档失稳（ready 峰值 5,255） | 1,500 档全程 `ready=0`（**1,496.92 TPS**）；2,200 档窗口 **2,208.65 TPS**、峰值 **2,985 TPS** | **5.0×–7.4×**（且 API 减半）；批大小自适应升至 24.7–29.0 单/tx |
| 单均持久化提交耗时 | 8.06–9.51 ms/单（每单独立 `COMMIT`） | **0.286–0.463 ms/单**（900–2,200 档） | **降低 20×–33×**；未改动 MySQL 刷盘策略 |
| 单均咨询锁释放耗时 | 0.22–0.23 ms/单 | **0.020–0.025 ms/单** | **降低 ~10×**；单批次合并为 1 条 `RELEASE_LOCK` |
| 动态路径准备吞吐 | — | 58,000 用户建库 + 58,000 次真实 `/path` 仅耗时约 26–30 秒（>1,500 req/s） | 元数据缓存 + 单次 JWT 验签 + 复合索引 + 关闭 `StdOutImpl` |

**自适应批大小现象**：在 320 → 600 → 900 → 1,500 req/s 升压过程中，MySQL 实际每秒事务数反而从 `110 tx/s` 降至 `58–61 tx/s`，消费端 CPU 从 25.7% 降至 7.6%–9.1%。这是因为低负载时 `receive-timeout=10ms` 提前刷出小批（~3 单/tx），高负载时自动攒满更大批次（15–29 单/tx），把固定 `fsync` 成本与锁往返均摊至单笔订单。

---

## 6. 2,200 req/s 新瓶颈分析与后续建议

在 `2200r25s` 末段 9 秒内 JMeter 突发达到 **2,536.3 req/s** 时，首次观测到三项饱和信号：
1. **单批达到上限（`29.04 / 32`）**：8 消费线程已满载拉取（`unacked=800`），`ready` 短暂爬升至 `2,493`，批均 `UPDATE` 耗时由 16.44 ms 升至 29.20 ms（4 桶行锁等待样本 12/18）。
2. **入口单 API 延迟上升**：单台 API 在 2,221 req/s 下平均延迟升至 77 ms、P99 295 ms（含同步 `publisher confirm` 等待与同机 JMeter/MySQL/WSL CPU 竞争）。
3. **排空仍极快**：即使在 2,536 req/s 突发下，发压停止后 **0.57 秒**全部 55,590 单即提交完毕，证明当前消费端实际可持续峰值约为 **2,200–2,900 TPS**。

**后续验证与演进建议**：
1. **300 秒正式长稳验收**：放宽 [prepare_seckill_users.py](../scripts/prepare_seckill_users.py) 的 60,000 用户上限（或支持分段准备），按 [seckill-benchmark-methodology.md](seckill-benchmark-methodology.md) 在 1,200 / 1,500 req/s 档跑满 300 秒，作为新的正式长期稳定上限。
2. **进一步突破单机/多机上限**：
   - 将单商品分桶由 4 桶扩至 16 桶（使用 [2026-12-22-seckill-bucket-expand.sql](../mall-server/src/main/resources/db/migration/2026-12-22-seckill-bucket-expand.sql)），配合 `batch-size=64` 降低 2,500+ req/s 时的桶行锁等待。
   - 入口侧横向扩至 2+ 台 API 实例并配合独立负载机，消除单机同宿 CPU 与回环网络干扰。

---

## 7. 原始证据与复现说明

- **原始运行产物（已由 `.gitignore` 排除，不入库）**：
  - `jmeter/runs/opt-20261222-smoke320`
  - `jmeter/runs/opt-20261222-600r60s`
  - `jmeter/runs/opt-20261222-900r60s`
  - `jmeter/runs/opt-20261222-nobucket1000`
  - `jmeter/runs/opt-20261222-1500r30s`
  - `jmeter/runs/opt-20261222-2200r25s`
  每目录包含 `fixture.json`、`plan.json`、`preflight.json`、`raw.jtl`、`results.jtl`、`metrics.csv`、`runtime-metrics.jsonl`、`locks.csv` 与 `jmeter.log`。
- **标准复现流程**：见 [jmeter/README.md](../jmeter/README.md) 与 [local-supermall](../.agents/skills/local-supermall/SKILL.md)。启动两实例时需配置不同的 `MALL_WORKER_ID` 与端口，API 实例加 `--mall.seckill.consumer.enabled=false`，采集脚本加 `--consumer-url` 指向消费端 Actuator。

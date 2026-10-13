# 秒杀消费者持续吞吐优化 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在保持库存与订单一致性的前提下，将条件库存 UPDATE 后置到事务末尾，并用同机对照验证有效订单的持续吞吐与尾延迟变化。

**Architecture:** 先完成消费者观测和压测工具，再保存具有原事务顺序的基线 jar，最后修改事务顺序。两份 jar 使用同一套观测和负载工具、相同配置及独立夹具；真实 MySQL 测试验证原子性和热点锁行为。

**Tech Stack:** Java 17 源码、JDK 22 本机运行、Spring Boot 3.4.4、MyBatis-Plus 3.5.10、Micrometer、JUnit 5/Mockito、MySQL 8.0、Redis 7、RabbitMQ 3、PowerShell 7、Python 标准库、JMeter 5.6.3。不增加生产依赖。

**Spec:** [已确认设计](../specs/2026-10-12-seckill-consumer-throughput-design.md)。执行者必须同时读取设计、根目录 AGENTS.md 和本计划。

**Execution recommendation:** 本计划推荐 Native；页首列出两种执行技能，具体方式由用户审阅后选择。

## Global Constraints

- 保留单体、现有表结构、HTTP 接口、消息字段、条件扣库存 SQL、Redis 状态机和消息确认协议。
- 消费者并发 8、prefetch 100、Hikari 最大连接数 32、pending 超时 30 秒、processing 超时 120 秒；两组相同。
- Redis 固定 DB1；生产 path TTL 60 秒，loadtest profile 为 14,400 秒。
- Timer 发布 0.99 分位，分布过期时间 20 秒、缓冲窗口数 3；这是约 60 秒滚动近似分位。
- 结果观察每 50 个执行请求抽 1 个、每 500 ms 查询一次，从请求开始计算 180 秒观察期限；查询流量不计入 Execute Seckill 到达率。
- 正式单档目标为 160 req/s × 300 秒，名义 48,000 请求；准备 52,800 个独立用户/path，库存至少覆盖全部夹具。
- 正式窗口之后留 15 秒完成在途请求；实际执行到达率须处于目标的 95%–105%。
- 五分钟稳定档必须无最终取消；MQ 峰值不超过一秒目标到达量；后两分钟队列均值与第 60–180 秒均值差不超过目标到达量的 10%；窗口结束后 15 秒内主队列排空。
- 所有原始文件、jar、JWT、口令、SQL 样本和逐请求记录存入忽略的 jmeter/runs/，禁止强制暂存。可提交报告仅含去凭据的汇总。
- 保护现有未提交改动：执行前记录原文件清单与摘要，不 reset、不覆盖历史夹具、不整份暂存已有改动。只提交本轮可独立暂存的差异；重叠且无法安全拆分的差异保留在工作树并记入交付清单。
- 已是 linked worktree，复用当前目录。全部测试、构建和压测使用 PowerShell 7，路径/参数分开传递，中文 JSON/SQL 使用 UTF-8。不得终止未确认归本轮所有的应用或辅助进程。

## Review Focus

1. 库存不足发生在订单 INSERT 之后：三个订单写入必须真实回滚，不能只靠 mock 的“未调用”断言（Task 6）。
2. 旧消息缺少快照且 quantity=2：价格、SKU、地址兼容查询保留，库存核对使用 sum(quantity)，不把订单笔数当扣减量（Task 6）。
3. 超过 10,000 个 path、JWT 接近到期或随机到达消耗余量：分批不重用用户，准备失败/样本耗尽不能记为容量成功（Task 2、4）。
4. JTL 写入中断、带引号的 CSV、异步完成顺序不同：观察器只消费完整记录，依据 URL/path 关联，不依赖 CSV 行号推断用户或阶段（Task 3、4）。
5. 指标抛异常、计数器复位或缺少分位序列：业务提交结果不受采集失败影响；本轮测量标为无效，HTTP 200 不被当作订单提交数（Task 1、4）。

## 文件与执行顺序

| 文件 | 职责/任务 |
|---|---|
| mall-server/src/main/java/com/mall/module/seckill/monitor/SeckillMetrics.java | 新订单提交数及明确的数据库计时，Task 1 |
| mall-server/src/main/java/com/mall/module/seckill/mq/SeckillConsumer.java | Task 1 仅加观测；Task 6 才调整事务顺序 |
| mall-server/src/test/java/com/mall/module/seckill/monitor/SeckillMetricsTest.java | 新建指标测试，Task 1 |
| mall-server/src/test/java/com/mall/module/seckill/mq/SeckillConsumerTest.java | 消费确认、指标和顺序回归，Task 1、6 |
| mall-server/src/test/java/com/mall/module/seckill/mq/SeckillConsumerDatabaseIT.java | 新建真实 MySQL 探针，Task 6 |
| mall-server/src/test/java/com/mall/module/seckill/mq/SeckillConsumerDatabaseTestConfig.java | 精简上下文与真实 Mapper 的测试委托，Task 6 |
| mall-server/src/test/java/com/mall/module/seckill/mq/SeckillDatabaseFixture.java | 本轮数据库测试夹具及限定清理，Task 6 |
| jmeter/run-saturation-steps.ps1 | 单档、准备余量、分批及辅助进程编排，Task 2–4 |
| jmeter/observe-seckill-results.ps1 | 新建流式结果观察器，Task 3 |
| jmeter/monitor-saturation.ps1、jmeter/summarize-saturation-run.ps1 | 指标采集与稳定性判定，Task 4 |
| scripts/seckill_throughput.py、scripts/test_seckill_throughput.py | 新建独立压测夹具、到期检查、锁采样和只读核对 CLI 及测试，Task 4 |
| scripts/test_seckill_result_observer.py | 新建本地假 HTTP 服务/流式 CSV 测试，Task 3 |
| scripts/test_jmeter_saturation.py | 运行器、监控和汇总回归，Task 2、4 |
| jmeter/README.md、docs/seckill-consumer-throughput-results.md、AGENTS.md | 使用说明、对照结果、权威测试基线，Task 8 |

必须按 Task 1→2→3→4A→4B→5→6→7→8 执行。Task 4 的夹具/核对与监控/判定分别完成测试循环。Task 5 完成之前不得后置库存 UPDATE；本计划不引入运行时切换新旧事务的业务开关。

命令均从仓库根目录执行。Maven 使用 `D:\JetBrains\IntelliJ IDEA 2026.2\plugins\maven-plugin\lib\maven3\bin\mvn.cmd`，Python 使用 `D:\Python\python.exe`。目标测试命令中的 `-Dsurefire.failIfNoSpecifiedTests=false` 允许上游模块没有同名测试。

### Task 1: 增加观测，保留原事务顺序

**Files:** 修改 SeckillMetrics.java、SeckillConsumer.java、SeckillConsumerTest.java；新建 SeckillMetricsTest.java（完整路径见文件表）。

**Interfaces:** 在 SeckillMetrics 定义嵌套枚举 `OrderTransactionOutcome { CREATED, REUSED, FAILED }`，以及 `void recordOrderCommitted()`、`void recordOrderTransaction(OrderTransactionOutcome outcome, long elapsedNanos)`、`void recordStockUpdate(long elapsedNanos)`、`void recordPostUpdateToCommit(long elapsedNanos)`。枚举对应 outcome 标签 created/reused/failed；后续监控读取设计中的四个指标名。consume 的公开签名保持不变。

- [ ] **Step 1: 编写失败测试。** SeckillMetricsTest 使用 SimpleMeterRegistry，测试提交计数、三种 outcome、计时单位及 0.99 分位存在；记录 5,000,000 ns 后断言对应 Timer count=1、totalTime(MILLISECONDS)=5。消费者新增 `shouldCountOnlyNewCommittedOrders`、`shouldNotCountReusedOrUnclaimedMessages`、`shouldNotCountWhenCommitThrows`、`shouldStillFinalizeAndAckWhenMetricsThrows`，断言计数只在真实事务管理器 mock 的 commit 成功返回之后发生，指标异常不发送 basicNack。

```java
assertEquals(1.0, registry.get("mall.seckill.orders.committed").counter().count());
assertEquals(1L, registry.get("mall.seckill.order.transaction").tag("outcome", "created").timer().count());
assertEquals(5.0, registry.get("mall.seckill.order.transaction").tag("outcome", "created").timer().totalTime(TimeUnit.MILLISECONDS));
```

- [ ] **Step 2: 运行红灯。** `& 'D:\JetBrains\IntelliJ IDEA 2026.2\plugins\maven-plugin\lib\maven3\bin\mvn.cmd' test -pl mall-server -am '-Dtest=SeckillMetricsTest,SeckillConsumerTest' '-Dsurefire.failIfNoSpecifiedTests=false'`。首次预期新接口尚未定义；补齐接口后确认消费者行为断言仍失败，区分编译失败与业务红灯。
- [ ] **Step 3: 最小实现。** 构造时注册新 Counter/Timer；按设计配置滚动分位。在每次 consume 的局部计时对象中保存 UPDATE 是否调用、调用耗时及成功返回时刻；分别计时 TransactionTemplate 调用与提交尾部。新订单计数在 execute 成功返回且 created=true 后、Redis/ACK 前记录。指标调用独立捕获 RuntimeException，不污染业务异常分支。此时仍是“扣库存→三次 INSERT→提交”，包括 ID 构造位置均不移动。
- [ ] **Step 4: 运行同一测试命令至绿色。** 同时运行现有 SeckillCompensationTaskTest，确认保留工作区已有竞争修复。查看源码差异，证明数据库 SQL 顺序未变。
- [ ] **Step 5: 复核并提交。** 仅暂存本轮指标、消费者及测试差异，建议提交信息 `feat: measure durable seckill order processing`；遵守全局暂存边界。

### Task 2: 单档长窗口、用户余量与分批 path

**Files:** 修改 jmeter/run-saturation-steps.ps1、scripts/test_jmeter_saturation.py；prepare-users.ps1 与 prepare-token-paths.ps1 的现有单次限制保留。

**Interfaces:** `New-SaturationPlan([int[]] Rates, [int] DurationSeconds)` 支持一档。保留 steps、sampleCount、totalSamples 的名义预算；新增 schemaVersion=2、usersRequired、每档 fixtureCount、preparationBatches。fixtureCount=ceil(sampleCount×1.10)，每批含 firstUserRow/count，count≤10,000，所有分配区间不重叠。五分钟 160 档名义 48,000、fixtureCount/usersRequired=52,800，批大小为 10,000×5+2,800。

- [ ] **Step 1: 编写失败测试。** 在现有测试类加入 test-only `read_plan(rates: list[int], seconds: int) -> dict` 包装 PlanOnly/Json，使用临时 .ps1 与 JSON 输入传递数组，不拼接复杂 -Command。`test_single_160_rps_300_seconds_has_52800_unique_fixtures` 断言一档、48,000 名义样本、52,800 用户、上述六个批次；默认阶梯仍是 25,200 名义样本、27,720 用户。增加边界取整、不重叠、空档/非递增多档拒绝、带空格输出路径及 CSV 提前耗尽测试。

```python
plan = read_plan([160], 300)
self.assertEqual(48000, plan["totalSamples"])
self.assertEqual(52800, plan["usersRequired"])
self.assertEqual([10000, 10000, 10000, 10000, 10000, 2800], [b["count"] for b in plan["steps"][0]["preparationBatches"]])
```

- [ ] **Step 2: 运行红灯。** `& 'D:\Python\python.exe' -m unittest discover -s scripts -p 'test_jmeter_saturation.py' -v`；预期旧运行器拒绝单档或超过 10,000 的总用户数。
- [ ] **Step 3: 最小实现。** 每批输出自己的临时 users.csv，调用现有 path 脚本时 Skip=0、Count≤10,000；校验批次和合并数。所有 path 合并后仍生成一个连续 Open Model 计划，Java sampler、keep-alive、code=0/WAITING 断言与 15 秒尾部等待保留。阶段归属按实际请求时间，不按预备批次行号。增加 JTL URL、开始时间和自动刷新设置；缺少完整夹具就不启动负载。使用 ProcessStartInfo.ArgumentList/CreateNoWindow 管理本轮辅助进程和带空格路径，保存其 PID，停止时只处理这些进程。
- [ ] **Step 4: 运行绿色验证。** 上述脚本测试通过；PlanOnly 的 160×300 JSON 产生 52,800 夹具预算，生成 XML 只有一个 Open Model group、预热关闭且保留业务断言。验证默认计划及既有假服务的连接复用回归。
- [ ] **Step 5: 复核并提交独立差异。** 建议 `test: support buffered single-stage seckill load`；涉及既有未提交文件时仅暂存可安全分离的本轮差异。

### Task 3: 抽样结果观察器

**Files:** 新建 jmeter/observe-seckill-results.ps1、scripts/test_seckill_result_observer.py；运行器的进程接入在 Task 4 完成。

**Interfaces:** 脚本参数 `BaseUrl, ItemId, TokenPathFile, JtlFile, OutputFile, StopFile, SampleEvery=50, PollIntervalMilliseconds=500, ObservationTimeoutSeconds=180`。输出 CSV 字段 `sampleOrdinal,path,userId,requestStartedAtMs,jtlReadAtMs,terminalObservedAtMs,status,visibleLatencyMs,readDelayMs,observationError`；status 为 SUCCESS/FAILED/UNRESOLVED/ENTRY_FAILED。path/userId 仅保存在本轮忽略目录，不输出 token。0 表示观察器正常结束，2 表示输入关联或采集失败。

- [ ] **Step 1: 编写失败测试。** 用 Python ThreadingHTTPServer 与临时追加式 JTL 验证 WAITING→SUCCESS、FAILED、NOT_FOUND 后成功、180 秒期限（测试可用短超时参数）、乱序完成、包含逗号/双引号/换行的 CSV、半条记录/半个 UTF-8 字符随后补全，以及停止标记出现后仍读取完整尾部。100 个执行样本只抽第 50/100 个，非 Execute Seckill 标签不占序号。错误 itemId、重复 path、未知 path、外部主机 URL 必须报告关联失败，不能发起未经映射的请求。

```python
self.assertEqual(2, len(observations))
self.assertEqual([50, 100], sorted(int(row["sampleOrdinal"]) for row in observations))
self.assertTrue(all(row["status"] in {"SUCCESS", "FAILED"} for row in observations))
```

- [ ] **Step 2: 运行红灯。** `& 'D:\Python\python.exe' -m unittest discover -s scripts -p 'test_seckill_result_observer.py' -v`，预期观察器不存在或未实现记录关联。
- [ ] **Step 3: 最小实现。** 用可读共享文件流和持久 UTF-8 解码器增量消费完整 CSV 记录，保留未完成尾部；依据 JTL 的同源 URL 提取 itemId/path，再查本轮 token/path 映射。JWT subject 只作关联，认证仍交由 API 校验。复用 HttpClient，以有界并发维护多个观察项，GET 固定 BaseUrl 下 `/api/seckill/result/{itemId}`，不重发执行请求。终结后只写一行；StopFile 表示 JMeter 已停止生产，先读完已落盘的完整尾部，再停止纳入新样本，已有观察项继续到终结或各自期限。EOF 后残缺的记录标为输入失败。记录实际轮询/读取延迟与查询数，统计采集错误而不是把错误算成功。
- [ ] **Step 4: 运行绿色验证。** 同一测试命令通过，断言假服务只收到结果 GET，输出无 token/密码，开始时间/读取延迟和成功可见延迟可独立核对；流式测试不能重新解析整个历史 JTL。
- [ ] **Step 5: 提交本轮新文件。** 建议 `test: observe sampled seckill completion latency`。

### Task 4A: 独立夹具、有效期检查与最终核对

**Files:** 新建 scripts/seckill_throughput.py、scripts/test_seckill_throughput.py；运行器和汇总的接入在 Task 4B 完成。

**Interfaces:** Python CLI 子命令 prepare/preflight/locks/verify，共用 `--run-directory`，目录须在本仓库 jmeter/runs/ 下。公开函数 `prepare_fixture(run_directory: Path, run_id: str, initial_stock: int, environment: Mapping[str,str]) -> dict`、`preflight_paths(run_directory: Path, required_remaining_seconds: int, environment: Mapping[str,str]) -> dict`、`sample_locks(run_directory: Path, environment: Mapping[str,str], stop_file: Path, interval_seconds: float=1.0) -> None`、`verify_run(run_directory: Path, environment: Mapping[str,str]) -> dict`。prepare 生成 fixture.json；verify 只读数据库/Redis并生成 consistency.json 与 final-outcomes-by-stage.csv。成功退出 0；核对差异/未终结/输入无效退出 2，并保留证据。

fixture.json 的 schemaVersion=1，字段含 runId、merchantId/categoryId/productId/skuId/activityId/itemId、initialStock、createdIds，所有 ID 为十进制字符串。每个 run 创建新的关联数据，碰到已存在 ID 就拒绝，不 UPSERT 重置库存。SQL 连接参考现有 after_sales_eval_db.py 的配置和原生 MySQL 调用模式，但不导入其售后夹具协议。使用环境变量提供口令，不放命令行或报告；mysql.exe 默认 `D:\MySQL\MySQL Server 8.0\bin\mysql.exe`。Redis 用标准库 socket 的有限 RESP 客户端，命令限定 AUTH/SELECT/GET/MGET/PTTL/ZCARD，SELECT 固定 1，分批/流水线读取，禁止 KEYS/FLUSHDB。

consistency.json 至少包含 `schemaVersion,runId,itemId,apiAttempted,apiAccepted,dbOrders,dbQuantity,dbStock,redisStock,redisSuccess,redisWaiting,redisFailed,missing,duplicateOrders,orphanOrderItems,pending,consistent`。每个 JTL 实际执行用户都参与核对，包括入口失败的用户；未使用余量不参与。final-outcomes-by-stage.csv 按真实请求开始时间分组输出 API 接受数、最终成功/取消/未终结，不把完成顺序当作请求顺序。

- [ ] **Step 1: 编写失败测试。** 测试 fixture 冲突不更新旧行、所有读/写限定本轮 ID、52,800 路径有效性与大 ID 无精度损失、quantity=2 的库存求和、历史商品/未执行余量不参与核对、乱序 JTL 的用户归属、入口失败后出现持久订单及未终结请求。非 InnoDB 表或缺少完整唯一索引必须拒绝。quantity=2 用初始库存 3、1 笔订单的数据核对以下断言。实际事务回滚/竞争由 Task 6 的真实测试承担，此处测试核对协议。

```python
self.assertEqual(2, report["dbQuantity"])
self.assertEqual(1, report["dbStock"])
self.assertEqual(report["dbStock"], report["redisStock"])
self.assertTrue(report["consistent"])
```

- [ ] **Step 2: 运行红灯。** `& 'D:\Python\python.exe' -m unittest discover -s scripts -p 'test_seckill_throughput.py' -v`，预期新核对接口不存在。
- [ ] **Step 3: 最小实现。** 先核对库存/三张订单表为 InnoDB，并确认 seckill_order 在完整 `(user_id,seckill_item_id)` 两列上存在唯一索引。prepare 按 init.sql 创建独立商家、商品链和活动，initialStock=1,000,000；保留历史数据。preflight 解析 JWT subject/exp 并流水线核对真实 path PTTL，必须覆盖 totalDuration+15+180+60 秒（最后 60 秒为准备安全余量）；需要刷新时明确返回受影响行号，运行器清空这些行的旧 token 并重新登录/生成 path 后再检查，未通过不能预热或发压。locks 每秒记录本轮 item 的 granted/waiting 与全局锁等待窗口差值。verify 依据实际 JTL URL 关联 JWT subject，查本轮三张订单表和数量、Redis result/stock/pending；重复执行用户、关联缺失、孤立记录和差异均拒绝。NULL/空值不是零。
- [ ] **Step 4: 运行绿色验证。** CLI tests 全部 OK；针对输入/HTTP/Redis/MySQL 错误，核对日志和异常文本不包含凭据。prepare 用一个数据库事务创建关联行，失败不能重置旧夹具；verify/preflight/locks 不写业务数据。
- [ ] **Step 5: 提交本轮新文件。** 建议 `test: add isolated seckill throughput fixtures and oracle`。

### Task 4B: 实际提交指标与容量判定

**Files:** 修改 jmeter/monitor-saturation.ps1、jmeter/summarize-saturation-run.ps1、jmeter/run-saturation-steps.ps1、scripts/test_jmeter_saturation.py。

**Interfaces:** 消费 Task 1 指标、Task 3 观察 CSV 和 Task 4A 产物/CLI。metrics.csv 保留旧列，新增 `jvmStartedAtMs,ordersCommitted,commitsSampledAtUtc,orderTransactionCreatedCount,orderTransactionCreatedTotalSeconds,orderTransactionCreatedP99Ms,stockUpdateP99Ms,postUpdateToCommitP99Ms,metricError`。commitsSampledAtUtc 在读取 Counter 后立即记录。运行前/窗口边界/结束后均留样本，以 counter 差值计算提交数与 TPS。分位序列通过 Actuator 的 percentile meter 读取，按返回 baseUnit 转毫秒，不从 count/total/max 估算；jvmStartedAtMs 来自 process.start.time，并按返回单位统一成毫秒。应用启动时刻变化、计数下降、缺字段、采集间隔超过 2 秒均使正式容量判定无效。summary.csv 保留原列，新增 `committedInWindow,committedRps,commitWindowStartUtc,commitWindowEndUtc,finalCommittedOrders,finalTimeoutCancelled,finalWaiting,visibleSamples,visibleUnresolved,successfulVisibleP99Ms,orderTransactionP99Last60MinMs,orderTransactionP99Last60MaxMs,measurementValid,correctnessPassed,stablePassed,invalidReasons`；另外输出库存 UPDATE/提交尾部 P99 的同名结构范围和 10 秒队列块数据。60 秒探索档可以 measurementValid=true，但必须 stablePassed=false 并注明窗口不足五分钟；不能把探索档直接套入 [60,180)/[180,300) 判定。

- [ ] **Step 1: 编写失败测试。** 监控假服务提供 COUNT=100→110 与分位 VALUE=0.025 seconds，断言增量 10 和 25 ms。汇总测试包含 counter 复位、启动时刻变化但计数未下降、缺分位、HTTP 全成功但最终取消、窗口外提交、已有旧格式产物、队列均值增长 16/17 条边界、15 秒内/外排空和未终结请求。

```python
self.assertEqual(10, int(row["committedInWindow"]))
self.assertEqual(25.0, float(row["orderTransactionP99Last60MinMs"]))
self.assertEqual("false", invalid_row["measurementValid"].lower())
self.assertEqual("false", cancelled_row["stablePassed"].lower())
```

- [ ] **Step 2: 运行红灯。** `& 'D:\Python\python.exe' -m unittest discover -s scripts -p 'test_jmeter_saturation.py' -v`，预期旧监控无新指标，旧汇总无最终容量判定。
- [ ] **Step 3: 最小实现并接入运行器。** 接入 Task 3 观察器、Task 4A 锁采样/预检/核对和新版监控，在全部输入/指标验证后只预热正式商品一次；采集客户端复用连接。JMeter 结束后保留监控至异步终结（最长 180 秒），再停本轮进程、核对和汇总。旧格式产物继续输出原汇总列，但新增判定标为缺证据。稳定均值区间采用 [180,300) 对 [60,180)，15 秒排空单独判定。提交窗口数与请求来源档最终订单数分别命名：取档位起止边界之前最后一个 Counter 样本，相减后按这两个样本的实际时间差计算 committedRps，并输出 commitWindowStartUtc/EndUtc，不把采样分辨率包装成精确逐订单提交时刻；缺边界样本则无效。整轮从发压前到异步终结后的 counter 差值须等于本轮数据库新订单数。滚动 P99 输出时间序列/范围，抽样 SUCCESS 用 nearest-rank 算分位，失败/UNRESOLVED 单列。
- [ ] **Step 4: 运行绿色验证。** saturation、observer、CLI 三组脚本测试全部 OK，假服务端到端执行能生成三个判定字段；采集失效/核对差异不能生成 stablePassed=true。
- [ ] **Step 5: 复核并提交独立差异。** 建议 `test: report verified durable seckill throughput`，遵守全局暂存边界。

### Task 5: 保存原事务顺序的可比基线

**Files:** 不修改业务代码；仅在忽略目录建立本轮比较目录、baseline.jar、baseline-build.json、输入及观测产物。

**Interfaces:** baseline-build.json 包含 schemaVersion=1、variant=baseline、gitHead、sourceHashes、jarSha256、builtAtUtc、JDK/Maven 版本；sourceHashes 包含参与编译的 main 源码及资源、相关未提交补偿修复的摘要，不保存配置密钥。后续 Task 7 只运行该 jar，不从优化后的源码重新生成基线。

- [ ] **Step 1: 核对基线边界。** 对比 Task 1 前后的 SeckillConsumer，证明仍先扣库存，再 INSERT 三表；工具为 Task 1–4 的同一版本。保存当前工作区清单，禁止回到缺少既有修复的 HEAD 重新构建。
- [ ] **Step 2: 运行测试并打包。** `& 'D:\JetBrains\IntelliJ IDEA 2026.2\plugins\maven-plugin\lib\maven3\bin\mvn.cmd' package`，要求所有实际运行的默认测试通过；本轮尚未创建 Task 6 的新顺序红灯测试。停止占用目标 jar 的本轮进程后再打包，不能终止未知进程。
- [ ] **Step 3: 保存基线。** 将 mall-server/target/mall-server-1.0.0.jar 复制到本轮目录的 baseline.jar，记录 SHA-256、源码摘要与构建结果；文件已存在就拒绝覆盖。核对 jar 的 Boot 启动类及新观测接口可用。
- [ ] **Step 4: 预检环境。** 确认 MySQL80、RabbitMQ 可用并保持本轮 WSL keepalive。本轮 API 使用空闲的 localhost:8082；创建独立 Redis 容器 mall-throughput-redis，映射 localhost:6380，复用本机 redis 容器的确切镜像 ID，不拉取或升级镜像；两组均设置 SPRING_DATA_REDIS_HOST=localhost、SPRING_DATA_REDIS_PORT=6380、SPRING_DATA_REDIS_DATABASE=1。补偿扫描使用全局商品登记集合，因此不能让其他应用共享本轮 Redis 实例。RabbitMQ 使用专属 vhost mall-throughput-eval，必要时通过本机 rabbitmqctl 创建并仅授权运行账号该 vhost，两组设置相同 SPRING_RABBITMQ_VIRTUAL_HOST，保留既有 vhost/队列。本轮应用雪花身份使用 (worker=30,datacenter=30)，数据库 IT 使用 (31,31)；启动前确认未与其他实例重用。设置设计要求的必需环境变量，凭据只在进程环境中。只启动/停止本轮进程，基线与优化版不能同时消费同一队列。
- [ ] **Step 5: 验证基线可启动并记录。** 用 loadtest profile 启动保存的 jar，检查指标入口、新提交计数初始值、MQ consumer 数为 8，队列/pending 为空。使用独立预检商品与少量合法订单确认分位序列及单位可读；正式统计从新窗口 counter 起值计算，预检商品/用户不复用。随后停止本轮应用，此步不运行正式负载或提交本轮产物。

### Task 6: 后置库存 UPDATE，并证明真实事务原子性

**Files:** 修改 SeckillConsumer.java、SeckillConsumerTest.java；新建 SeckillConsumerDatabaseIT.java、SeckillConsumerDatabaseTestConfig.java、SeckillDatabaseFixture.java（路径见文件表）。SeckillItemMapper SQL 不改。

**Interfaces:** consume/message 接口保持不变，沿用 Task 1 指标。DatabaseIT 使用 `@EnabledIfEnvironmentVariable(named="SECKILL_CONSUMER_DB_TEST", matches="true")`，不使用包围用例的测试事务。TestConfig 只启用 DataSource/MyBatis-Plus/事务和 Consumer，不引入 MallApplication，不启动 Rabbit/Redis 自动配置、监听器或调度；Redis 状态适配器与 Channel 在测试边界打桩，Mapper/事务管理器真实。测试委托参考 EvaluationProbeConfiguration 的“调用真实 Mapper 后才注入故障”模式，按本轮 fixture ID 限定。Fixture 只清理自己创建的实体关系，不修改默认测试环境。

- [ ] **Step 1: 编写红灯回归。** 单元 `shouldWriteAllOrderRowsBeforeConditionalStockUpdate` 通过 InOrder 校验 order→order_item→seckill_order→decrementStock→commit→finalize→ACK；库存不足测试改为“事务 rollback，三表写入已尝试，不 finalize/ACK”。加入真实 IT `shouldRollbackAllRowsAfterInsufficientStock`、`shouldRollbackAfterSecondAndThirdInsertFailures`、`shouldCreateExactlyOneOrderForLastUnit`、`shouldReuseExistingOrder`、`shouldResolveLegacyQuantityTwoSnapshot`、`shouldNotHoldStockLockWhileOrderInsertIsPaused`。

```java
InOrder writes = inOrder(orderMapper, orderItemMapper, seckillOrderMapper, seckillItemMapper);
writes.verify(orderMapper).insert(any(Order.class));
writes.verify(orderItemMapper).insert(any(OrderItem.class));
writes.verify(seckillOrderMapper).insert(any(SeckillOrder.class));
writes.verify(seckillItemMapper).decrementStock(anyLong(), any());
```

- [ ] **Step 2: 验证旧顺序确实失败。** 运行目标单元命令与显式 IT 命令：`& 'D:\JetBrains\IntelliJ IDEA 2026.2\plugins\maven-plugin\lib\maven3\bin\mvn.cmd' test -pl mall-server -am '-Dtest=SeckillConsumerDatabaseIT' '-Dsurefire.failIfNoSpecifiedTests=false'`（进程环境 SECKILL_CONSUMER_DB_TEST=true，雪花身份 31/31）。屏障暂停第一次订单写入，另一用户必须在 5 秒内完成；旧代码会等库存锁，因该断言失败。所有 latch/Future 在 finally 释放并等待退出，最长 20 秒；不能用无限 sleep 伪造竞争。
- [ ] **Step 3: 最小实现。** 保留查重与旧快照解析；提前构建全部 ID/金额/实体，三次 INSERT 完成后执行原条件库存 UPDATE，影响行数非 1 就抛异常，再交由 TransactionTemplate 提交。UPDATE 后只返回处理结果，不执行其他业务 SQL 或指标记录；沿用 Task 1 的提交后观测和 Redis/ACK 流程。
- [ ] **Step 4: 运行绿色验证。** 目标单元与真实 IT 通过；IT 必须实际运行而非跳过。通过新数据库连接核对：库存 0 场景三表无持久行；后两次 INSERT 故障无残留；两用户争抢库存 1 恰好 1 笔完整订单、stock=0；旧消息 quantity=2 扣 2；重复消息不重扣；暂停写入时另一用户可提交。再运行完整默认 `test`，记录测试数量和报告时间。
- [ ] **Step 5: 提交仅本轮业务/测试差异。** 建议 `perf: shorten seckill stock row lock duration`。基线 jar 和 Task 1–4 工具不得因这一步被覆盖或改成其他版本。

### Task 7: 同机对照和五分钟挑战

**Files:** 本轮忽略目录中的 optimized.jar、optimized-build.json、每轮 fixture/plan/JTL/metrics/observations/locks/consistency/summary；不在此任务混入新调优代码。

**Interfaces:** 两份 build manifest 的业务差异仅为 Task 6；工具摘要一致。结果使用 Task 4 的 measurementValid/correctnessPassed/stablePassed，不用 API 接受数代替订单提交数。

- [ ] **Step 1: 构建优化版并固定条件。** Task 6 的完整默认测试和显式 IT 通过、源码摘要未变化时，执行 `& 'D:\JetBrains\IntelliJ IDEA 2026.2\plugins\maven-plugin\lib\maven3\bin\mvn.cmd' package '-DskipTests'`，保存 optimized.jar、测试证据和摘要；若源码变化，先运行受影响检查。核对配置、JDK/JVM、MySQL/Redis/MQ 版本、资源和 vhost；相同 JVM 参数，不同时运行两份应用。前一轮 MQ、DLQ、pending 未终结不能启动下一轮。
- [ ] **Step 2: 准备独立夹具。** 各轮调用 Task 4A prepare，按名义预算×1.10准备新用户；现有 prepare-users.ps1 单次上限 30,000，52,800 用户分成 30,000/22,800 两批，UsernamePrefix 使用短 run 标识加批号并合并 users.csv。用户名、phone 唯一及默认地址均验证，不复用历史商品 006–009。必须执行 jmeter/prepare-admin-token.ps1 重新取得并验证本轮 SUPER_ADMIN token，口令来自 LOADTEST_ADMIN_PASSWORD；path/JWT 预检通过后才预热和发压。全部显式传 BaseUrl http://localhost:8082、Vhost mall-throughput-eval，CLI 的 Redis 环境与应用相同（localhost:6380、DB1）。
- [ ] **Step 3: 运行相同阶梯。** 基线与优化版依次运行 20/40/80/120/160、各 60 秒的单个连续计划，每组使用新商品/用户、1,000,000 库存及同一观测工具。工具返回采集无效或一致性错误时保存证据并停止升压。合法 overload 的最终取消要如实记录，不能删去失败样本。
- [ ] **Step 4: 运行独立五分钟对照。** 用新夹具依次运行两份 jar 的单档 160×300；若稳定判据未通过，按设计补测 120 或 80×300，每轮重新准备预算及 10% 余量。执行时等待工具分段返回并至少每 60 秒给用户有意义的进展，不用一次长阻塞等待整个准备或运行。连续五分钟不能由多段短测拼接。
- [ ] **Step 5: 解释并核对。** 比较实际窗口提交 TPS、来源档最终结果、库存 UPDATE/提交尾部滚动 P99、API P99、抽样结果可见 P99、队列增长和本轮行锁样本。每组核对初始库存−sum(quantity)=DB 库存=Redis 库存、订单数=Redis SUCCESS、重复/孤立为 0、全部请求终结。160 档未通过就报告实际通过档位；没有通过更高稳定档不能宣称持续吞吐上限已提高。结束时停止本轮应用/观察器/监控和独立 Redis 容器，保留原始数据及容器持久状态，不停止用户原有服务。仅在不会影响其他活动应用的 WSL 服务依赖时停止本轮 keepalive，否则保留并在交付中说明其 PID。

### Task 8: 验证交付与结果文档

**Files:** 新建 docs/seckill-consumer-throughput-results.md；更新 jmeter/README.md、AGENTS.md 权威测试基线；保留历史进度记录的事实。

**Interfaces:** 报告区分基线/优化版、环境与源码摘要、测量有效性、实际订单提交 TPS、最终成功/取消、各 P99 的窗口/精度和五分钟稳定判定；链接已提交设计/计划。原始目录只作本机索引，不把凭据或逐请求记录搬入报告。

- [ ] **Step 1: 运行最终适配检查。** Task 6 之后有新变更才重复相应测试；最终默认 `package`、显式数据库 IT 及三组脚本测试必须覆盖交付状态。检查新增 IT 没有被 skip，统计新生成 Surefire 报告并将 opt-in 数据库测试单独标注。
- [ ] **Step 2: 写出实际结果。** 填写上述字段、所有未通过或无效档的原因及处理方式，保留无提升结论的可能；不将 2026-10-08 的旧结果冒充本轮基线，不承诺万级或多实例容量。
- [ ] **Step 3: 更新用法和权威数字。** README 说明单档、10% 用户余量、分批、预检与结果观察；AGENTS 只更新权威测试节，确认文件小于 32,768 字节，不散落测试数。
- [ ] **Step 4: 审查完整差异。** 按执行方式完成独立最终审查，重点是原子性、提交后确认、指标失败隔离、用户/商品隔离、阶段关联和容量判定。修正实际发现的问题并运行匹配检查。
- [ ] **Step 5: 交付。** 仅提交本轮可独立暂存的文件/差异，建议 `docs: report seckill consumer throughput comparison`；列出仍保留的既有及重叠工作树改动。给用户可点击的报告、验证结果、实测提升或限制，不推送或创建未请求的 PR。

## 计划自检与执行交接

设计中的事务、失败回滚、旧消息兼容由 Task 1/6 覆盖；计时和计数由 Task 1/4 覆盖；结果可见尾延迟由 Task 3/4 覆盖；长窗口/余量/夹具隔离由 Task 2/4/7 覆盖；同机基线先冻结由 Task 5/7 覆盖；五分钟验收、最终一致性和文档由 Task 4/7/8 覆盖。Review Focus 五类输入均有对应测试。

推荐本聊逐项执行（Native）：工具、指标、基线冻结与事务调整有严格先后关系，统一维护这些边界更便于控制实验变量。另一种方式是子代理逐任务实现并逐任务独立审查（Subagent-driven），需要更多上下文和审查轮次。用户审阅本计划并选择执行方式后再实施；当前不创建子代理、不修改业务代码、不启动真实负载。

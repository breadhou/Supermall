# 秒杀 JMeter 压测

> 当前统计和验收口径、公开项目对照及历史结果重读见
> [秒杀压测口径与对照](../docs/seckill-benchmark-methodology.md)。历史记录保留当时的原判定；
> 接口总吞吐、排队接收量和最终订单提交量分别报告，不能互相替代。
> 2026-11-14 实测发现订单结果与库存不一致，详情见[原始报告](../docs/seckill-benchmark-20261114.md)和[修复与复测报告](../docs/seckill-benchmark-followup-20261114.md)；
> 2026-12-22 批量消费、批量锁与全栈并发优化后的六轮实机探测（单行 1,000 / 4 桶 1,500–2,200 req/s）见[2026-12-22 并发优化与压测报告](../docs/seckill-concurrency-optimization-20261222.md)。

这组文件针对当前接口链路：

```text
登录 → 获取动态路径 → 对齐并发 → Lua 预扣库存 → RabbitMQ 异步下单 → 轮询结果
```

## 隔离冒烟和五分钟持续测试

先用 [local-supermall](../.agents/skills/local-supermall/SKILL.md) 启动 `loadtest` profile。将 MySQL、RabbitMQ 和管理员登录凭据通过本地环境变量传入。冒烟另需 `LOADTEST_PASSWORD`，运行 `jmeter/smoke-seckill.ps1 -RunId <唯一名称> -BaseUrl http://localhost:18083`。加 `-InitialStock 3` 可用相同链路验证售罄响应。

持续测试为每档建立独立目录、商品和用户。下面以 40 req/s 为例，按实际端口调整 `$base`。

```powershell
$run = Join-Path $PWD 'jmeter/runs/sustained-40-example'
$base = 'http://localhost:18083'
New-Item -ItemType Directory -Path $run
python scripts/seckill_throughput.py prepare --run-directory $run --run-id sustained-40-example --initial-stock 1000000
python scripts/prepare_seckill_users.py --run-directory $run --base-url $base --count 13500
python scripts/prepare_sustained_plan.py --run-directory $run --base-url $base --rate 40
& jmeter/prepare-admin-token.ps1 -BaseUrl $base -Username $env:LOADTEST_ADMIN_USERNAME -Password $env:LOADTEST_ADMIN_PASSWORD -OutputFile "$run/admin-token.csv"
python scripts/seckill_throughput.py preflight --run-directory $run --required-remaining-seconds 555
```

确认 `preflight.json` 中 `ready` 为真。批量夹具用户使用本地 C 端签名配置和真实 path API，账号没有可用登录密码。发压前分别在终端启动以下采集命令，创建同一 `monitor-stop` 文件即可停止。

高流量售罄探针可以新建库存为 3 的商品，用 `--rate 150 --duration 35` 生成计划，准备至少 5,600 个新用户，并把预检剩余有效期设为至少 290 秒。

```powershell
python scripts/seckill_metrics.py --base-url $base --token-file "$run/all-token-paths.csv" --output "$run/metrics.csv" --runtime-output "$run/runtime-metrics.jsonl" --stop-file "$run/monitor-stop"
python scripts/seckill_throughput.py locks --run-directory $run --stop-file "$run/monitor-stop"
```

JMX 的 setup 组负责预热一次。XML JTL 保留响应体，售罄响应会按业务码计入入口统计。队列排空后执行最终一致性核对。

```powershell
$item = (Get-Content -Raw -LiteralPath "$run/fixture.json" | ConvertFrom-Json).itemId
$jmeter = 'D:/tools/apache-jmeter-5.6.3/bin/jmeter.bat'
$arguments = @('-n', '-t', "$run/sustained.jmx", '-l', "$run/raw.jtl", '-j', "$run/jmeter.log",
    "-Jport=$(([uri]$base).Port)", "-JitemId=$item", "-JtokenPathFile=$run/all-token-paths.csv",
    "-JadminTokenFile=$run/admin-token.csv", '-Jjmeter.save.saveservice.output_format=xml',
    '-Jjmeter.save.saveservice.response_data=true', '-Jjmeter.save.saveservice.url=true')
& $jmeter @arguments
python scripts/seckill_jtl_summary.py "$run/raw.jtl" --oracle-output "$run/results.jtl"
python scripts/seckill_throughput.py verify --run-directory $run
```

独立消费者部署时，API 实例使用 `--mall.seckill.consumer.enabled=false`，消费者保持默认值，采集命令加 `--consumer-url` 指向消费者的 Actuator。升级一致性修复时先退出旧版本消费者和补偿进程，再启动新版本。各实例使用独立雪花 ID 配置。

库存分桶和限流使用独立夹具，运行方式与本轮结果见[库存热点对照](../docs/seckill-stock-throughput-20261115.md)。

## 1. 先准备独立压测数据

使用 IDEA 的数据库控制台或 MySQL 客户端执行：

```text
jmeter/prepare-seckill-data.sql
```

脚本使用 `910000000000000006` 作为压测秒杀商品 ID，库存为 1,000,000，活动窗口从当前时间开始持续 2 小时。它不会修改之前集成测试使用的 `900000000000000006`。

脚本可以重复执行，但同一个压测商品已经产生订单后，建议更换脚本中的整组 `91000000000000000x` ID，避免旧用户的“一人一单”记录影响下一轮。

## 2. 创建用户和默认地址

在项目根目录执行：

```powershell
$env:LOADTEST_PASSWORD = '<你的压测密码>'
powershell -ExecutionPolicy Bypass -File .\jmeter\prepare-users.ps1 `
  -UserCount 100 -Password $env:LOADTEST_PASSWORD
```

脚本会调用当前运行中的应用注册用户、创建默认地址，并生成 `jmeter/users.csv` 和单独的 `jmeter/setup-user.csv`。

`-Password` 是**必填参数，没有默认值**——刻意如此。默认口令会被遗忘，最终在某次部署中变成人尽皆知的凭据。请用环境变量传入，不要把口令写进命令行记录或本文件。

生成的 `jmeter/*.csv` 含明文口令，已在 `.gitignore` 中整体排除；不要用 `git add -f` 强制加入。

每个线程需要一行不同的用户；秒杀消费者没有地址时会落入死信队列，因此默认地址是必需的。

## 2.5 准备管理员 token（库存预热用）

**库存预热自阶段九起收归平台管理端**：`POST /api/admin/seckill/items/{itemId}/preheat`，需要 `SUPER_ADMIN` 的 token。原 C 端路径 `/api/seckill/{itemId}/preheat` 已移除——它只要求已登录，任何注册用户都能把 Redis 库存重置为数据库快照，秒杀进行中调用会让可预占数量凭空增加，是超卖路径。

压测计划里的预热步骤因此不能再使用普通用户 token。先生成管理员凭据：

```powershell
$env:MERCHANT_ADMIN_PASSWORD = '<平台管理员口令>'
powershell -ExecutionPolicy Bypass -File .\jmeter\prepare-admin-token.ps1 `
  -BaseUrl http://localhost:8080 -Password $env:MERCHANT_ADMIN_PASSWORD
```

脚本调用 `/api/admin/login` 校验角色确为 `SUPER_ADMIN` 后生成两个文件：

- `jmeter/admin-token.csv`（`adminToken`）——供 `seckill-execute-qps.jmx`、`seckill-sustained-qps.jmx` 直接使用
- `jmeter/admin-credentials.csv`（`adminUsername,adminPassword`）——供 `seckill-load-test.jmx` 自己换 token

两个文件都被 `.gitignore` 的 `jmeter/*.csv` 排除。

> 应用的商家端 JWT 密钥由 `MERCHANT_JWT_SECRET` 环境变量提供，缺失时应用无法启动；管理员 token 由同一密钥签发，两者需同时可用。

## 3. 先做小流量验证

```powershell
$jmeter = 'D:\tools\apache-jmeter-5.6.3\bin\jmeter.bat'
& $jmeter -n `
  -t .\jmeter\seckill-load-test.jmx `
  -JitemId=910000000000000006 `
  -Jthreads=10 -JrampUp=10 -Jduration=20 `
  -JusersFile="$((Resolve-Path '.\jmeter\users.csv').Path)" `
  -l .\jmeter\results\smoke.jtl `
  -e -o .\jmeter\report\smoke
```

确认应用日志、MySQL 订单、Redis DB1 库存和 RabbitMQ 主/死信队列均正常后，再提高并发。

## 4. 推荐的第一轮正式压测

```powershell
New-Item -ItemType Directory -Force .\jmeter\results, .\jmeter\report | Out-Null
$jmeter = 'D:\tools\apache-jmeter-5.6.3\bin\jmeter.bat'
$users = (Resolve-Path '.\jmeter\users.csv').Path
& $jmeter -n `
  -t .\jmeter\seckill-load-test.jmx `
  -JitemId=910000000000000006 `
  -Jthreads=100 -JrampUp=30 -Jduration=60 `
  -JusersFile="$users" `
  -l .\jmeter\results\seckill-100t.jtl `
  -e -o .\jmeter\report\seckill-100t
```

测试计划的预热线程组只执行一次，主线程组再读取同一份用户 CSV。**不要把预热接口放进主线程循环**，否则会不断重置 Redis 库存，测试结果无效（这正是不该把它留在 C 端的原因之一）。

## 5. 查看结果

- `jmeter\report\seckill-100t\index.html`：HTML 汇总报告。
- `jmeter\results\seckill-100t.jtl`：原始采样结果。
- 重点关注秒杀执行接口的吞吐量、P95/P99、错误率，以及最终 `SUCCESS/FAILED` 数量。

压测期间不要删除 Redis DB1 的其他业务数据；测试计划只访问秒杀接口，压测数据使用独立 ID。

## 执行接口 QPS 阶梯测试

本地持续压测可使用 `loadtest` profile 将动态 path 有效期放宽到 15 分钟：

```text
java -jar mall-server.jar --spring.profiles.active=loadtest
```

生产环境不启用该 profile，默认 path 有效期保持 60 秒。

若要排除登录和动态路径生成对结果的影响，可先为某个活动准备 JWT 和动态路径：

```powershell
powershell -ExecutionPolicy Bypass -File .\jmeter\prepare-token-paths.ps1 `
  -ItemId 940000000000000000 -Count 500
```

然后执行 `seckill-execute-qps.jmx`。该计划只测合法的执行请求，会继续经过 Lua、RabbitMQ 和订单消费者；每次测试必须使用尚未参与该活动的用户和足够库存。

## 当前进度（2026-07-31）

- 第一轮 100 线程全链路压测已完成：30 秒升压、60 秒窗口，402 个采样全部 HTTP 成功，100 个新用户生成 100 条秒杀订单，MySQL/Redis 库存由 978 降至 878，主队列和死信队列均清空。
- 纯执行突发压测中，450 并发最后一轮 450/450 业务成功，平均 219.8ms、P95 345ms、P99 388ms，约 2,103 瞬时 QPS；455/460/475 并发出现部分 `HttpHostConnectException`。该结果是本机突发边界，不代表稳定持续 QPS。
- 秒杀入口优化已提交为 `ba495db`：执行阶段使用 Redis 快照和 Lua 原子预占，publisher confirm 成功后才返回 `WAITING`，并加入 pending/死信补偿和指标。
- 本地 `loadtest` profile 将动态 path 有效期设为 15 分钟，生产默认仍为 60 秒；压测仍需使用全新用户和足够库存。
- 截至 2026-07-31，MySQL、Redis、RabbitMQ 测试环境曾关闭，因此当时未执行稳定到达率压测或多实例压测；2026-08-11 已恢复环境并完成新的突发压测，结果见下节。

## 2026-08-11 真实突发压测记录

- 应用使用 `loadtest` profile 运行在 `http://localhost:8081`；MySQL、Redis、RabbitMQ 均已启动。
- 本轮使用独立 `itemId=994000000000000006`，每轮预热库存为 1,000,000。

| 档位 | 执行请求 | 连接失败 | 成功请求平均耗时 | 成功请求最大耗时 |
|------|----------|----------|------------------|------------------|
| 100 线程，30 秒升压 | 100/100 | 0 | 60.2 ms | 96 ms |
| 200 线程，30 秒升压 | 200/200 | 0 | 102.4 ms | 169 ms |
| 400 线程，30 秒升压 | 380/400 | 20，全部为 `HttpHostConnectException` | 152.0 ms | 220 ms |

三轮均在各自预热后执行，成功请求/订单分别为 100、200、380；最终检查时数据库库存和 Redis 库存均为 999,320；`seckill_order` 累计 680 条且 `distinct user` 为 680；RabbitMQ 主队列、死信队列和 Redis pending 均为 0。

这仍是线程对齐的一次性突发压测，不能作为持续 QPS 结论。400 线程的 20 个失败均为连接建立失败，不是业务层错误。下一步使用新的恒定吞吐压测计划，再验证稳定到达率，并分别统计 HTTP 接收 QPS 与订单落库 QPS。

## 2026-08-14 恒定吞吐单机基线

- `seckill-sustained-qps.jmx` 已改用 JMeter 内置 `PreciseThroughputTimer`。`ConstantThroughputTimer` 的共享模式在本计划中未生效，不能继续使用；JMeter 5.6.3 在 JDK 22 下也不再依赖 JSR223/Groovy 脚本。
- 计时器校准使用 `itemId=997000000000000006`，100 个合法请求首尾跨度约 4.8 秒且无 HTTP 错误；该商品只用于校准，不能作为性能结果。
- 正式测试使用全新 `itemId=998000000000000006`、1,000 个新用户、1,000,000 库存，1,000 个执行请求在 59.671 秒内完成，实际到达率 16.76 req/s（1,000 samples/min），HTTP 错误 0，平均 10.89 ms，P95 18 ms，P99 23 ms，最大 36 ms。
- 测试结束后 `seckill_item` 和 Redis DB1 库存均为 999,000；新增秒杀订单 1,000 条且用户去重数为 1,000；RabbitMQ 主队列/死信队列、Redis pending 均为 0，publisher confirm/ack/nack 无异常。
- 随后使用全新 `itemId=999000000000000006` 做短时高率探针：1,000 个合法请求在 1.050 秒内完成，实际约 952.38 req/s，HTTP 错误 0，平均 56.15 ms，P95 210 ms，P99 244 ms，最大 255 ms；DB/Redis 库存均为 999,000，订单 1,000 条且用户去重，MQ/pending 均清空。
- Windows 主机本轮最低可用内存约 3.02 GB，JVM 工作集约 0.38 GB，未观察到内存耗尽。该结果是单机低速恒定到达基线，不是 1,000 req/s，更不是万级 QPS；后续高流量测试需要逐级提高 `PreciseThroughputTimer` 目标并使用更多独立用户/负载机。

高率探针只持续约 1 秒，不能替代 60 秒持续验收；正式计划文件在探针结束后已恢复为 1,000 samples/min（约 16.7 req/s）。

## 2026-08-14 单机高率探针结论

| 目标 | 实际到达率 | HTTP 成功 | 连接失败 | 成功请求耗时（平均/P95/P99） |
|---|---:|---:|---:|---:|
| 1,000 req/s | 952.38 req/s | 1,000/1,000 | 0 | 56.15/210/244 ms |
| 2,000 req/s | 1,036.27 req/s | 995/1,000 | 5 | 220.66/445/528 ms |
| 5,000 req/s | 1,262.63 req/s | 776/1,000 | 224 | 158.14/364/381 ms |

2k 和 5k 探针中的失败全部是 `HttpHostConnectException`，不是业务错误；每轮成功请求对应的 MySQL/Redis 库存、秒杀订单、RabbitMQ 队列和 Redis pending 均一致。单机阶段结论是：当前主机可以完成低速 60 秒稳定基线和约 1k req/s 短时合法请求，继续提高目标会先触发连接接入瓶颈，不能据此宣称万级持续 QPS。计划文件已恢复为 1,000 samples/min，后续云平台、多 API 实例和多负载机验证等项目功能完成后再进行。

---
name: local-supermall
description: Use when starting the Supermall monolith on Windows for local API development, integration tests, seckill benchmarks, or after-sales-agent MCP integration.
---

# 本地启动 Supermall

在仓库根目录执行。MySQL 由 Windows 服务 `MySQL80` 提供，Redis 和 RabbitMQ 是 Ubuntu WSL 中已有的 Docker 容器。脚本检查三个必需变量，从当前环境或仓库根目录的本地 `.env` 读取，当前环境优先。密码按需通过同样的环境变量传入，保存在本机。

```powershell
pwsh -File .agents/skills/local-supermall/scripts/start.ps1 -Port 8081 -Profile loadtest
```

- 构建产物已与待测源码一致时可加 `-UseExistingJar`。Maven 使用 PATH 中的 `mvn.cmd`，或 AGENTS.md 记录的 IDEA 内置 Maven。
- 保持该命令运行，在另一终端调用应用。看到 `Started MallApplication` 后，用有效的 C 端令牌访问 `http://localhost:8081/actuator/health`，确认返回 `status: UP`。
- MySQL 已停止时，在管理员 PowerShell 中运行 `Start-Service MySQL80`。WSL 的两个容器没有重启策略。脚本在 Java 进程运行期间维持 WSL 会话。手动测试也要保持一个 WSL 会话打开，通过 Windows 的 localhost 访问 3306、6379、5672、15672。
- 每个同时运行的实例配置不同的 `MALL_WORKER_ID` / `MALL_DATACENTER_ID` 组合，实例端口也要不同。商家和管理端共用 `MERCHANT_JWT_SECRET`。依赖的环境变量、数据库初始化及 JMeter 约定见 [AGENTS.md](../../../AGENTS.md)。
- 发中文 JSON 时，用 `ConvertTo-Json | Set-Content -Encoding utf8` 写临时文件，再用 `curl.exe --data-binary "@payload.json"` 发送。秒杀预热使用 `jmeter/prepare-admin-token.ps1` 验证管理员角色，压测输出放在被忽略的 `jmeter/runs/`。

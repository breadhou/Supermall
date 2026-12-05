# Supermall 秒杀前端

React + Vite 页面，使用现有 C 端账号、收货地址和秒杀接口。输入已有的秒杀商品 ID，或从 `/?itemId=<商品ID>` 打开页面。秒杀商品须处于活动时间内并已预热库存。页面按北京时间解释后端的活动时间。

## 本地开发

先按 [项目本地启动说明](../.agents/skills/local-supermall/SKILL.md) 启动后端。在 `frontend` 目录执行以下命令，需要 Node.js 22.12 或更新版本。

```powershell
npm ci
npm run dev
```

访问 `http://127.0.0.1:5173`。Vite 默认将 `/api` 转发到 `http://127.0.0.1:8080`。若后端监听 8081，在运行 Vite 前执行 `$env:MALL_API_ORIGIN = 'http://127.0.0.1:8081'`。

## 通过 Nginx 启动

在 `frontend` 目录执行。`nginx.exe` 使用 [Nginx Windows 发行包](https://nginx.org/en/download.html) 内的可执行文件，此处假设它已在 PATH 中。

```powershell
npm ci
npm run build
New-Item -ItemType Directory -Force logs, temp | Out-Null
$prefix = (Get-Location).Path.Replace('\', '/') + '/'
nginx.exe -p $prefix -c nginx.conf -t
nginx.exe -p $prefix -c nginx.conf
```

访问 `http://127.0.0.1:8090`。Nginx 提供 `dist/` 静态资源并把 `/api/` 同源转发到 `127.0.0.1:8080`。后端使用其他端口时，修改 `nginx.conf` 中 `upstream mall_api` 的 `server`。绑定默认仅对本机开放。

```powershell
nginx.exe -p $prefix -c nginx.conf -s quit
```

下单执行路由共享 `250r/s` 配额和 25 个突发排队位置。网关拒绝时返回 HTTP 429 和 `Retry-After: 1`。获取动态 path、活动详情和查询结果仍各自走原 API。该阈值用于本地联调，混合流量下的正式阈值需要实测。

## 验证

在 `frontend` 执行 `npm test` 和 `npm run build`。后端可用时，用已预热的商品和 C 端账号实际验证查询活动、登录、收货地址、抢购和异步结果。

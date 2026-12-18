# Supermall C 端商城前端

React + Vite 构建的完整 C 端商城前端，对接现有后端全部 C 端接口：

- **商品与分类**：分类筛选、关键词搜索、分页浏览、商品详情与多 SKU 规格选择、用户评价查看
- **购物车与结算**：侧边抽屉实时增删改数量、自动带入默认收货地址、满减/折扣券实时抵扣试算与一键下单
- **优惠券中心**：领取平台优惠券，按未使用 / 已使用 / 已过期查看我的优惠券
- **订单中心**：状态筛选、订单详情、在线模拟支付、支付记录、物流单号追踪、取消订单、确认收货与售后退款资格核验
- **秒杀专场**：支持 `/?itemId=<商品ID>` 直达，按北京时间解释活动时间，包含动态路径令牌、429 冷却重试与异步结果轮询
- **账号与地址簿**：登录 / 注册、多收货地址增删改与默认地址切换

## 本地开发

先按 [项目本地启动说明](../.agents/skills/local-supermall/SKILL.md) 启动后端。在 `frontend` 目录执行（需要 Node.js 22.12+）：

```powershell
npm ci
npm run dev
```

访问 `http://127.0.0.1:5173`。Vite 默认将 `/api` 代理到 `http://127.0.0.1:8080`。若后端监听 8081，可在启动前设置 `$env:MALL_API_ORIGIN = 'http://127.0.0.1:8081'`。

## 通过 Nginx 启动

```powershell
npm ci
npm run build
New-Item -ItemType Directory -Force logs, temp | Out-Null
$prefix = (Get-Location).Path.Replace('\', '/') + '/'
nginx.exe -p $prefix -c nginx.conf -t
nginx.exe -p $prefix -c nginx.conf
```

访问 `http://127.0.0.1:8090`。Nginx 提供 `dist/` 静态资源（含 gzip 与静态资产长缓存），将 `/api/` 同源代理至 `127.0.0.1:8080`，并对秒杀下单执行路由保留 `250r/s`、`burst=25` 网关限流。

## 验证

```powershell
npm test
npm run build
```

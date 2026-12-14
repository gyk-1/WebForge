# WebForge 前端

WebForge 的 Vue 3 客户端提供注册、登录、应用列表、生成对话和版本预览。前端使用 TypeScript、Vite、Pinia 与 Ant Design Vue，生成、构建和会话由 Java 后端处理。 [后端启动与数据库初始化](../README.md#本地启动)

## 本地开发

使用 Node `^22.22.2 || ^24.15.0 || >=26.0.0`。先启动监听 `localhost:8123` 的后端，再从本目录运行以下命令。

```sh
npm ci
npm run dev
```

在浏览器打开 Vite 输出的本地地址。仓库的 `.env.development` 把 API 设为 `/api`，Vite 会保留该前缀并代理到后端。登录、SSE 和预览均依赖这条 API 链路。启动时从终端传入的环境变量会覆盖环境文件。

| 变量 | 用途 |
| --- | --- |
| `VITE_API_BASE_URL` | API 基础地址，末尾保留 `/api`，省略尾部斜杠。生产构建建议显式设为 `/api` 并配置同站 API 反代；未设置时源码回退到 `http://localhost:8123/api` |
| `VITE_VUE_TASK_ENABLED` | 值为 `true` 时，对 Vue 应用所有者启用后台任务界面。后端须同步启用 MQ 和超时扫描 |
| `VITE_DEPLOY_DOMAIN` | 旧式已部署应用链接使用的域名。后端旧部署接口仍需一起配置，详见[部署指南](../docs/deployment.md#旧式发布) |

`VITE_*` 值会随前端公开。变量变化后重新启动开发服务器或重新构建静态资源。生产浏览器入口提供 `dist/` 内容，路由刷新需要回退到 `index.html`，`/api` 请求由反向代理处理。

## 常用命令

| 命令 | 用途 |
| --- | --- |
| `npm run test:vue-task` | 用替身验证 Vue 对话页的任务恢复、重试和版本交接 |
| `npm run lint:check` | 检查 Oxlint 和 ESLint |
| `npm run build` | 执行类型检查并生成生产静态资源 |
| `npm run preview` | 在本地查看已构建的前端静态资源 |
| `npm run openapi2ts` | 从运行中的后端 `/api/v3/api-docs` 更新生成的 API 类型和客户端 |

Vue 任务前端开关和后端配置须匹配。任务请求返回 404 时，先确认后端启用了 MQ 和超时扫描；开发代理报连接错误时，检查后端监听地址和端口。

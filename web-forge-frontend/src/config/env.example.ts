/**
 * 环境变量配置说明
 *
 * 在 web-forge-frontend 目录使用 .env.local 覆盖仓库的开发配置。
 *
 * # 开发环境使用 Vite 的同站代理
 * VITE_API_BASE_URL=/api
 *
 * # 仅在后端同时启用 MQ 和超时扫描时开启
 * VITE_VUE_TASK_ENABLED=false
 *
 * 构建时通过环境变量或 .env.production.local 提供部署配置。
 * 同站部署保留 VITE_API_BASE_URL=/api，并将 /api 代理到后端。
 *
 * # 仅用于旧式发布，域名需与后端生成的发布地址一致
 * VITE_DEPLOY_DOMAIN=https://preview.example.com
 *
 * VITE_ 变量随前端构建公开，只放浏览器可见的配置。
 */

export {}

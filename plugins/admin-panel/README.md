# 管理面板前端

页面使用 TypeScript、HTML 和 CSS 开发，通过 esbuild 生成不依赖运行时模块的 `app.js`。Lucide 图标在构建时打包，运行页面不请求 CDN。服务器只需要现有的 JVM 环境，不需要安装 Node.js。

## 开发

在本目录运行：

```text
npm ci
npm run check
npm test
npm run test:ui
```

`npm test` 验证登录、过期请求隔离、操作轮询和会话存储。`npm run test:ui` 使用 Playwright 检查 1440、768、520、390、320 像素宽度的布局、登录、主题和操作结果。首次执行浏览器测试前需要运行 `npx playwright install chromium`。

Gradle 的 `processResources` 会准备锁定的 Node.js 与前端依赖、编译 TypeScript，并将 HTML、CSS 和 JavaScript 一并放入插件 JAR 的 `panel/` 目录。前端源码在 `web/`，生成文件只在 `build/` 中。`npm ci` 之后可直接运行 `node tools/preview-server.js` 查看登录页，预览地址为 `http://127.0.0.1:4173/admin/index.html`；安装到宿主后的正式地址同样为 `http://<宿主>:<web端口>/admin/index.html`，旧地址仍作为兼容别名可用。

## 房间诊断 API

只读端点为 `GET /admin/api/v1/room/diagnostics`，兼容路径为 `/plugins/tserver-admin/api/v1/room/diagnostics`。使用现有管理鉴权，主体和插件均须拥有 `server.read`，失效请求或插件租约不能继续读取。

返回与 CLI `room diagnostics` 相同的公共诊断 DTO 的 JSON 投影，包含配置版本、插件授权、策略/保护/操作/准入和呈现槽位元数据。只读已发布缓存，不执行插件或采样引擎；不返回 token、问题/回答正文、玩家标识或异常堆栈。

`scope=LOCAL_ONLY`、`remoteAvailability=UNSUPPORTED`、`isolatedWorkerAvailability=UNSUPPORTED` 明确限定本地范围。部署管理仅含本地可用 PROTOCOL 实例；远端和独立官方 worker 的聚合属于未实现的 F2。`availability=UNSUPPORTED` 与可用但暂时没有房间的空列表不同。此次提供 API 与控制台接线，现有前端页面暂未新增诊断卡片。

控制台命令、控制协议和终态/重建语义见[房间诊断 CLI 与管理 API](../../docs/房间诊断CLI与管理API.md)。

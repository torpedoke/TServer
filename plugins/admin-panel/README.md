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

Gradle 的 `processResources` 会准备锁定的 Node.js 与前端依赖、编译 TypeScript，并将 HTML、CSS 和 JavaScript 一并放入插件 JAR 的 `panel/` 目录。前端源码在 `web/`，生成文件只在 `build/` 中。`npm ci` 之后可直接运行 `node tools/preview-server.js` 查看登录页，预览地址为 `http://127.0.0.1:4173/plugins/tserver-admin/ui/index.html`；安装到宿主后的正式地址是 `http://<宿主>:<web端口>/admin/index.html`，旧地址仍作为兼容别名可用。

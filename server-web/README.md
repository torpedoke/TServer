# server-web

Web 传输适配模块，公共插件契约位于 `server-api`，应用状态与操作语义由 `server-runtime` 提供。

包含传输无关的路由注册表，以及 JDK 21 HttpServer 监听适配。transport 负责认证、同源校验、严格 JSON、请求/响应预算、并发限制、异步等待和停止释放。执行前及异步完成后复查真实插件租约；资源由 launcher 注入的资产解析器从当前插件 jar 读取。

依赖方向为 `server-web → server-api`，外部 JSON 实现锁定 Gson 2.15.0；不依赖 runtime、game-contract 或官方引擎。HTTP 引擎和 JSON 库不进入插件公共 API。

接口见[Web 框架接口与实施设计](../docs/Web框架接口与实施设计.md)，配置和验证见[Web 接入实施与验收](../docs/Web接入实施与验收.md)。

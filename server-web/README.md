# server-web

Web 传输适配模块，公共插件契约位于 `server-api`，应用状态与操作语义由 `server-runtime` 提供。

当前阶段只建设传输无关的路由注册表与资产挂载元数据，不启动 HTTP 监听，也不执行插件处理器、认证、JSON 编码或读取资产文件。已解析的匹配仍必须由后续 transport 在执行前、异步完成后复查租约及权限。

依赖方向仅为 `server-web → server-api`，不依赖 runtime、game-contract 或官方引擎。具体 HTTP 引擎在后续 transport 任务中选择和锁定，不进入插件公共 API。

接口与实施任务见[Web 框架接口与实施设计](../docs/Web框架接口与实施设计.md)。

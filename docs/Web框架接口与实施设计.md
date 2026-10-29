# Web 框架接口与实施设计

日期：2026-10-25。设计基线：`1281b63`。本文收敛[总体方案](Web与应用级基建方案.md)，作为后续实现任务的契约。

本文记录首批骨架 `d715441` 的设计与验收。后续 HTTP 监听、应用级插件加载、操作队列及管理插件的实际接入、配置和验证见[Web 接入实施与验收](Web接入实施与验收.md)；下文“尚未接入”描述仅适用于首批骨架基线。

## 1. 首版决策

1. Web 位于 worker 的应用层，生命周期长于房间，先于引擎初始化。房间开放失败后管理循环仍存活，允许查看错误和显式重试。worker 更换时 Web 断连，页面重新连接；跨 worker 常驻管理需要后续监督进程/IPC 阶段。
2. 应用插件与房间插件使用不同入口/context。原房间插件不自动变成常驻插件；应用插件也不因关房而停用。
3. HTTP 注册和页面资源归插件所有，监听、认证、路由、线程和预算归宿主。普通同 JVM 插件仍为可信代码，不宣称安全沙箱。
4. Web 的认证来源独立于 Console/Player。管理操作使用类型化请求，不能拼控制台字符串或借用 Console 身份。
5. 首版包含路由、管理员 token、状态、房间开/关/重建/返厅与操作查询。worker 重启/应用退出、账户体系、持久化任务、热重载和单位读写不在本批。

## 2. 模块与依赖

```text
server-launcher ──→ server-runtime ──→ game-contract
        │                 └────────→ server-api
        ├────────→ game-headless ───→ game-contract
        └────────→ server-web ──────→ server-api

应用插件／房间插件 ─────────────────→ server-api
```

`server-web` 是后续新增的传输适配模块，不能依赖 `game-headless` 或取得官方对象。runtime 提供应用状态、操作能力及租约实现；launcher 把它们注入 Web 模块。runtime 不依赖具体 HTTP 引擎。

公共 API 只使用 API 自身、Kotlin 和 JDK 类型；HTTP 引擎、协程、JSON 序列化器留在实现模块。这样不必放宽当前插件父加载器对实现依赖的限制，也不要求插件打包宿主的 Ktor 等类。

## 3. 已落代码的接口草案

| 文件/类型 | 职责 |
| --- | --- |
| `tserver.api.application.ApplicationPlugin` / `ApplicationPluginContext` | 常驻入口；数据目录、日志、Web 注册、状态查询、资源登记 |
| `PluginResources` | 额外可关闭资源的归属；路由由宿主自动登记 |
| `ServerView` / `ApplicationSnapshot` | 可从网络线程读取的已发布不可变状态，不同步采样引擎 |
| `ApplicationProblem` | 区分应用初始化、开房和清理失败，携带脱敏说明；无房间仍可显示上次开房失败 |
| `HostContext` / `RoomContext` | 应用实例/宿主修订号，以及会话/代次；区分应用与房间生命周期 |
| `ServerAction` / `ServerRequestAccess` | 绑定真实请求权限和租约的类型化操作入口 |
| `OperationSubmission` / `OperationLookup` | 受理回执与后续结果查询，明确未知、拒绝和不确定状态 |
| `PluginWeb` / `WebRoute` / `WebHandler` | 路由/资源注册；异步结果使用 CompletionStage |
| `WebRequest` / `WebCall` / `WebResponse` | 有界请求、认证结果、请求范围操作能力与不可变响应 |
| `WebJson` | 框架无关 JSON 值树；容器复制输入，不通过反射序列化插件 DTO |

这些类型目前尚未由真实运行时提供；不得把编译成功当作功能可用。契约的路由示例：

```kotlin
context.web.get("/status", WebAccess.Permission("server.read")) { call ->
    val status = call.server.snapshot()
    WebResponse.json(WebJson.Object(mapOf(
        "applicationId" to WebJson.String(status.context.applicationId),
        "state" to WebJson.String(status.state.name),
    )))
}
context.web.postAsync("/custom", WebAccess.Permission("example.custom")) { call ->
    customService.handle(call.request.body.json()) // 返回 CompletionStage<WebResponse>
}
context.web.assets("/", "panel/", WebAccess.Public)
```

GET/POST 便利函数包装普通返回值；异步版本保留 CompletionStage。PUT/PATCH/DELETE/HEAD 使用通用 register；只有实际需要时才增加更多便利函数。正文编码与 JSON 解析由 Web 模块负责，API 不另造序列化框架。

## 4. 插件发现与租约

后续插件目录只扫描一次，形成共享目录：缺省 `lifecycle=room`，新增 `lifecycle=application`。全目录检查重复 ID，不允许同 ID 分别在两个宿主加载。入口校验依 lifecycle 分别要求现有 `Plugin` 或新增 `ApplicationPlugin`；不改现有入口接口的必需成员。

应用插件启用一次，房间建立/关闭不重复 onEnable/onDisable；房间插件沿现有行为每房间启停。首版不向应用插件借出可跨房间保留的命令调用对象或消息目标。后续需要订阅房间时，使用单独的可撤销绑定，不能缓存活 GameSession。

所有路由、资源和操作归属到具体启用租约，不只按插件 ID 比较。启用失败会撤销已注册路由和待处理操作，释放资源后关闭类加载器；同 ID 后续启用不能复活旧请求。

`PluginResources.own` 正常返回后才转移所有权；失败时由调用方负责关闭。返回 Registration 的 close 表示立即释放该资源；重复关闭幂等。宿主逆序释放，单项失败继续处理其余项并保留失败记录供显式重试。插件租约先撤销，再执行 onDisable 和清理，防止清理期间新增工作。

资源管理不意味着已经实现任意时刻卸载、jar 替换或完整热重载。

登记资源的 close 应支持失败后的重试。宿主只保证成功关闭后不重复执行；失败可能已经部分释放，不能据一次异常推断资源仍完整可用，也不能承诺任意 AutoCloseable 的副作用可回滚。

## 5. 路由、请求和响应

- 插件清单可声明单段 `web-path`，缺省等于插件 ID。API 前缀为 `/<web-path>/api/v1`，静态资源根为 `/<web-path>`。插件仍只提供相对路径，由宿主统一加前缀；`/plugins` 是保留段，旧 `/plugins/<id>/api/v1` 和 `/plugins/<id>/ui` 地址继续作为兼容别名。
- `web-path` 与插件 ID 一样必须满足单段安全规则，并在整个插件目录内唯一。显式短路径也不能与其他插件的默认 ID 路径冲突；重复全部拒绝，不按加载顺序覆盖。
- 首版支持文字段及单段 `{name}` 参数；不支持插件 API 的正则和跨段 catch-all。文字段优先；参数名不同但模式相同视为冲突。相同方法/规范化模式冲突直接拒绝，不按加载先后覆盖。
- 注册时解析路径；拒绝 `..`、反斜线、控制字符及不合法转义。请求路径只按一套规则解码，路径匹配和资源定位共用规范化结果，拒绝编码分隔符等歧义。
- transport 必须传入不含 query 的原始编码路径，不使用表单 URLDecoder；`+` 不是空格。canonicalPath 是内部已解码的显示/匹配值，不再解码，也不能未经 URI 编码直接用于重定向响应头。文字和参数路径段比较区分大小写，不做 Unicode 字形合并。
- assets 只读取该插件 jar 内的指定资源根，目录与路径预算受宿主限制；禁止穿越根目录。静态资源和 API 注册使用不同前缀，不能相互吞路由。
- 当前 AssetMatch 仅是路径匹配元数据，不代表方法、权限或存在性已获确认；后续 transport 须只允许静态资源 GET/HEAD，并按权限检查结果读取资产，不能将任意方法的路径匹配当成可发送文件。
- 路由注册表发布不可变版本；注册关闭后新请求不再命中。请求开始、执行处理器前及异步响应完成后检查租约；尚未写出的响应可转为 `503 plugin_unavailable`。已经发送的字节不能撤回。
- 请求与响应正文受字节数、JSON 深度/节点数、执行期限约束，不能在限长之前读完整正文。Body 字节返回副本；错误 UTF-8/JSON 使用 WebInputException 进入统一错误映射。
- WebResponse 目前只支持最终状态及空/文本/JSON 正文。静态资产的二进制流由宿主资源处理器负责。宿主设置内容类型并控制 hop-by-hop、长度等传输头，不允许插件破坏传输边界。

初始预算建议：请求正文 64 KiB、响应正文 1 MiB、JSON 深度 32、单请求期限 15 秒；插件路由 128 条、每插件并发处理 16。均是待验证的配置默认值，不是性能承诺；插件不能自行扩大宿主上限。

## 6. 身份与权限

默认监听 `127.0.0.1:5124`；绑定地址、端口及密钥来源进入有类型配置。管理员 token 经宿主认证，插件不能读取原始 token。首版 token 对应管理员权限集合；后续普通业务主体通过同一认证扩展点接入。

路由必须显式声明 Public 或 Permission，不能缺省公开。有效能力由真实主体权限、宿主授予插件的能力和路由声明共同约束。插件声明权限名只表达需求，不授予管理权；自定义业务权限使用插件命名空间。

WebPrincipal 仅展示认证结果，其字段不是授权凭证。ServerRequestAccess 由宿主从真实请求和启用租约创建；伪造一个主体 DTO 或 WebCall 对象不能获得操作能力。公开路由也不能借 authenticated admin 的请求悄悄扩大到未声明的管理操作。

WebCall.access 仅展示宿主在注册时记录的声明。请求范围的 snapshot 需要 server.read，控制操作需要 room.manage，且路由自身必须声明相应权限；Public 或其他业务权限不自动兼容管理权限。未获得 server.read 的 snapshot 抛 ServerAccessDeniedException，由宿主映射 403；操作提交/查询使用类型化拒绝结果。应用插件的 ServerView 也须有宿主授予的读取能力。可信插件若主动把已获准读取的数据发布到公开业务路由，属于其业务授权设计，不宣称宿主能隔离恶意插件。

浏览器首版同源访问，token 仅保留在当前页面内存；跨域须显式配置，CORS 不代替认证。对外部署的 TLS 可由反向代理终结，明文公网 token 访问不作为部署默认值。

## 7. 类型化操作和状态

主循环维护有界应用操作队列，HTTP 入口只验证和投递，不持房间锁等待、不从网络线程调用 GameSession。宿主身份和授权依据留在内部，不从 JSON 反序列化成可信主体。

HostContext 的 applicationId 每次 worker 启动变化，revision 直接由应用状态维护，不能另建一套与 RoomHost 不一致的计数。Open/Close/RestartRoom 绑定 HostContext；ReturnToLobby 还绑定 RoomContext 和 0–3600 秒延迟。参数检查、来源权限、租约和上下文在接收与执行前均复查。

首版 revision 直接采用 RoomHost.revision：房间对象创建/释放或宿主状态变化时递增，幂等无变化不递增；发布快照不递增。开局/返厅改变对局代次，但不会让“关闭同一房间实例”的意图失效，故 Close/Restart 不额外绑定 generation；ReturnToLobby 属对局操作，必须额外绑定会话/代次。先后两个 Open 请求在同一 revision 入队，首个改变宿主后，第二个执行前必须因旧上下文拒绝。

requestKey 在应用实例/主体/插件范围内去重：相同 key 相同参数返回原操作编号，参数不同返回 KEY_CONFLICT。去重记录与终态结果可按容量/期限淘汰，明确保证窗口；进行中的操作不能静默淘汰。首版建议队列 64、结果 1024、终态保留 10 分钟，实际测试后锁定。

状态：PENDING → RUNNING → COMPLETED/FAILED/CANCELLED/UNKNOWN。进入队列即返回 Accepted，HTTP 映射 202；COMPLETED 必须来自现有生命周期/HostedRoom 的实际完成依据。超时后若无法排除执行，记录 UNKNOWN/OUTCOME_UNKNOWN，禁止自动重放。请求断开可以取消未执行工作，已经执行的操作不回滚；查询接口绑定主体和插件，不向其他主体泄露结果。

OperationSnapshot 携带原类型化 action、createdAt/updatedAt、失败类型及脱敏 detail；首版进度就是上述状态，不虚构百分比。ApplicationSnapshot.problem 是带分类的最近应用/开房/清理问题：无房间且 problem.kind=ROOM_OPEN 可与从未尝试开房区分，具体操作记录进一步说明该次失败。

ServerRequestAccess 不能在请求处理结束后继续用于新提交；已受理操作持有独立的宿主授权与租约信息，响应结束不撤销它。执行前仍复查租约和权限；等待中的非幂等操作不会因为 HTTP 重试重复执行。

HTTP 请求的 15 秒期限不作为已受理操作的执行期限。返厅沿用现有生命周期的“请求延迟 + 确认宽限”，操作结果保留期限从终态开始计算，避免长倒计时尚未完成就被当成超时或淘汰。

错误映射建议：非法参数/UTF-8/JSON 400、未认证 401、权限不足 403、未找到 404、旧上下文/幂等键冲突 409、正文超限 413、媒体类型不支持 415、队列/并发饱和 429、不可用/插件撤销 503、请求期限到达 504。具体引擎失败通过操作结果说明，不能用 HTTP 200 隐藏失败。便利函数把普通 Exception 转成失败 Stage；通用 register 仍可能同步抛错，transport 必须对同步异常和 Stage 异常使用同一错误映射，JVM 致命错误不转成普通业务失败。

## 8. 线程与后台工作

路由处理器运行在独立有界执行环境，不能在会话/游戏线程执行用户 HTTP 代码。同步便利处理器只适用于短操作；异步处理器返回 CompletionStage。超时会关闭请求和撤销其提交能力，但不能声称已强制终止任意插件代码；不能用 Thread.stop。

应用状态由主循环生成并原子发布，读取不触发官方采样。房间和对局作用域的任务在对应上下文失效时取消；应用任务到插件停用或应用关闭才结束。通用托管任务和出站 HTTP 作为下一批，不先给插件一个任意闭包投递到游戏线程的公共接口。

## 9. 子代理实施任务包

以下按写入范围拆分。短模型名 `deepseek-v4.1-flash` 调用返回 Unknown model，使用完整 ID `ccs-deepseek-zxs/deepseek-v4.1-flash` 已成功派发接口核对、A 的资源租约子任务及 B 的路由注册表子任务。操作队列、资产读取和真实 HTTP 监听不包含在这两个实现子任务内，状态以最后的交付记录为准。

| 任务 | 写入范围 | 输入/交付 | 前置 |
| --- | --- | --- | --- |
| A：资源租约与操作队列 | `server-runtime/.../application/` 及同目录测试 | 租约回收、不可变状态发布、类型化有界队列/去重/结果查询；使用假 backend，不接引擎 | 当前 API |
| B：路由注册表与资源定位 | 新 `server-web` 模块的 registry/assets 及测试 | 路径规范化、冲突、启用失败回滚、异步撤销、jar 资源根边界；不启动真实监听 | 当前 API |
| C：HTTP 引擎适配 | `server-web` 的 transport/auth/config 及测试 | 选定 HTTP 引擎、token、正文/响应预算和错误映射；使用假 ServerRequestAccess | B |
| D：应用插件发现与加载 | `server-runtime/.../plugin/` 及测试 | 共享目录、两种生命周期、旧插件兼容、失败清理和插件状态查询 | A/B 的工厂接口 |
| E：launcher 接入 | `Main.kt`、应用组装类、相应测试与构建声明 | Web 先于房间；无房间/开房失败保持管理循环；既有控制台保留 | A/C/D，主线整合 |
| F：示例面板 | 新普通应用插件目录及测试 | 状态/玩家/操作进度、开关房/返厅、页面重新连接；不拥有监听与线程池 | E |

构建声明只由主线统一修改，避免并行改 settings、版本目录和锁文件。A 的 backend 接口由 runtime 自己定义，launcher 实现；不得为 Web 扩写 game-contract。实现代理先交小补丁与路径清单，不提交/推送，不自行重启现有 dev。

第二核心的保留范围：`game-contract`、`game-headless` 的单位/Memory/锁步、Claude 的新模块和实现；本批不修改。`Plugin.kt`、`PluginHost.kt`、`Main.kt` 是共享集成点；前期通过新增文件和新模块推进，进入 D/E 前重新核对工作区并按具体文件合并，不覆盖对方修改。

## 10. 验收与后续

第一条闭环：无引擎时访问状态 → 认证请求开房 → 查询真实完成 → 玩家列表 → 关房 → 页面仍可访问 → 重新开房。故障矩阵覆盖开房失败保留管理面、旧宿主/房间上下文、权限撤销、幂等冲突、队列饱和、插件启用失败和请求取消。

HTTP 验证使用独立数据目录和空闲端口，分别确认监听归属与释放；路由冲突和路径穿越、超大正文、慢请求、异步完成时插件已停用均有针对性测试。旧房间插件与现有协议探针回归，不能只以 hello-world 页面打开判完成。

后续里程碑依次为托管后台任务/出站 HTTP、状态推送、有类型配置编辑与审计；可靠 webhook/outbox、插件服务依赖和跨 worker 管理按实际需求再实施。依赖版本应在 transport 实现前按官方文档核对并锁定。

## 11. 首批骨架交付记录（d715441）

- 主线：框架设计、独立的 application/web 公共契约、GET/POST 同步和异步便利函数、不可变 JSON/响应/状态值、模块组装与依赖锁定。
- DeepSeek 4.1：接口一致性核对、`PluginResourceScope`、`server-web` 路由注册表/路径规则/资源挂载元数据及其测试。主线复核并要求补齐交错关闭死锁、共享参数边命名、跨方法总配额、插件 ID 一致性和完整路径预算的回归。
- 当前 `server-web` 没有 HTTP 引擎依赖，不能通过访问 5124 验收本批；它只提供可单独测试的注册和解析。资产只返回 jar 资源名候选，尚未读取或提供文件。
- `Main.kt`、`PluginHost.kt`、现有 `Plugin.kt`、`game-contract` 和 `game-headless` 本批均未修改。应用级插件尚不能通过现有加载器加载，权限与操作类型也尚未绑定真实请求。
- 后续实施先补 A 的有界操作队列与状态发布，再推进 C/D/E 的 HTTP、应用插件加载和 launcher 组装；第二核心接口由另一条开发线维护。

本轮验证：全项目 `test :server-launcher:installDist --offline` 通过；最后补充资产根长度检查顺序后，另跑 `:server-web:test --offline` 通过。最终测试报告合计 397 项、0 失败、2 项可选环境测试跳过，其中 API 7 项、资源作用域 13 项、Web 路由/路径/挂载 57 项。新增测试覆盖共享参数边、跨方法总配额、关闭重入交错、旧租约撤销、非法编码/代理项和先限长后扫描；未启动 HTTP 或重启现有开发服。

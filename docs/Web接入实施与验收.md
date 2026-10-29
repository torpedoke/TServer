# Web 接入实施与验收

基线：2026-10-25，已验收的框架骨架提交 `d715441`。本轮接入应用操作队列、HTTP、应用插件加载与普通管理插件，不修改第二核心。

## 接入边界

- runtime 的 ApplicationBackend 由 launcher 实现，只有应用编排线程可执行或轮询；ServerView 从原子发布的不可变快照读取。
- ApplicationOperations 分配应用内操作编号，按主体和真实插件租约去重，入队与执行分别鉴权。已受理操作不因 HTTP 响应正常结束取消；请求结束后的旧 ServerRequestAccess 不再允许新增提交。
- WebAccess 的 room.manage 声明允许发起管理操作及读取，但读取仍要求主体和插件具有 server.read；Public 和任意自定义业务权限均不获得核心管理能力。主体权限 `*` 仅由 token 认证器建立。
- PluginCatalog 负责同一目录的全局描述校验与重复 ID 检查。原 room 插件缺省语义不变；application 插件在房间生命周期之外启停。
- WebRequestAccessFactory 和 WebAssetResolver 仅供可信组装代码注入；资产读取按 WebOwnerLease 实例绑定当前 jar，不能只凭可复用 ID 取得另一轮加载的资源。

## HTTP 与配置

首版使用 JDK 21 HttpServer 和 Gson 2.15.0 的严格流式 JSON 读取/写入，不对插件 DTO 做反射。HTTP 引擎与 JSON 库均不进入插件公共 API。

独立 `config/web.properties` 默认 `web.enabled=false`，绑定 `127.0.0.1:5124`。启用后必须提供不少于 16 字符的无空白 token；`TSERVER_WEB_TOKEN` 可覆盖文件配置，日志和错误不得打印原 token。`web.plugin_grants.<id>` 是宿主显式授权，插件描述的 server-access 只表示请求。

服务端配置增加 `room.auto_open=true`，旧配置沿用自动开房。设为 false 时先运行应用/HTTP，不触发引擎加载；管理请求可以再开房。开房失败且 Web 可用时保留管理循环和控制台。

token 验证采用恒定时间比较；Public 入口允许匿名，但显式错误认证不会降级成匿名。宿主认证后、调用插件前剥离 `Authorization`，插件请求头不能读取原始 token。默认拒绝非同源 Origin，不回显跨域头；JSON 错误、内部异常均使用通用错误码，不泄漏堆栈或密钥。

## 启用与插件入口

在安装数据根目录修改以下配置后重启：

```properties
# config/server.properties：只启动应用，按需开房。
room.auto_open=false
```

```properties
# config/web.properties
web.enabled=true
web.bind=127.0.0.1
web.port=5124
# 使用环境变量 TSERVER_WEB_TOKEN 设置至少 16 字符的随机 token，或填写 web.token。
web.token=
web.plugin_grants.tserver-admin=server.read,room.manage
```

管理面板访问 `http://127.0.0.1:5124/admin/index.html`，在页面输入 token。页面只在当前内存中保留 token，关闭或忘记后清除。状态接口为 `GET /admin/api/v1/status`，使用 `Authorization: Bearer <token>`。HTTP 请求本身不等待引擎完成开关房。搜打撤面板对应 `http://127.0.0.1:5124/sw/index.html`。

应用插件只编译依赖 server-api。jar 根目录的 UTF-8 `tserver-plugin.properties` 示例：

```properties
id=example-web
name=Example Web
author=Example
version=0.1.0
api-version=1
main=example.ExampleWeb
lifecycle=application
web-path=example
server-access=server.read
```

`web-path` 可省略，省略时使用插件 ID。它必须是单个安全路径段，并在全部插件中唯一；`plugins` 保留给旧地址兼容路由。显式短路径会和另一个插件的默认 ID 路径一起检查，冲突时全部声明者都拒绝加载。

```kotlin
package example

import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.web.*

class ExampleWeb : ApplicationPlugin {
    override fun onEnable(context: ApplicationPluginContext) {
        context.web.get("/hello", WebAccess.Public) {
            WebResponse(body = WebBody.Text("hello"))
        }
        context.web.get("/state", WebAccess.Permission("server.read")) { call ->
            WebResponse(body = WebBody.Text(call.server.snapshot().state.name))
        }
        context.web.post("/echo", WebAccess.Public) { call ->
            WebResponse(body = WebBody.Json(call.request.body.json()))
        }
    }
}
```

对应完整路径是 `/example/api/v1/hello` 等。`/state` 还需宿主配置 `web.plugin_grants.example-web=server.read`；插件自行声明权限不会得到授权。静态页面可用 `context.web.assets("/", "panel/", WebAccess.Public)` 挂载 jar 内目录，通过 `/example/index.html` 访问。旧地址 `/plugins/example-web/api/v1/hello` 与 `/plugins/example-web/ui/index.html` 继续可用。应用插件不因 `web.enabled=false` 而停用，此时路由登记但没有 HTTP 监听。

`context.server` 是插件获授的常驻只读能力，供插件自身使用；处理 HTTP 请求时使用 `call.server`，它额外受当前请求的主体、路由和存活状态限制。插件应为自己暴露的数据选择相应访问权限。

控制操作使用管理插件的 `POST /room/open`、`/room/close`、`/room/restart`、`/room/return`（均位于上述管理 API 前缀内）。每次新操作生成 `Idempotency-Key`，正文提供刚查询到的 `expectedHost:{applicationId,revision}`；返厅另需 `expectedRoom:{sessionId,generation}` 及 `delaySeconds`（0–3600）。受理返回 202 与 `operationId:{applicationId,sequence}`，通过 `GET /operations/{applicationId}/{sequence}` 查询。网络重试沿用相同 key 和正文；新意图使用新 key，先刷新上下文。UNKNOWN 表示结果未确认，不能自动重新执行。

JDK HttpServer 在进入应用 handler 前解析头部。除实例级请求/正文期限外，首次创建监听前还为未配置的 provider 属性设置连接数、头部数量/大小、请求/响应期限默认值，不覆盖用户显式 JVM 属性。这些设置是进程级且在 provider 初始化时读取，不是每个监听独立配置。根据本机 JDK 21.0.9 字节码，maxReqTime/maxRspTime 原值乘 1000 后使用，即本机属性单位为秒；升级 JDK 时需重新核对，不能仅照抄不同维护版本在线文档的单位。

参考：[JDK HttpServer](https://docs.oracle.com/en/java/javase/21/docs/api/jdk.httpserver/com/sun/net/httpserver/HttpServer.html)、[provider 属性](https://docs.oracle.com/en/java/javase/21/docs/api/jdk.httpserver/module-summary.html)、[Gson 2.15.0](https://github.com/google/gson/releases/tag/gson-parent-2.15.0)。

## 实现分工

| 4.1 任务 | 独占写入范围 | 交付 |
| --- | --- | --- |
| 操作队列 | runtime/application 的 ApplicationOperations 及新测试 | 权限、租约、并发提交、去重、容量、TTL、待完成轮询与超时 |
| HTTP 适配 | server-web/transport（固定契约除外）及测试 | 监听、认证、请求/响应限制、JSON、资产、停止释放 |
| 插件加载 | runtime/plugin 的目录/应用宿主及旧宿主适配 | 双生命周期、资产读取、失败回滚与可重试清理 |
| 普通管理插件 | plugins/admin-panel/src | GET/POST 业务路由、操作查询、静态页面与 API 替身测试 |
| launcher 组装 | launcher 的 Main、配置与新组装/Backend 类 | 先启动 Web、主循环投递、失败管理与正常退出 |

公共契约、Gradle 版本/锁文件和最终审查由主线维护。实现阶段只编写测试，避免多个 Gradle 同时改相同输出；主线完成编译和接口整合后，使用 Gradle 的模块并行执行，再由 4.1 分别做独立端口/目录的黑盒实验。

## 验收矩阵

1. 不加载引擎时：静态页可访问，受保护查询无 token 为 401；合法 token 可查应用状态，房间为空。
2. 真正加载应用 jar：启用一次、开关房不重复启停；缺省 room 插件仍按房间加载；跨类型重复 ID、未知生命周期、启用失败均正确隔离。
3. 已认证控制：POST 返回 202 和操作编号；只有 backend 确认后才是 COMPLETED。旧上下文、权限撤销、Public 路由借 admin、同键不同参数均拒绝。
4. 独立 HTTP 实验：GET/POST/HEAD、资产、非法 UTF-8/JSON、重复 JSON key、深度/大小超限、恶意 Origin、超时、慢头/慢正文、停用时异步完成、并发配额和停止后的端口释放。
5. 独立队列实验：多线程提交，主体/租约隔离，进行中不能淘汰，终态 TTL，长返厅倒计时不被 HTTP 期限误判，执行可能生效时不重放。
6. launcher 闭环：无房间启动 → HTTP 开房 → 结果确认 → HTTP 关房 → HTTP 仍可用 → 再开房；另测开房失败后状态可查及显式重试。允许使用真实无头官方引擎，不需要图形客户端。
7. 保留现有控制台、踢人/生命周期协议探针回归；不连接或结束已有开发服进程。

## 当前限制

- Web 随当前 worker 运行；重启 worker 会断连。跨 worker 管理、WebSocket、托管后台任务、出站 HTTP、配置编辑和单位读写不在这批接入中。
- 房间操作在编排线程执行，当前开关房后端为同步调用；HTTP 提交先返回 202，执行结果随后查询。后端同步调用本身没有可强制中断的宿主期限；30 秒加返厅延迟的队列确认期限用于 Pending 轮询，不能宣称能强制终止任意引擎调用。
- 同 JVM 插件为可信代码。宿主限制请求排队、并发、正文、异步等待及连接期限，但不能安全强杀不合作的插件处理器；插件自己的线程和外部资源应登记清理。处理器应快速返回或使用异步接口。
- provider 期限覆盖进入 handler 前的慢请求行/头；请求期限撤销请求能力。响应已经开始写出时避免并发截断，慢读客户端还受进程级响应期限约束。
- 面板脚本实验和协议探针无需游戏画面；它们不等于图形浏览器布局验收或真实游戏客户端的局内返厅画面验收。

## 验收结果（2026-10-25）

主线完成接口与组装审查，DeepSeek 4.1 分别实现队列、HTTP、插件宿主、管理插件与 launcher，并执行独立实验。全部实验使用独立目录、端口和自建进程，无图形游戏客户端，不连接或重启现有开发服。

| 验证 | 实际结果 |
| --- | --- |
| `./gradlew.bat test --offline`，严格依赖校验、Gradle 模块并行 | 568 项，0 失败/错误，2 项可选环境测试跳过；日志 `.testlab/web-full-tests.log`，汇总 `.testlab/web-test-summary.json` |
| `./gradlew.bat :server-launcher:installDist --offline` | 成功，包含 admin 插件、Web 模块及锁定 JSON 依赖；日志 `.testlab/web-install.log` |
| `node plugins/admin-panel/tools/page-behavior-test.js` | 7 项通过：登录/清除后旧响应隔离、旧鉴权错误不清新身份、3600 秒返厅持续查询、观察期到期提示 |
| 慢请求行/请求头独立 JVM，显式 `maxReqTime=2` | 连接约 2–3 秒被关闭，随后 ping 200；保留显式 JVM 属性，生产默认仍为 30 秒 |
| 最新安装包 boot 黑盒 | 100 项断言通过，33 次 HTTP 交换；两次开房失败均可查询与显式重试，应用仍 READY |
| 最新安装包 official 黑盒 | 126 项断言通过，55 次 HTTP 交换；开/关/再开/再关完成，应用 ID 不变，revision 为 0→2→3→5→6 |
| 原生命周期 CLI 探针，独立端口 5201 | 通过：两次 launcher 运行、7 个新会话、显式 restart 换 worker，正常退出并释放端口 |
| 原踢人协议探针，独立端口 5202 | 5 项关键检查通过；目标断连、另一玩家保留、重连 joinSequence 1→3、旧连接退役及关房均正常 |

最新黑盒证据：

- `.testlab/web-probes/web-boot-ts6wjp8s/`：`report.json`、`evidence.jsonl`、`tserver.log`。
- `.testlab/web-probes/web-official-wtxck6zq/`：同上。两场景退出码 0、无强杀、无 token 泄漏，HTTP/TCP/UDP 均可重新绑定。
- `.testlab/regression-20261025-181213/`：生命周期与踢人汇总报告及原始日志。
- 上述本机原始产物不提交仓库；可用 `tools/web_cli_probe.py` 和既有两个 CLI 探针复核。

审查和测试中修复了：旧请求结束后仍可读新状态、同批操作使用旧 revision/generation、撤租约与受理竞争、并发配额计数竞争、超时响应被另一线程截断、编码错误误报 400、HTTP 关闭时一并禁用应用插件、清理失败不可重试/退出码被隐藏，以及构造器致命错误跳过类加载器清理导致 Windows jar 句柄残留。对应回归已进入测试集。

提交前复核另修复了插件可通过通用请求头读取管理员 `Authorization` 的问题。2026-10-25 再次验证全量测试、安装包和 7 项页面脚本测试通过；新独立 boot/official 黑盒证据为 `.testlab/web-probes/web-boot-pnz1c18f/` 与 `.testlab/web-probes/web-official-0pmg8lb7/`，原生命周期探针使用端口 5211，踢人探针使用 5212，均正常退出。

4.1 独立审查补充修复：执行前采样期间的租约/授权撤销、应用插件失败回滚后的租约残留、房间插件清理失败不可重试，以及 HTTP 请求注册与关闭的竞态。runtime 239 项、Web 108 项模块测试通过；随后以修复后的完整工作区重跑总体验证。

初次 official 探针的端口断言曾误判：Windows/JVM UDP socket 已在 worker PID 下监听，但独占绑定探测仍成功。探针现以真实 TCP 连接和 UDP `netstat` 的 worker PID 归属分别取证，关房后再核对监听消失和端口释放；初次失败证据保留在 `.testlab/web-probes/web-official-5nnut_uf/`，未为此修改产品行为。

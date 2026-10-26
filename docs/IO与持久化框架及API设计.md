# IO、持久化框架与插件 API 设计

状态：2026-10-26 新基线修订，**待实施**。代码依据为 PR #10 的 `b5688c8cab7d22dc716d0b5cb67c967f6e143514`；本次核对时 PR #10 仍为 OPEN，远端 master 为 `4c2b136`；本设计以 PR #11 叠加提交，先合入 PR #10 并复验，再核对 PR #11 的目标分支和实际差异。同步单位读写已由 PR #8 合并；后台任务、回投、数据库和持久身份尚不存在。本文 API、模块、状态和配置均为拟议契约。

[新基线评估](后台IO与数据库新基线评估设计-2026-10-26.md)记录代码接点和相对原稿的改动，[实施规划](后台IO与数据库实施规划-2026-10-26.md)给出 PR 拆分、文件接点与阶段验收；本文维护唯一的当前 IO/存储契约。[首次设计复审](IO与持久化设计复审-2026-10-26.md)保留历史反例，涉及 CompletionStage、RowMapper、运行时迁移及关闭时序的旧方案以本文为准。身份与比赛业务另见[玩家身份与排位插件设计](玩家身份与排位插件设计.md)。

## 1. 范围与决定

| 项目 | 本轮决定 |
| --- | --- |
| 首个交付 | 受控后台任务、结果回投和非阻塞关闭；随后接 SQLite；不把身份、可靠比赛日志或排位并入首个切片 |
| 执行机制 | JDK 21 固定容量执行器与有界邮箱；不引入协程框架，不使用 CallerRunsPolicy |
| 默认数据库 | SQLite JDBC 跨平台包、本地正式数据目录、每文件串行逻辑 lane |
| 外部数据库 | 预留 PostgreSQL 方言及后端 SPI；单独实现和验收，首个 SQLite 交付遇到该配置须返回 UNSUPPORTED_DIALECT |
| 完成 API | 提交时绑定受控 CompletionSink，受理前预留回投容量；ticket 只提供非阻塞状态与协作取消，不公开 CompletionStage |
| 数据 API | 参数绑定、受限 SqlRows、短事务及持久幂等回执；首版不开放 ORM、任意 RowMapper 或插件自行发起迁移 |
| 生命周期 | 数据源属于 worker 应用；插件启用租约约束调用与回投；已开始事务执行到可判定边界 |
| 可靠性 | Accepted 是受理，Committed 是数据库确认；数据库与游戏操作之间没有原子提交或 exactly-once 保证 |

插件是可信 JVM 扩展。宿主只能管理经本 API 提交的工作和自己持有的引用；插件自建线程、保存静态引用、直接访问 dataDirectory 或阻塞回调均不能靠本框架强制隔离。已有 CallbackTiming 在回调返回后报警，不是抢占式超时。

## 2. 模块、目录与归属

```text
server-launcher → server-runtime → server-api、game-contract
       └───────→ server-storage-jdbc（拟新增）→ server-runtime 的 storage SPI
业务插件 ── compileOnly ──→ server-api
server-web → server-api
```

依赖箭头表示编译依赖。runtime 不反向依赖 JDBC 模块，不引用驱动类型；JDBC 模块实现 runtime 的窄 SPI，launcher 选择并注入适配器。暂不为一个 SPI 新增通用基础设施模块。SPI 的配置、阻塞连接操作、事务执行与关闭仅供可信组装及 DB worker 使用，不向插件暴露 Connection、DataSource 或 Executor。

| 位置（拟新增或扩展） | 职责 |
| --- | --- |
| `server-api/.../io`、`.../storage` | 独立 DTO、ticket、sink、能力接口及 Unsupported 默认实现 |
| `server-runtime/.../io` | 配额、任务状态、超时、插件归属、受控邮箱及关闭确认 |
| `server-runtime/.../storage` | namespace 生命周期、后端 SPI、核心持久化入口；不执行阻塞 JDBC |
| `server-runtime/.../application` | 回投阶段、插件准备和关闭进度；沿用 ApplicationCycle、RoomHost 与后端 Pending 模式 |
| `server-storage-jdbc` | SQLite 实现、后续 PostgreSQL 实现、迁移、参数绑定、事务/回执、备份及驱动生命周期 |
| `server-launcher` | 配置、正式目录、适配器接线、进程退出；不再新增一套 IO 业务调度循环 |

数据源、核心事实任务及存储服务长于房间；supervisor 不打开 worker 的数据库。正式布局拟为：

```text
config/storage.properties
config/identity.properties              # C 身份切片才接入
storage/core.db
storage/plugins/<plugin-id>.db
storage/backups/
storage/.worker.lock
```

路径由宿主从正式 server root 解析，插件不能指定 JDBC URL、凭据或绝对文件路径。规范化路径、已存在父目录及符号链接必须仍落在配置的数据根目录内。SQLite worker 持有数据根目录的 OS 文件锁，第二个 worker 不能同时使用该根目录；锁用于部署互斥，不替代数据库事务、备份或安全隔离。明确不支持网络文件系统，拒绝可识别的 UNC/网络盘配置；不能声称仅凭路径字符串识别所有远程挂载。

SQL 来自可信插件代码，插件 namespace 与账号/schema 是归属及部署边界，不是 SQL 沙箱。插件数据库和核心数据库不共用普通插件写入口。

## 3. 调度与资源预算

### 3.1 线程职责

1. 官方游戏线程继续负责同步快照与锁步提交，不读取数据库，不等待文件、网络或 Future。
2. 应用编排线程负责短校验、生命周期推进、结果回投和业务决定；所有 callback 仍串行执行。
3. 普通 IO worker 执行外部文件/网络工作；DB worker 执行数据库适配器和事务闭包，只使用提交时的有界不可变参数和 SQL 绑定值，不读取活的 GameSession、CommandCall 或 WebCall。IoWork 闭包的捕获对象由可信插件负责保持有界不可变，宿主只计量公开 DTO、宿主复制的值与结果，不对闭包堆占用作保证。

SQLite lane 是每个规范化数据库文件的串行邮箱，共享固定 DB executor；同一连接不并发使用，线程可在任务间换班。邮箱只调度队首，不让 worker 占着线程等待其他 worker 执行的前置 future。一个任务结束后将该 lane 放回就绪队列尾部，避免热点库持续独占。

首期为核心存储保留一个 DB worker，插件 DB 使用另外三个；核心执行器只运行宿主固定代码，不接插件闭包。仅预留队列名额不能保证插件占满所有线程时核心仍能运行。不同 lane 可以并行，同一库上的对账、备份和查询仍不能绕开其在途事务。底层数据库/磁盘停止响应时不承诺核心必然有进展。

### 3.2 起始配置（实施后须压测）

| 预算 | 起始值与计数范围 |
| --- | --- |
| 普通 IO worker | 4；不随拥塞临时增开线程 |
| DB worker | 插件 3、核心 1；不为每个插件永久创建线程 |
| 未结清任务 | 全局 256、每插件启用租约 32、每 SQLite lane 64；全局中 16 个名额仅供核心/维护 |
| 未投递 callback 槽 | 全局 256、每租约 32；含已预留但结果尚未产生的槽；其中 16 个为核心保留 |
| 宿主保留的数据 | 全局 32 MiB、每租约 4 MiB；宿主创建的 DTO 副本、预留结果上限及未消费结果共同计费 |
| 单结果 | 默认 64 KiB、调用上限 4 MiB；额度不足在受理前拒绝 |
| 查询 | 默认最多 1000 行、调用上限 10000 行、最多 128 列，同时受字节上限约束 |
| 每轮回投 | 最多 8 个或已消耗 2 ms；租约间轮转，每租约每轮最多 2 个 |
| 响应期限 | 自 Accepted 起默认 5 s、可配上限 60 s，含排队；未开始时可以确定取消 |
| DB 等待 | 借连接/锁等待起始上限 3 s，语句预算受剩余响应期限限制；后端取消另行确认 |
| 关闭排空 | 起始总期限 10 s，跨重复 close/poll 共用同一截止点 |

以上不是吞吐保证，也不是任意插件 JVM 堆占用上限。宿主只限制自己复制和保留的数据；驱动内部缓存、插件工作中的临时对象、闭包捕获对象大小无法可靠计量。对回调的 2 ms 检查只能发生在回调之间，单个回调不返回仍可阻塞循环。

Accepted 前原子取得任务名额、所属 lane 额度、结果预算和最终回投槽；任一失败整体回退，返回 QUEUE_FULL、RATE_LIMITED 或 RESULT_BUDGET_EXCEEDED。不得执行后才发现无处发布结果。先检查容量及目标有效摘要，再按上限验证、复制宿主创建的公开 DTO，不能为了计费先复制无界对象。执行、发布、回调/丢弃分别结清各自额度；超时在途工作仍计入执行和清理额度，不能用提前释放名额制造超额并发。

## 4. 受控 IO 与回投契约

以下为接口草案，完整 DTO/错误枚举在 I0 落地时定义，不是可以直接编译的现有 API：

```kotlin
interface PluginIo {
    val callbacks: CallbackTargets
    fun submit(
        options: IoOptions,
        completion: CompletionSink<IoResult>,
        work: IoWork,
    ): IoSubmission
    fun post(
        target: CallbackTarget,
        value: IoValue,
        handler: HostCallback<IoValue>,
    ): CallbackSubmission
}

interface CallbackTargets {
    fun application(): CallbackTargetResult
    fun currentRoom(): CallbackTargetResult
    fun currentMatch(): CallbackTargetResult
}

class CallbackTarget internal constructor(internal val token: Long) {
    /** 只有宿主发放的目标能创建 sink；绑定调用方租约、期限和回投槽。 */
    fun <T : Any> sink(handler: HostCallback<T>): CompletionSink<T> =
        CompletionSink(this, handler)
}

/** 非 data class，避免生成 copy 绕过目标绑定；只能经目标 sink 创建。 */
class CompletionSink<T : Any> internal constructor(
    val target: CallbackTarget,
    val handler: HostCallback<T>,
)
fun interface HostCallback<T> { fun handle(value: T) }
fun interface IoWork { fun run(cancellation: CancellationSignal): IoValue }
interface CancellationSignal { val requested: Boolean }
data class IoOptions(val label: String, val responseTimeoutMillis: Long, val maxResultBytes: Int)

interface TaskTicket {
    val id: String
    fun snapshot(): TaskSnapshot       // 小型元数据快照，不等待，不携带结果正文
    fun requestCancellation(): CancellationRequest
}
sealed interface IoSubmission {
    data class Accepted(val ticket: TaskTicket) : IoSubmission
    data class Rejected(val reason: IoFailure) : IoSubmission
}
```

`IoValue` 是 server-api 定义的封闭不可变值树：Null、Boolean、Int64、有限 Float64、Text、Bytes、List、String-key Object。字节数组和集合在边界复制，限定深度（起始 16）、元素数和 UTF-8/标量字节预算；不开放任意 Any、插件自定义实现、流、引擎对象或延迟迭代器。storage 的结果使用同样可计量的宿主 DTO，经自己的 CompletionSink 交付；不需要先塞进泛型 post。

`IoResult` 区分 Completed(value)、Failed(code, diagnosticId)、CancelledBeforeStart、OutcomeUnknown(ticketId)。响应期限到达后对外只发布一个终态；若物理工作后来返回，更新内部执行/清理状态并释放引用，不再调用第二次业务 handler。未开始取消必须以 QUEUED 到 CANCELLED 的原子竞争结果证明；不能用 Future.cancel 的返回值推断未执行。一般 IO 存在任意外部副作用，超时后不自动重试。

work 正常返回后，在发布前再次按 maxResultBytes、深度、元素数和总字节上限计量；超限整体返回 RESULT_LIMIT_EXCEEDED，不进入回投邮箱、不调用结果 handler，不静默截断。

IoWork 抛普通 Exception 映射为 Failed(code, diagnosticId)；InterruptedException 设置取消/中断诊断并恢复当前 worker 的中断标志，不把任务说成已取消副作用。VirtualMachineError、ThreadDeath 等 JVM 致命错误原样传播并进入失败清理，不转成普通业务失败吞掉。post 在容量与目标检查失败时不复制大值，也不调用 handler。

TaskSnapshot 只能由本插件启用租约的非阻塞状态入口读取，不能让 ticket 跨插件借用作通用结果总线。TaskSnapshot 分开表示执行状态（QUEUED/RUNNING/FINISHED）与交付状态（RESERVED/READY/EXECUTED/DROPPED/FAILED）；超时结果已发布时执行状态可以仍为 RUNNING。ticket 不提供 get/join、结果缓存或迟到监听入口。状态只保留有界元数据；持久提交以数据库回执为准，进程退出不保证内存 ticket 可恢复。

### 4.1 目标与权限

CallbackTarget 由宿主发放且只能在所属编排线程捕获；sink 创建不预留容量，submit 时才检查其归属并预留全部额度，插件不可拼接字符串制造有效目标；捕获失败区分无房间/无对局、错线程、租约过期和未授权。CompletionSink 只能由捕获成功返回的 opaque CallbackTarget.sink(handler) 创建；不能把原始字符串、失败结果或插件自行构造的目标交给 submit。CallbackTarget 没有公开字段/公开构造器。应用生命周期插件可在 onEnable 捕获应用目标，供后续 HTTP/IO 线程提交时复用。房间插件的 target 都保留本房间租约，不提供跨房存活的应用目标。投递可以从后台线程进行，但目标不能跨插件租约借用。

| 目标 | 有效性 |
| --- | --- |
| application | worker applicationId + 本次插件启用 lease；普通关房不使应用插件目标失效 |
| room | 上述租约 + 宿主房间实例令牌/实际 sessionId；不使用会随状态迁移变化的 RoomHost.revision |
| match | 上述 room + generation + 该房间宿主已同步发布的 simulation epoch + 正在对局状态 |

**房间插件不能取得跨房存活的 application 目标**：关房撤销它的 lease 后目标照常失效。跨房结算由核心应用服务或应用生命周期消费者持有，不依赖已停用房间插件的 callback。application/room 目标不因普通 generation 或 resync 变化一律失效，历史查询不应被当作旧游戏写入丢弃。match target 依赖 runtime 在房间循环中同步采集并发布的 epoch，不能拿后台线程自行读取 report 来伪造时效。

投递时和取出执行前均检查 lease、目标身份与服务状态；关闭/返厅命令执行后必须刷新上下文。任务目标和请求授权各自记录有效期；worker 超过期限后不能将业务值交给已过期请求。若插件租约和房间/对局目标仍有效，宿主可以用预留槽交付一次 TimedOut/OutcomeUnknown 终态；它不携带业务结果，也不复活请求授权。若目标/租约已撤销，只记录 DroppedStale/OwnerClosed 和宿主 ticket，不执行 handler。一个任务只交付一次终态，后续正常返回不第二次通知。核心事实对账不依赖已过期玩家请求。match 的 epoch 检查以 runtime 已观察到的上下文为准，不能将可能滞后的 report 当成对官方线程的原子屏障。真正的单位写入仍先获取新快照/UnitRef，再由现有 gameplay 入口在游戏线程最终校验 epoch、权限及目标。

目标只决定交付位置，不授予房主、管理员、广播或 gameplay 权限。异步 HTTP/玩家请求须保存宿主认可的请求身份/连接标识并在执行前复查；复制昵称、IP、WebPrincipal 展示对象或 CallbackTarget 不能延长请求授权。

### 4.2 执行顺序与失败

拟在 ApplicationCycle 采用以下顺序，原有操作、输入、控制和房间阶段相对顺序保留：

```text
updateScope → drainOperations → updateScope → acceptInput → drainControls
  → updateScope → advanceRuntimeLifecycle → updateScope
  → drainIoCallbacks → updateScope → stepRoom → updateScope → publish
```

advanceRuntimeLifecycle 只读后台已发布的准备/关闭状态，不做阻塞调用；无开放房间、关房中、插件迁移中也必须继续执行。每个 callback 执行前刷新/验证所需上下文，执行后更新范围；新提交任务留到以后轮次，不递归 drain。callback 队列锁、lane 锁、连接租用状态锁下均不调用插件代码；launcher 的串行应用锁内也禁止等待后台结束。

后台工作/事务先到可判定执行边界，再释放可释放的数据库连接/事务资源并将结果放入预留邮箱；**执行/清理状态不依赖插件收到 callback**。投递接受不代表 handler 执行，交付状态区分 Executed、DroppedStale、OwnerClosed、CallbackFailed。目标过期仅抑制交付，不撤销已经提交的事务。

独立 post 先检查全局、租约和每目标槽位（每目标起始上限 16）；容量不足立即拒绝，由调用方决定丢弃或有界重试，不能当成保证送达的事件总线。结构化终态通知仍来自 submit 的预留槽，不另挤占 post 的临时队列。结构化错误只含代码及诊断编号，凭据、原始 JDBC URL、玩家敏感值留在受控日志策略之外，不直接返回。

### 4.3 现有 Web Future 的边界

本 API 不再增加 CompletionStage 完成链，故不需要旧方案的专用“完成通知 worker”。现有 `WebHandler.handle(): CompletionStage<WebResponse>` 只是旧入口的兼容边界，既有 `PluginMessageSubmission` 同样保留旧 CompletionStage，不纳入 I1/I2 的任意 dependent 跟踪或强制卸载保证；PluginHttpServer 会在其线程 future.get 并在超时时 cancel(true)，不能假装它已经满足 IO 生命周期。Web 兼容入口不阻塞 I1/I2 的 IO 框架交付。后续数据库 HTTP 切片若沿用旧入口，必须新增仅宿主调用的 transport completion 内部 SPI：宿主在交付状态落定后 complete，隐藏原 handler 返回的任意 dependent；future 仍是内部兼容形状，不公开给 IO API。每次挂接、超时和完成都登记到同一 request lease，关闭只撤销 requestActive/响应权并等待 HTTP 线程终止；在途工作、结果与 handler 继续由插件任务 lease 跟踪，直到可以安全释放类加载器。

若旧入口不能满足这些不变量，就在该切片增加新的 WebAsyncHandler 与宿主响应认领 API，旧 handler 仅用于即时短响应。I1–I4 不依赖 Web 异步响应，也不得把旧 HTTP future 当作新的任务完成机制。

后续独立数据库 HTTP 切片采用受理后返回 202 与宿主随机生成的不可猜测 opaque operation id，再以有界、限期、重新鉴权的状态查询获取结果；不要复用当前顺序 OperationId。记录绑定应用插件 lease、主体、权限和不可猜测 id，状态查询与发起使用相同鉴权边界。停监听撤销 requestActive 并关闭 exchange，因此停止期间不承诺继续查询；到达期限后移除 Web 可读值，只保留必要的宿主诊断/持久提交对账。复用 Web 响应字节预算；插件在关闭中已撤销路由/业务，不能借任务完成恢复业务入口。

## 5. 插件与应用的非阻塞关闭

现有 PluginResourceScope 仍用于短小、同步可关闭资源；不能将 awaitTermination、Future 等待或 JDBC close 排空直接包进其 AutoCloseable。close 遇到其他线程正在关闭时也只在锁外作有界等待；无法立即确认时把该资源标为待确认，不能在编排线程无期限 condition.await。新增宿主管理的任务 lease：

```text
ACTIVE → REVOKING → DRAINING → CLOSED
                         └→ CLEANUP_FAILED → 显式重试确认
```

1. 在编排线程封闭新工作及回投、恢复返厅提示、撤销路由/命令/事件/玩家业务入口，原子取消未开始任务；onDisable 只通知停用并且最多调用一次，不等待后台。
2. 普通 IO 请求协作取消；已取得 DB 执行权的事务由应用存储服务继续到提交/回滚/未知边界。工作闭包只使用独立输入，不依赖 onDisable 会修改的插件可变字段。
3. 保留运行闭包、handler、插件 loader 和可能被任务使用的已登记资源。注册撤销与最终资源释放分开；在途任务结束后才能关闭相应资源和 loader。插件也不得在 onDisable 自行销毁在途工作依赖的资源。
4. 后续应用轮次检查活动数、回调是否已丢弃/结束、连接是否已隔离或释放，再确认 CLOSED。失败继续保留对象；不得以超时、Future 取消或 handler 被丢弃替代执行结束。房间插件取得的应用级存储 worker 仍保存本插件 lease 的引用，直到该工作终结；应用服务接管核心事实时必须用纯 DTO 脱离插件闭包，不能让房间 close 自动解除插件类加载器保留。

RoomHost 需要 CLOSING 状态及非阻塞 beginClose/pollClose：旧房间在真实清理确认前保留，restart/open 不得抢先创建新房。后端 CloseRoom/RestartRoom 对未确认操作返回 BackendExecution.Pending，poll 只读进度，不重新发关房命令；期限耗尽才进入 CLEANUP_FAILED。已有立即可确认的关闭路径仍可快速完成。I2 必须把 HostedGameRoom.close 拆成 beginClose/pollClose，先撤插件和入口再发唯一引擎关闭；CLOSING 也继续 poll 当前 room 的 lifecycle，不能只 poll lifecycle 而遗漏插件/资源清理。

重审撤回原先“新 Record 本轮先 poll、下一轮 execute”的改造要求：现有 ApplicationOperations 已在 execute 返回 Pending 后立即设置 poll，下一轮只 poll，已有“不重发”测试。I2 应保留该机制，只补 CloseRoom/RestartRoom 的专用期限/状态映射、停止接收与排空阶段，并加强“Pending 首轮登记、后续不重复 execute”的回归。

CloseRoom/RestartRoom 不用通用 30 秒 RUNNING 超时强制改写为 UNKNOWN。它们由统一关闭协调器记录期限；未确认时仍保持 CLOSING，期限耗尽转 CLEANUP_FAILED，请求记录也映射为失败/清理未确认，而非已经释放。后续轮次仍推进已有关闭；管理员重试可显式重新尝试尚未确认的资源释放，不能重新发送同一 CloseRoom 后端操作。当前 SessionLifecycle 30 秒 CLOSE 超时只表示引擎释放未确认，不能覆盖仍待处理的插件/连接清理。API 状态映射、控制台命令、管理快照和测试必须一起更新。

房间关闭确认包括本房间管理的插件工作与引擎资源。核心应用服务持有、只含复制事实的存储任务单独记账，不属于已关闭房间的资源；关房完成不等于全部历史赛果已落盘。

关服顺序由 runtime 应用关闭状态推进：

```text
停止新接入/排位准入 → 捕获并转交最后的核心事实 → 封闭新插件工作/业务写入
  → 撤销插件并推进房间关闭 → 排空核心事实与已开始事务
  → DB worker 关闭连接/池并确认 → 停执行器 → 释放 worker 锁 → 退出
```

普通新任务封闭后，已登记核心事实和必要对账/关闭命令使用保留通道推进；该通道不对插件开放。WebApplicationRuntime.close 当前先停监听、关插件宿主再 operations.close，不能直接复用为后台清理入口；先拆成停止传输、撤销业务租约、推进插件/HTTP 线程清理三个可重试阶段。ApplicationOperations 也必须支持 stopAccepting/drainProgress/finalize，而不是一开始就把待处理记录收敛为终态。关服期间不产生新的 Web 身份查询入口；只有尚在有效请求 lease 内的既有操作可查询到授权/请求失效为止。停止循环的条件须是应用整体关闭确认，而不是仅 RoomHost.STOPPED。

shutdown hook 改为线程安全地请求关闭/唤醒 owner，不直接从 hook 在应用锁内调用插件 close。限时等待只能发生在应用锁及插件/连接锁之外，不能等待需要当前线程回投才能结束的工作。期限耗尽保留 CLEANUP_FAILED/Unknown 诊断并非零退出；不强杀线程、不关闭后立刻重用仍运行的连接或同一插件 JAR。进程最终退出可由 OS 回收资源，但不能伪造正常释放确认。断电/强杀可能来不及写任何失败记录，重启只恢复真正持久化的数据。

## 6. 存储 API 与事务

PluginContext 和 ApplicationPluginContext 拟在 I0 一并增加 `io`、`storage` 默认 Unsupported 能力，但 storage 的真实 SPI/驱动在 I3/I4 才装配。旧插件无需使用新能力；新插件声明最低宿主 API，宿主检查版本。源码默认实现不自动等于 JVM 二进制兼容，I0 提升 api-version 并用旧插件 JAR fixture 验证加载行为。`io` 与 `storage` 可作为不同实现切片接入，但使用任一新增能力的插件都必须声明新版本。

```kotlin
interface PluginStorage {
    val dialect: DatabaseDialect
    fun status(): StorageStatus
    fun query(spec: QuerySpec, options: StorageOptions,
              completion: CompletionSink<StorageReadResult<SqlRows>>): StorageSubmission
    fun write(key: MutationKey, options: StorageOptions,
              completion: CompletionSink<StorageWriteResult>,
              work: TransactionWork): StorageSubmission
    fun findCommit(key: MutationKey, options: StorageOptions,
                   completion: CompletionSink<StorageReadResult<CommitLookup>>): StorageSubmission
}

sealed interface StorageSubmission {
    data class Accepted(val ticket: TaskTicket) : StorageSubmission
    data class Rejected(val reason: StorageFailure) : StorageSubmission
}
data class MutationKey(val id: String, val payloadDigest: String)
fun interface TransactionWork { fun execute(tx: DbTransaction) }
interface DbTransaction {
    fun execute(statement: SqlCommand): AffectedRows
    fun query(spec: QuerySpec): SqlRows
}
data class SqlCommand(val template: String, val values: List<SqlValue>)
data class QuerySpec(val template: String, val values: List<SqlValue>, val maxRows: Int)
data class StorageOptions(val responseTimeoutMillis: Long, val maxResultBytes: Int)
```

SqlValue 为 Null、Text、Int64、有限 Float64、Bytes；SqlRows/SqlRow 是宿主复制并计量的列元数据与标量值，不暴露 ResultSet、Connection、流或 lazy iterator。重复列名须用固定 SQL alias 消歧或按列索引读取，不静默覆盖。取消第一版任意 RowMapper<T>：否则 mapper 可以创建任意大对象、访问外部资源，结果预算和生命周期声明不可验证。业务只在短回调中将少量行转成领域对象；大批计算另交后台受限任务，不在编排线程映射无界数据。

query 超行数/列数/字节预算整体失败 RESULT_LIMIT_EXCEEDED，不返回部分统计。至多保留预算加一条/一个值的超限探测量；单个超大字段读取须用驱动可验证的有界策略，无法限制的驱动内部材料化列为后端证据限制。事务内多个查询按累计预算计费，不得以反复小查询保留无限结果。

DbTransaction 仅在一次 DB worker 回调中可借用；离开回调、跨线程、或事务终结后拒绝访问。无 commit/close、设置隔离级别、改自动提交、获取连接和 savepoint 能力。任意 SQL/解码异常将事务标为 rollback-only，即使插件捕获异常也不能提交部分结果。事务中不得等待宿主回投、网络请求、文件或其他 future。

全部玩家/请求输入经 `?` 绑定值。标识符/排序方向只能取固定代码或宿主验证枚举。适配器限制多语句、事务控制、DDL、ATTACH、连接 PRAGMA/SET 和数据源切换；schema 只由迁移入口维护。普通 query 与 TransactionWork 一律禁止读写 `storage_commits`、`schema_history`、feed_state/迁移锁等宿主保留表；保留表使用 `__tserver_host_` 前缀，业务表不能使用该前缀。普通 SQL 按解析后的对象引用校验而不是只靠字符串包含。插件迁移只声明自己的业务 schema，不能改写宿主回执、其他插件表或宿主迁移表。负向测试必须尝试插入/修改/删除回执、篡改 schema_history、声明保留前缀业务表和用别名/子查询绕过。SQL 分类限制用于守住托管连接约定，不是恶意插件隔离措施。

SQLite 的 queryTimeout 主要约束 busy timeout，不能宣称通用执行期限；取消由独立有界控制调度器请求，候选驱动验证 `Statement.cancel()` 跨线程安全性。取消监视与 DB lane 不互相等待，未确认终止前连接和任务继续占用预算。

query 使用实际只读连接/事务：SQLite 使用只读模式打开的独立 query connection 和独立 write connection，连接不由任务线程共享；两种连接仍由同一文件 lane 串行调度。不能在同一写连接上临时改设置或 SQL 前缀检查代替真实只读约束；PostgreSQL 必须验证真实只读事务并在归还池时恢复状态。仅设置 isReadOnly 或检查 SELECT 前缀不足以证明只读。后端资格测试须覆盖 CTE/RETURNING、控制语句、存储函数及只读设置差异；可信插件不得经函数制造框架无法约束的外部副作用。

### 6.1 结果类型

| 操作 | 最终结果 |
| --- | --- |
| query / findCommit | StorageReadResult.Value(value)、Failed(code)、CancelledBeforeStart、TimedOut；只读超时不是 UnknownCommit |
| write | Committed(receipt)、AlreadyCommitted(receipt)、Rejected(code)、RolledBack(code)、CancelledBeforeStart、UnknownCommit(key) |

Committed 仅在 commit 成功返回后产生。AlreadyCommitted 返回相同 namespace/key/digest 的原回执且不执行闭包。Rejected 表示未进入业务执行或提交前明确拒绝；RolledBack 要有已完成回滚且未提交的证据。RUNNING 的写任务响应超时或 commit 返回边界断连保守报告 UnknownCommit，同时保留物理任务、连接和幂等键。后台后续提交不会触发第二次 callback；调用方以 findCommit 对账。

取消响应期限、语句超时、锁等待、连接超时与实际终止分别记录。数据库读取超时后连接同样不能在物理执行仍活动时归还池。驱动取消失败或取消通道不通不等于回滚；恢复中断标志且不吞 JVM 致命错误。

### 6.2 持久幂等协议

同一数据库事务内先取得 `(namespace, mutation_id)` 唯一写入权，再执行业务闭包并写入完整回执；storage_commits 的命名空间、key、digest、commitId 与业务数据共同提交，不单独提交一个没有恢复协议的“已占坑”记录。

- SQLite 写事务由 adapter 以经驱动验收的 IMMEDIATE 事务模式开启，再查询/插入回执，执行闭包及 commit。不得在 JDBC 已隐式开始事务后重复发送 BEGIN。
- PostgreSQL 后续采用明确的 READ COMMITTED 写事务及无异常冲突插入（例如 INSERT ... ON CONFLICT DO NOTHING）；胜者持有唯一键至提交/回滚。败者在胜者终结后读取回执：同 digest 为 AlreadyCommitted，异 digest 为 KEY_CONFLICT；不能在 SQL 异常已使事务失败后继续查询并假装可提交。
- 竞争等待有界；在取得写入权之前超时可返回可证明的拒绝/回滚。IN_PROGRESS 只能表示已知的当前运行状态，不凭独立持久 claim 推导永远有人在执行。

CommitReceipt 包含数据源标识、namespace、mutation id、digest、commitId；时间仅供审计。MutationKey 有长度/字符限制，payloadDigest 用规范化命令类型、版本、稳定业务键和全部影响写入的参数计算 SHA-256，不用对象 toString 或不稳定 Map 顺序。框架不证明插件声明的 digest 与实际 SQL 等价。

findCommit 在同一权威数据源查询，返回 Found(receipt)、KeyConflict 或 Unresolved(key)；库不可达返回结构化 Failed(UNAVAILABLE)。读不到记录不能证明旧事务没提交，尤其不能用有复制延迟的只读副本做否定判断。允许调用方重交**相同 key/digest**接受数据库去重，但不自动换键、不自动重放事务闭包。首版不自动重试 write；外部 IO 禁止放进事务闭包。

持久回执不按内存 LRU 或插件停用删除；归档必须定义不再接受哪些旧键。数据库重启只能证明已持久提交，不能恢复任意尚在队列里的闭包。进程崩溃时原 ticket 无法回调，业务需保有稳定键以便重启对账。现有 gameplay operationId 内存账本不因此变成持久账本，也不得自动重发未知的游戏动作。

## 7. 迁移、后端资格与恢复

### 7.1 迁移先于插件启用

取消公共 `PluginStorage.migrate()`。插件 JAR 在固定 META-INF 路径声明 namespace schema 版本、后端方言、按版本递增的迁移脚本及原始 UTF-8 文件字节 SHA-256；宿主仅从该 JAR 受限读取，验证路径、大小、版本连续性和 checksum。计划为数据，不执行插件构造器/静态初始化/迁移回调来“发现”迁移。不存在存储声明的旧插件按原路径启用。

```text
DISCOVERED → PREPARING → MIGRATING → READY → onEnable → ENABLED
                           └→ FAILED             └→ 启用失败回滚
```

应用级 StorageCoordinator 为核心及每个 namespace 去重准备工作，在 DB worker 建库、检查/迁移。首版采用启动门禁：独立启动线程执行准备，主流程在启动 Web 应用插件、自动开房前取得明确的 READY/FAILED；迁移失败不构造插件、不注册命令/路由/提示接管。该等待只发生在启动阶段且不在游戏/编排回调或内部锁内，不把迁移完成通知做成插件回调。房间关闭后即便迁移完成，也不得为旧房间启用插件；完成只使 namespace 就绪，新房间的有效启用请求重新检查租约。

首期 SQLite 的启动迁移放在绑定端口、启用插件和自动开房之前：由专用 boot 线程向 DB worker 提交迁移并在应用锁外等待一个明确期限。此时尚未提供游戏或 HTTP 服务，不是运行时 callback 阻塞；失败时记录结构化诊断并停止依赖存储的启动，不以空库继续。该做法刻意不建设异步启动面板。只有后续 PostgreSQL 需要提前诊断时，才另设计在线迁移状态页。插件库失败只隔离对应插件，不能删除库后空库重建。

应用服务取得独占迁移锁并记录 schema_history；已执行版本 checksum 变化、版本缺口和自动降级均拒绝。SQLite 首期只接受经验证可事务执行的固定 SQL 子集；不接受以网络文件系统承载的锁；非事务操作如 VACUUM 不混入原子迁移。PostgreSQL 的非事务 DDL 留给后续独立可恢复协议，不能笼统承诺失败全部回滚。同一 namespace 的旧插件工作尚在运行或清理未确认时，不允许新版本迁移与启用。

### 7.2 SQLite 首期

初始化逐连接设置并回读 foreign_keys=ON、busy_timeout；关键库选择 WAL + synchronous=FULL，验证驱动真正使用的 SQLite 版本和配置。WAL 不增加并发 writer，第一版只读查询也仍在同 lane 排队。长读与 checkpoint 积压需要监测，维护任务有预算，不可在宿主 callback 执行 checkpoint。

磁盘满、只读、损坏、锁等待和迁移失败返回可诊断状态，不静默切换内存库、新目录或空文件。应用数据根与引擎临时 home 分开。驱动提取原生库、Windows 句柄释放、Linux 路径/权限分别取得证据；依赖版本在实施时核实支持 JDK 21 并写入版本目录/锁文件，不在设计阶段宣称一个未经运行的“最新版本”已合格。

### 7.3 PostgreSQL 后续

后端通过管理员配置数据源/凭据引用及显式 namespace 映射接入；可选可关闭池（如 HikariCP），公共 API 不依赖池实现。TLS、服务器证书验证、连接/语句/socket/cancel 超时、只读事务、池复位与共享库迁移锁独立测试。queryTimeout、socketTimeout、cancelSignalTimeout 是不同机制；取消报文自身也可能失败。多个实例的幂等、feed 提交顺序及数据库唯一键都不能靠 JVM 锁代替。

首期 storage.properties 只接 SQLite 所需键；PostgreSQL 配置为未来示例，未启用的方言必须明确拒绝。后端 URL 和密钥只在宿主配置中解析，不流入插件、ticket 或普通日志。

### 7.4 备份与恢复

采用经所选驱动验收的受控 backup API（仅在 adapter 内暴露），或数据库完全关闭后的受控完整备份；运行中不能只复制 .db 丢掉 WAL。备份有大小/数量/时间保留策略和独立恢复演练，恢复先验证库完整性、schema、数据源身份与 feed incarnation，再开放消费者。worker 锁关闭前须确认数据库连接及所有文件操作结束。

核心库与多个插件库各自备份不构成跨库同一时刻快照。整体清单记录各库版本、核心 feed 高水位与消费者 cursor；需要一致恢复点时协调停写与消费。恢复旧核心事实库须更新 feed incarnation 或显式重建消费者，旧 cursor 不可跨过已回退数据。数据已丢失时明确报告 GAP，不把重建统计称为恢复不存在的事实。

## 8. 身份、比赛事实和排位的后续接点

[身份与排位设计](玩家身份与排位插件设计.md)继续约束：当前连接证据不继承历史认证强度；别名原子建档；开局先准备 StartAttempt/AdmissionTicket，实际开始后再关联真实 generation；feed 游标按事务提交顺序推进；统计与消费 cursor 在同一事务更新。

D 切片需在 HostedGameRoom/核心结果观察路径将复制事实转交应用级持久日志，优先于可失效的房间插件事件。RoomEvent.MatchFinished 仍是当前房间实时事件，不能作为唯一可靠消息源。核心事实受理也有容量限制：队列/库不可用时停止接受新的排位准入并暴露 UNPERSISTED/UNAVAILABLE，不把 Accepted 或通知广播当成已经落盘。断电发生在事件观察与提交之间时，未持久事实仍可能丢失；durable start 只帮助发现未决比赛，不能凭空恢复结果。

排位消费者使用应用生命周期，事务内保存处理/跳过原因、统计与 cursor；房间命令异步回复绑定原连接目标。I1–I4 不实现身份 provider、持久 feed、排位消费者或跨插件服务容器；应用消费者与房间命令之间的窄查询接点在 I5/I6/I7 单独验证，不借静态全局对象跨类加载器传递资源。

## 9. 实施门禁

具体文件接点和验收反例见[实施规划](后台IO与数据库实施规划-2026-10-26.md)与[新基线评估](后台IO与数据库新基线评估设计-2026-10-26.md)。顺序为 I0（API 边界）→ I1（调度/回投）→ I2（插件/房间/关服生命周期）→ I3（存储 SPI/迁移与启动门禁）→ I4（SQLite 与故障恢复）→ I5（身份）→ I6/I7（比赛事实/排位）；I8（PostgreSQL）在 I1–I4 契约稳定后独立排期。数据库 HTTP 的 202 受理与查询协议是 I4 后的独立切片，不并入身份，也不阻塞 I1–I4。I0/I1 可以用假任务/假后端验证，但只有 I2 完成才允许在生产插件生命周期接入后台工作。

I1–I4 完成仍不代表排位可靠；SQLite 和 PostgreSQL 分别运行同一业务约束集，并各自通过平台、驱动和故障测试。第一版不引入通用 ORM、跨库分布式事务、任意线程强杀、游戏命令自动重放、资产商城或默认评分算法。

## 10. 机制依据

以下为官方机制依据；队列、预算、状态机和 API 是本项目设计决定。2026-10-26 重新读取核对了 WAL、隔离、CompletableFuture 和 pgJDBC 配置说明；驱动实际行为仍须取得 B/F 集成证据。

- JDK 21 ThreadPoolExecutor：`https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/ThreadPoolExecutor.html`
- JDK 21 CompletableFuture：`https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/CompletableFuture.html`（非 Async dependent 可能由完成/调用线程执行，cancel 不证明计算中止）
- JDBC Connection：`https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Connection.html`
- SQLite WAL / 隔离 / PRAGMA / 备份：`https://sqlite.org/wal.html`、`https://sqlite.org/isolation.html`、`https://sqlite.org/pragma.html`、`https://sqlite.org/backup.html`
- Xerial JDBC：`https://github.com/xerial/sqlite-jdbc`
- PostgreSQL JDBC 配置：`https://jdbc.postgresql.org/documentation/use/`
- PostgreSQL INSERT / 事务隔离 / sequence：`https://www.postgresql.org/docs/current/sql-insert.html`、`https://www.postgresql.org/docs/current/transaction-iso.html`、`https://www.postgresql.org/docs/current/functions-sequence.html`

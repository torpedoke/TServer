# IO、持久化框架与插件 API 设计

状态：2026-10-26 第一版待实施设计。本文的类型、属性、配置和 SQL 表是拟议契约，不代表仓库已实现。设计引用本地并行开发快照中的同步单位读写API、内存operationId去重及房间事件语义；这些实现不随本设计PR交付，也不能由此认为master已经包含这些接口。

目标：用一个“跨局记录玩家胜负”的插件验证异步查询、受控回投、事务、持久幂等、迁移和恢复。身份与排位语义见[玩家身份与排位插件设计](玩家身份与排位插件设计.md)，兼容身份的源码依据见[联盟版与HPS玩家身份机制](知识库/联盟版与HPS玩家身份机制.md)。

## 1. 第一版决定

| 项目 | 第一版决定 |
| --- | --- |
| IO 执行 | JDK 21 ThreadPoolExecutor + 有界队列；不为此引入协程框架 |
| 默认存储 | SQLite JDBC 默认跨平台包；数据库放正式服务目录，不放临时引擎 home |
| 外部存储 | 同一存储接口允许配置 PostgreSQL JDBC 后端；各后端分别提供迁移和集成测试 |
| 连接 | SQLite 每个数据库文件串行执行事务，连接只归执行 lane；外部后端按容量借还连接 |
| 外部连接池 | PostgreSQL 后端使用可关闭的 DataSource 池实现，可选 HikariCP；不暴露池类型给插件 |
| 公共 API | server-api 内独立 DTO 与能力接口，不暴露执行器、JDBC Connection、驱动或官方引擎对象 |
| 表与业务 | 核心提供 IO、存储、身份和比赛事实；插件拥有赛季、胜负统计和评分规则 |
| 排位首个交付 | 先记录完整比赛事实和胜负，不在第一版绑定 Elo/Glicko 算法、资产或购买操作 |
| 可靠性 | 入队不是落盘；超时不是回滚；数据库提交不是游戏执行。不能跨这三个边界声称 exactly-once |

SQLite 与 PostgreSQL 是后端选择，外部数据库不是外部身份认证服务。后者另走身份 provider。

## 2. 模块与对象归属

```text
server-launcher：读取配置、创建数据源、选择方言、组装并关闭服务
    ├─ server-storage-jdbc（拟新增）：驱动、连接、事务、迁移、幂等提交和备份适配
    └─ server-runtime：IO预算、任务归属、回投、身份编排、比赛日志与插件能力适配
          └─ server-api：PluginIo / PluginStorage / PluginIdentities / MatchHistory

game-headless → game-contract：仅采集连接身份线索、不可变参赛事实和比赛结果
普通/应用插件 → server-api：声明任务与事务、消费事实；不取得官方对象
```

runtime 不依赖具体 JDBC 驱动；存储实现通过 runtime 的窄后端 SPI 接入，launcher 同时依赖并组装它们，禁止 runtime 与存储模块双向依赖。game-contract 不依赖数据库或 server-api。

数据库与比赛日志服务属于 worker 的应用生命周期，长于房间和单局。父进程 supervisor 不同时打开同一份应用连接。worker 重启需要关闭连接并重新读取持久记录，不能靠内存租约延续去重。

正式目录拟为：

```text
config/storage.properties
config/identity.properties
storage/core.db                    # 核心身份、比赛事实、core迁移与幂等提交
storage/plugins/<plugin-id>.db      # 插件私有表、消费游标与插件迁移
storage/backups/                    # 有保留上限的备份，不能被当作工作库
```

SQLite 文件路径由宿主从正式 server root 解析，不允许插件指定任意绝对路径或 JDBC URL。外部后端使用管理员配置的数据源及插件命名空间映射。SQL 能力面对的是可信同 JVM 插件，不构成 SQL 沙箱；数据库账号/schema 的隔离是部署策略，不能靠替换表名前缀假装有权限隔离。

## 3. 线程、队列与回投

三个职责分开：

1. 游戏线程：官方快照与受支持的锁步提交，禁止数据库访问、文件 IO、网络访问和 Future.join/get。
2. 会话/应用协调线程：接收命令、事件及异步完成通知；只做有界的状态校验与编排，不等待数据库。
3. 后台 IO lane：执行 JDBC、文件和远端服务请求，只消费已复制的普通值。不得调用 gameplay 或读取活的 GameSession。

普通 IO 使用固定容量 worker/queue；SQLite 每文件有独立串行 lane。不能把所有插件的数据库/外部HTTP放在一个无限队列，也不能用 CallerRunsPolicy 在队列满时把阻塞工作退回游戏或会话线程。达到全局/插件配额立即返回 QUEUE_FULL 或 RATE_LIMITED。

第一版给出可配置的硬上限：并行任务数、排队数、单次查询最大行数/字节数、数据库锁等待、查询/连接超时、最大批处理项数和关闭等待时间。具体默认数值通过首个插件压测确定，设计不承诺任意负载下固定吞吐。

实施起始值拟为：普通IO worker 4、DB worker 4、完成通知worker 2；IO/DB/回投各全局排队256、每插件32；单SQLite文件lane排队64；query默认1000行、调用上限10000行、结果默认4MiB；任务等待默认5秒、可配上限60秒；借连接/SQLite忙等待默认3秒；关闭排空10秒。以上是待压测调整的保守初始配置，不是吞吐/强制终止保证。单文件lane是复用有界DB executor的逻辑串行邮箱，不为每个插件永久创建额外线程。全局与局部额度同时满足才接受，额度耗尽不临时增开无界线程。

排队、执行、完成通知直到结果发布分别保留必要容量；不能任务一返回就释放所有额度，再堆积无上限的待发布大结果。超时仍执行的事务/连接继续占用预算并隔离，不归还连接池给下一项任务，直到执行终结或确认回滚/关闭。

### 拟议 IO API

```kotlin
interface PluginIo {
    val callbacks: CallbackTargets
    fun <T : Any> submit(options: IoOptions, work: IoWork<T>): IoSubmission<T>
    fun <T : Any> post(
        target: CallbackTarget,
        value: T,
        handler: HostCallback<T>,
    ): CallbackSubmission
}

interface CallbackTargets {
    fun application(): CallbackTargetResult
    fun currentRoom(): CallbackTargetResult
    fun currentMatch(): CallbackTargetResult
}

data class IoOptions(val timeoutMillis: Long, val label: String)
fun interface IoWork<T : Any> { fun run(cancellation: CancellationSignal): T }
interface CancellationSignal { val requested: Boolean }
fun interface HostCallback<T : Any> { fun handle(value: T) }

sealed interface IoSubmission<out T> {
    data class Accepted<T>(val ticket: IoTicket<T>) : IoSubmission<T>
    data class Rejected(val reason: IoFailure) : IoSubmission<Nothing>
}
interface IoTicket<T> {
    val id: String
    val completion: CompletionStage<IoResult<T>>
    fun requestCancellation(): CancellationRequest
}
```

IoResult 区分 Completed(value)、Failed(code,diagnosticId)、CancelledBeforeStart、OutcomeUnknown(ticketId)。超时只结束调用方等待；不能证明正在执行的写操作已中止。CancellationSignal 是协作请求，不是抢占保证。错误详情只进受控日志，公共返回不含密码、JDBC URL或原始敏感值。

调度器维护QUEUED→RUNNING→FINISHED状态；只有以原子状态转换确认尚未开始，才可返回CancelledBeforeStart。不能把Future.cancel(false)返回true当作“没有执行”，因为运行中的工作仍可能继续。一般IO超时与数据库UnknownCommit分别记录，后者保留持久业务键。

completion 的完成线程没有宿主线程保证，插件不能在 thenApply/whenComplete 里直接调用 gameplay。`post` 把普通值投到宿主有界回调队列；回调目标由宿主发放的 opaque CallbackTarget 表示，插件不能手工拼 session/epoch 充当有效租约。分为应用、房间实例、对局上下文三个目标。应用目标跨关房仍有效；房间/对局目标过期返回 STALE_TARGET，不把结果送进后来新开的房间。

宿主主动完成completion时使用受控通知lane，不在数据库连接lane、官方线程或内部锁内主动触发dependent。但普通CompletionStage的非Async dependent没有隔离保证，尤其在stage已完成后新注册的回调可能在注册线程执行；不能承诺“所有thenApply/whenComplete永不在调用线程运行”。插件需用显式异步处理或post，不能把慢回调注册到宿主线程后期待框架自动搬走。宿主回投回调必须短小；可信插件闭包不能被安全强制抢占，任务数量配额不等于能阻止失控插件无限计算。

callbacks中的获取方法仅可在所属宿主协调线程执行，并按权限返回Captured(target)或Rejected(reason)，无当前房间/对局、过期租约、错线程分别拒绝。application目标绑定applicationId与插件lease；room目标绑定真实房间实例而不随普通generation变化失效；match目标再绑定generation/epoch。post可由后台线程调用，value可以是IO/存储结果或普通DTO，返回Accepted(callbackTicket)只表示入队；ticket区分Executed、DroppedStale、OwnerClosed、CallbackFailed。不会仅因接受投递就声称handler已执行。

CallbackTarget 在投递及执行时均检查插件 lease 与对应对象修订号；对局目标还检查 generation/epoch。普通统计查询一般使用应用目标或房间目标，游戏写入前重新查单位快照取得新 UnitRef。并非所有数据库结果都应绑定 epoch——历史结算不因 resync 被丢弃。

### 租约、取消和关服

- 停用普通插件：先封闭新提交与回调，再取消尚未开始的租约任务；抑制已过期回调。运行中的普通 IO 合作取消，不承诺强杀。
- 存储事务：一旦取得数据库执行权，交由应用级存储服务完成到可判定边界；房间销毁不能把已开始事务当成已回滚。完成结果仍记入持久回执，过期插件不再收到回调。
- 在途任务继续执行插件闭包时，保留对应 classloader/resource 引用至结束；超时清理失败记入 CLEANUP_FAILED，不能提前宣称资源已释放或立即卸载同文件。
- 正常关服：停止接入和排名新局 → 封闭新后台工作 → 尝试提交待持久事实 → 限时排空数据库事务 → 关闭连接/池 → 关闭线程。不得在持有房间锁时等待后台回调。
- 到期未能确认：标记未完成/未知并报告，后台状态不能伪装为 COMMITTED。重启后从持久日志恢复；未落盘内存任务不声称可恢复。

上述“抑制过期回调”特指宿主管理的post/服务入口；已交给插件的CompletionStage及插件自行附加的dependent无法统一撤销。旧stage可能在停用后完成，所有宿主能力仍按lease拒绝，相关dependent结束前也不能提前卸载其classloader。

## 4. 存储 API：参数绑定、事务与明确提交结果

PluginContext 与 ApplicationPluginContext 拟增加同名 `io`、`storage` 属性，均绑定各自启用 lease。storage 由宿主绑定 plugin namespace 与管理员选择的数据源，不由插件传凭据。旧宿主默认能力返回 UNSUPPORTED，旧插件无需实现新方法。

```kotlin
interface PluginStorage {
    val dialect: DatabaseDialect
    fun <T : Any> query(query: QuerySpec<T>): StorageSubmission<List<T>>
    fun write(key: MutationKey, work: TransactionWork): StorageSubmission<CommitReceipt>
    fun findCommit(key: MutationKey): StorageSubmission<CommitLookup>
    fun migrate(plan: MigrationPlan): StorageSubmission<MigrationReceipt>
}

sealed interface StorageSubmission<out T> {
    data class Accepted<T>(val ticket: StorageTicket<T>) : StorageSubmission<T>
    data class Rejected(val reason: StorageFailure) : StorageSubmission<Nothing>
}
interface StorageTicket<T> {
    val id: String
    val completion: CompletionStage<StorageResult<T>>
    fun requestCancellation(): CancellationRequest
}

data class MutationKey(val id: String, val payloadDigest: String)
fun interface TransactionWork { fun execute(tx: DbTransaction) }
interface DbTransaction {
    fun execute(statement: SqlCommand): AffectedRows
    fun <T : Any> query(query: QuerySpec<T>): List<T>
}
data class SqlCommand(val template: String, val values: List<SqlValue>)
sealed interface SqlValue { /* Null、Text、Int64、Float64、Bytes，均复制不可变值 */ }
data class QuerySpec<T>(
    val template: String,
    val values: List<SqlValue>,
    val maxRows: Int,
    val mapper: RowMapper<T>,
)
fun interface RowMapper<T> { fun map(row: SqlRow): T }
```

RowMapper 在 DB lane 上运行，仅接收复制的标量 SqlRow，不暴露 ResultSet 或连接。要求短小、不做外部 IO、不调用宿主，返回受行数/字节预算约束的普通值。DbTransaction 是一次回调内的借用能力，离开回调或跨线程调用后失效；没有 commit、close、获取连接、改自动提交或切换事务隔离级别的方法。事务必须短小，不能在事务中等待游戏 action 或异步 Future。

查询超过maxRows或宿主结果字节预算时整体返回RESULT_LIMIT_EXCEEDED，不能悄悄返回部分统计；扫描/复制至多取预算加一的探测量，预算不承诺限制JDBC驱动内部所有分配。事务内任何SQL/映射异常将事务标为rollback-only，即使插件捕获该异常也不能继续commit部分结果；第一版不开放savepoint恢复。需要正常处理唯一键竞争时使用受支持方言的无异常条件写入或由宿主幂等门处理。

SQL 模板来自可信插件代码；所有玩家/请求数据通过 `?` 值参数绑定。表名、列名、排序方向不能作为值参数绑定，必须来自代码固定标识或宿主验证的枚举。schema 变更仅在 migrate 内执行。适配器禁止普通 SQL 入口执行事务控制、ATTACH、数据源切换或连接PRAGMA；这用于维护托管连接契约，不声称抵挡恶意同JVM插件。

query只读、write明确事务；query后端必须用可验证的只读连接/只读事务约束，而不是仅检查SQL以SELECT开头（CTE、RETURNING等不能据此分类）。SQLite可以使用以只读模式打开的查询连接并归同一lane所有；外部数据库验证实际只读事务是否生效。宿主保留内部迁移与写连接，不把改变只读模式的入口交给插件。公共查询不提供对外SQL endpoint。断连、锁冲突、超时等只返回结构化错误与诊断编号。后台线程恢复中断标志，不吞JVM致命错误。

### 持久幂等提交

StorageSubmission 与最终提交结果分开：

| 结果 | 承诺 |
| --- | --- |
| Accepted(ticket) | 进入有界任务队列，尚未保证数据库执行或落盘 |
| Value(value) | query/findCommit等成功返回值；它本身不声明有写事务提交 |
| Committed(receipt) | 事务 commit 已成功返回；包含 namespace/key/digest/commitId，时间仅用于审计 |
| AlreadyCommitted(receipt) | 同命名空间/key/digest 已存在，直接返回原回执，不执行闭包 |
| Rejected(code) | 未接受，或明确在提交前拒绝；KEY_CONFLICT 表示同key对应不同digest |
| RolledBack(code) | 明确完成回滚且未提交 |
| UnknownCommit(key) | RUNNING超时而后续仍可能commit，或commit发送/返回之间断连/进程退出，不能判断是否提交 |

StorageResult<T>是上述最终结果的有类型联合：Value<T>适用于查询/查回执/已确认完成的迁移，Committed与AlreadyCommitted携带CommitReceipt，仅用于write；拒绝、回滚、取消前置任务和UnknownCommit是不携带任意T的失败/未知分支。回调等待超时只决定ticket对外报告，不会把仍执行中的事务反向改成RolledBack。findCommit返回Found(receipt)、KeyConflict或Unresolved(key)，数据库不可达返回Unavailable；读不到记录不返回一个可诱导换键重试的“肯定未提交”。

同一事务内写 `storage_commits(namespace,mutation_id,payload_digest,commit_id)` 唯一记录与业务表；跨进程竞争靠数据库唯一约束/事务协调，不能只查内存set再写。重复键先核对摘要；并发同键要等待可判定状态或返回 IN_PROGRESS，不让两个闭包各自执行。write只返回CommitReceipt，不让框架假装能重建任意闭包返回值。

payloadDigest 对规范化业务命令计算，包含命令类型/版本、稳定业务键和所有影响写入的参数；不能使用不稳定的Map遍历顺序或对象toString。id/digest都由插件声明，框架不证明声明和SQL一致，因此“同键必须对应同意图”仍属可信插件契约。

mutation id有长度/字符上限，digest固定SHA-256格式。持久去重记录不自动按内存LRU或插件重启清除；清理/归档必须同时定义不再接受哪些旧键，不能删回执后承诺这些旧键仍绝不会重放。磁盘用量、备份占用、积压和去重元数据需要可观测配额。

UnknownCommit 后可查询 findCommit；在原事务最终结束前不能把“暂时没读到”当作“肯定没提交”。允许再次提交相同key/digest由数据库去重，但不自动生成新key，不自动重放不受约束的闭包。死锁/序列化失败如需重试，必须明确回滚且任务只含数据库副作用；第一版不自动重试write闭包。

这能保证同一数据库内按业务键不重复结算，不保证数据库与游戏动作组成分布式原子事务。现有 gameplay 内存账本也不会因此自动升级成持久账本。

## 5. SQLite 后端

默认使用跨平台 SQLite JDBC 包，不裁剪成Windows专用版本。正式数据库位于本地磁盘，不把同一个SQLite文件放网络共享供多台服务器直写。

- 每个数据库文件一个串行事务lane，连接仅由该lane使用。不同插件文件可以并行，但受全局预算约束；第一版不开放同文件多写连接。
- 初始化逐连接设置并回读 `foreign_keys=ON`、`busy_timeout`；关键数据库拟使用 `journal_mode=WAL`、`synchronous=FULL`，都要确认实际值，不能只执行后假设生效。
- WAL允许读写更好地并行，不增加同时写事务数量；第一版同lane查询仍排队，增加只读查询连接也不自动变成并行读取。
- SQL字段、索引、事务保持短小；队列满/锁等待到期可观察，不静默吞写。磁盘满、只读、损坏、迁移失败进入 UNAVAILABLE，禁止偷偷切换空内存库或新文件。
- 使用驱动可验证的在线备份或正常关闭后完整迁移；运行中不能只复制 `.db` 丢掉WAL。备份需校验、恢复演练及保留策略，迁移前保留恢复点。
- worker临时home删除不影响正式数据；Windows文件锁释放和Linux路径/权限/原生库加载分别测试。驱动提取原生库失败应明确报错，不能只在Windows smoke后宣称全平台已验收。

## 6. 外部数据库接入

第一外部后端选择 PostgreSQL；驱动和可选连接池仅由该后端装配。后续 MySQL/MariaDB 可新增方言，但没有适配与测试就返回 UNSUPPORTED_DIALECT，不把“JDBC有接口”当成SQL自动兼容。

```properties
# 拟议；尚不能放入当前server.properties期待生效
storage.default=local
storage.core.source=local
storage.source.local.kind=sqlite
storage.source.local.path=storage
storage.source.shared.kind=postgresql
storage.source.shared.jdbc_url=jdbc:postgresql://db.example:5432/tserver?sslmode=verify-full
storage.source.shared.username_env=TSERVER_DB_USER
storage.source.shared.password_env=TSERVER_DB_PASSWORD
storage.plugin.ranked.source=shared
```

管理员配置受信数据源，插件只获自己的逻辑命名空间。不在插件描述文件、日志、Web错误或数据回执中返回凭据。连接/借用/查询有超时，池容量不大于受控DB并发预算；数据库故障不拖死会话线程。多实例写共享库必须使用稳定serverId、全局matchId和数据库唯一键，不能依赖单进程锁。

两个数据库/数据源之间没有自动事务：核心比赛事实在core库、排位统计在插件库时，使用可重放比赛日志+插件库内的幂等消费，不能先更新统计再单独记“已消费”。更换后端是显式导出/迁移/核对过程，不是改URL后原SQLite数据自动出现。

多服共享排名还需显式选择共同identity realm和核心身份/比赛数据源（可将storage.core.source设为shared）。仅把ranked统计表放同一个外部库，不会自动让各服独立生成的PrincipalId或服务端scope变成同一玩家。

## 7. 迁移与恢复契约

MigrationPlan 包含命名空间、方言、递增版本、每步checksum和固定脚本/受限迁移函数。迁移版本与校验写入schema_history；已执行版本内容变化则拒绝启用。迁移先于对应插件接受业务请求，由应用级服务持有排他迁移锁；多worker共享库使用数据库锁/租约而非仅JVM锁。

SQLite支持的事务性步骤与外部后端非事务性DDL必须分别声明；非事务性步骤需要可恢复状态和人工介入路径，不能统一声称失败自动完全回滚。禁止自动降级schema。核心迁移失败停止身份/排位相关功能，插件迁移失败只使该插件存储不可用，不删除数据重建。

最少恢复状态：未迁移、可用、迁移中、迁移失败、关闭中、关闭失败。重启时核对schema、数据源身份、核心serverId、feedId与幂等记录。外部DB UnknownCommit先对账；SQLite异常退出后先让引擎完成日志恢复再开放消费者。

核心库与插件库的单文件备份不构成跨库同一时刻快照。整体备份清单须记录各库版本、核心feed高水位与消费者cursor；需要一致恢复点时暂停排位写入/消费后协调备份。恢复旧核心日志时更新feed incarnation或显式重建消费者，不能让旧cursor在相同feedId下越过已回退的数据。插件统计可以从保留的比赛事实重建，但源事实已经丢失时必须报告数据缺口，不能声称重建恢复了不存在的赛果。

## 8. 首个插件对框架的要求

排位不直接把 `RoomEvent.MatchFinished` 当成可靠消息。它现在不回放，而且结束后插件停用可能丢后台写入。核心新增应用级比赛事实日志，插件通过异步 MatchHistory 读持久页，再在插件库的同一个事务中写：已处理matchId、各玩家战绩、消费cursor。详见[排位设计](玩家身份与排位插件设计.md)。

身份查库、外部认证、战绩查询都不得阻塞入包线程或游戏线程；未就绪返回 RESOLVING/UNAVAILABLE，不能回退昵称匹配。房间对象失效不取消已经进入存储服务的历史结算事务；成功后不向新房间误投结果。

## 9. 实施切片与验收

| 切片 | 交付 | 必须覆盖的失败 |
| --- | --- | --- |
| A IO与回投 | 公共能力、预算、租约、应用/房间/对局目标、任务观测 | 队列满、错线程、过期目标、插件停用、关闭超时、中断与类加载器保留 |
| B SQLite存储 | 参数绑定、短事务、迁移、commit receipt、findCommit | 恶意输入值、事务异常回滚、重复键/不同digest、并发同键、磁盘满/锁等待、UnknownCommit、重启去重 |
| C 身份 | 兼容provider、长期principal、异步解析、证据分级 | 改名/换IP/同IP多人、伪造ID、缺失ID、服务端盐持久化、同ID同时在线、外部认证掉线 |
| D 比赛日志 | 冻结参赛身份、durable start/result、回放cursor | 先结束后入库、关房、worker崩溃、重复结果冲突、未决对局、旧cursor/GAP |
| E 胜负插件 | 统计命令、幂等消费、历史追踪、权限分级 | 结果重复、同库并发、赛季边界、AI/观战、身份未决、推断结果、重连、未知/取消对局 |
| F 外部DB | PostgreSQL方言、池与迁移、同一契约测试 | 网络断开/提交未知、多实例竞争、证书/凭据错误、池耗尽、schema差异 |

完成A/B不是D/E已可靠：依次取得证据。Windows和Linux都要做驱动加载、建库、事务、重启与备份恢复测试。SQLite/PostgreSQL分别运行相同业务约束集；不做镜像实现的空泛测试。

第一版不引入通用ORM、跨库分布式事务、任意后台回调强杀、游戏指令自动重放、账户资产商城或默认评分算法。预留接口不意味着这些能力已经交付。

## 10. 官方机制依据

- [JDK 21 ThreadPoolExecutor](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/ThreadPoolExecutor.html)：执行器容量与拒绝策略；宿主仍需补插件归属与回投。
- [JDBC Connection](https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/Connection.html)、[PreparedStatement](https://docs.oracle.com/javase/tutorial/jdbc/basics/prepared.html)：事务与参数绑定。
- [SQLite WAL](https://sqlite.org/wal.html)、[PRAGMA](https://sqlite.org/pragma.html)、[在线备份](https://sqlite.org/backup.html)：日志、逐连接设置与备份边界。
- [Xerial JDBC](https://github.com/xerial/sqlite-jdbc)、[PostgreSQL JDBC](https://jdbc.postgresql.org/documentation/use/)：各后端驱动与平台/连接配置。
- [CompletableFuture执行策略](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/CompletableFuture.html)：普通dependent的执行线程不保证隔离。

上述来源支持机制事实，本文的队列策略、命名空间、公共API和状态机是TServer的设计决定，不是驱动自动提供的功能。

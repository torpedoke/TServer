# Server 与 Room 框架接口与实施

**历史接口与实施记录（2026-10-29）**：本文保留当时代码和测试证据，下面的“当前/尚未实现”仅指当时基线；后续实际接线见[多房部署](多房部署接线与验收-2026-10-29.md)和[R1 记录](R1权威状态接入与验收-2026-10-31.md)。目标类型、能力和迁移顺序已由[组合式房间架构](组合式房间架构-2026-10-31.md)及[重构计划](组合式房间重构计划-2026-10-31.md)替代；这里的固定两角色和带引擎 Entry 不是新类型定义。

## 1. 组合边界

```text
ServerRuntime
  ├─ ServerRooms：多个本地托管单元，各自委托 RoomHost 管生命周期
  ├─ RoomDirectory：只读目录；LocalRoomDirectory 提供本地租约实现
  ├─ TransferCoordinator（可选）：转移状态机
  ├─ ClusterAgent（可选 SPI）：已认证控制连接的房间报告
  └─ DiscoveryPublisher（可选 SPI）：游戏列表登记与撤销

ManagedRoom
  ├─ GameRoom
  │    ├─ HostedGameRoom → GameSession → 原有官方适配器
  │    └─ SessionConnectionTransport → 通用连接身份与游戏连接映射
  └─ EntryRoom
       ├─ EntryFlow：接待、问答和等待逻辑
       └─ EntryBackend：监听、协议、连接与资源释放
            └─ ConnectionTransport：查询、消息、问答、跳转
```

入口模式 `REDIRECT / LOBBY` 是交互意图，后端可以是轻量协议或官方引擎。组装检查 mode 一致性、后端支持的模式及必需能力；运行时事件处理不按后端类名分支。Entry 没有 GameSession、开局或单位写入 API；EntryBackend 契约要求监听开放前封住所有开局路径。

GameRoom 为现有 HostedGameRoom 组合实例身份、连接和路由描述，不创建另一份引擎或对局循环。现有 launcher 仍走原来的单房启动流程；此次没有开启多官方引擎、修改监听端口或替换生产启动拓扑。

## 2. 模块与依赖

```text
server-runtime → game-contract → room-contract
              → server-api    → room-contract
game-headless → game-contract
```

`room-contract` 仅放中立值对象和宿主 SPI，不依赖官方引擎、runtime、Web 或插件。`server-api` 导出其中的公共值类型，不代表插件自动获得控制能力。身份 DTO 不能授予权限；TransferService、AdmissionClient、ClusterAgent 等宿主对象不能直接注入未授权插件/HTTP 请求。未来公开插件接口时，必须包装请求主体、插件租约、来源作用域和操作配额。

## 3. 标识与事实

- 稳定配置：`ClusterId`、`ServerId`、`RoomSpecId`。
- 运行实例：`RoomRef(ServerRef, RoomInstanceId)`，每次创建生成新实例 ID。
- 连接：`ConnectionRef(RoomRef, ConnectionId)`，不使用昵称、IP、槽位或跨房 PlayerId 授权。
- 业务：`TransferId`、`ReservationId`，调用方生成全局不复用的请求 ID。
- 资源兼容：`CompatibilityKey(protocol, content)`；content 由资源校验结果提供，不能使用目录名称代替内容标识。

`RoomDescriptor` 分离房间生命周期、游戏阶段、准入模式、容量、目标地址、池归属和能力集合。目录只发布不可变描述，复制集合，不暴露运行 Room 或官方对象。

GameRoom 默认不提供目标地址、真实容量或开放准入；在准确能力接入前不会成为选房候选。公开登记项使用独立 `RoomAdvertisement`，显示人数不进入准入计算。

## 4. 入口与连接契约

```kotlin
interface EntryFlow {
    val mode: EntryMode
    val requiredCapabilities: Set<RoomCapability>
    fun connected(arrival: EntryArrival)
    fun answered(answer: EntryAnswer)
    fun disconnected(connection: ConnectionRef)
    fun step()
}

interface ConnectionTransport {
    val capabilities: Set<RoomCapability>
    fun snapshot(): List<ConnectionState>?
    fun connection(ref: ConnectionRef): ConnectionState?
    fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission
    fun message(ref: ConnectionRef, text: String): RoomResult<Unit>
    fun question(ref: ConnectionRef, questionId: String, text: String): RoomResult<Unit>
}
```

未实现的网络动作返回 UNSUPPORTED。Submitted 只表示进入本地发送路径；Unknown 表示可能发生副作用，不能自动重发。

EntryBackend 每次最多取走指定数量的输入。EntryRoom 只把本实例、仍在线且确认为 ENTRY 的输入交给 EntryFlow；旧实例和离线输入被丢弃。断开事件可以在连接已经退役后通知流程清理。开局请求只交给后端拒绝，不交给入口业务流程处理。

SessionConnectionTransport 在宿主线程映射现有 MessageConnectionRef，并分配新的通用 ConnectionId。开局/返厅代次变化不自动退役仍存在的连接；断开或适配器身份变化会退役旧引用。实际发送仍使用原来的精确连接引用，由适配器再次核验。

## 5. 选房、准入与跨集群扩展

```kotlin
fun interface TargetSelector {
    fun select(request: RouteRequest): RoomCall<SelectedTarget>
}

interface AdmissionClient {
    fun reserve(request: ReservationRequest): RoomCall<ReservationGrant>
    fun lookup(target: RoomRef, transfer: TransferId): RoomCall<ReservationSnapshot>
    fun cancel(target: RoomRef, transfer: TransferId): RoomCall<Unit>
}
```

`RoomCall.poll()` 非阻塞读取已发布结果，null 表示等待中；它不能同步等待网络、数据库或 Future，不能重新发送已提交的操作。本地实现立即完成；远程/跨集群实现异步完成，框架无需改同步签名。`JoinTarget` 支持精确房间、集群内房间池和外部地址，`ClusterGateway` 保留跨集群选择与目标准入接口。

LocalRoomDirectory 使用有期限的租约。新实例替换同一稳定配置后，旧租约不能刷新或删除新实例；序号倒退/重复不延长租期。DirectoryTargetSelector 根据兼容性和可接纳事实过滤，优先填充已有大厅。目录提示不代替目标预留。

LocalAdmissionRouter 将多个精确 RoomRef 映射到各自的目标准入账本；撤销目标注册后，旧实例的预留、查询和取消均返回 STALE_ROOM。本地组合测试覆盖目录选房、目标预留、跳转提交和目标接纳确认；该测试使用模拟连接，不能视为真实网络验收。

RoomAdmissionLedger 是一个精确目标实例的单写者账本：

```text
RESERVED → CLAIMED → ADMITTED
    └────────┴────→ CANCELLED / EXPIRED / FAILED（按各状态允许的路径）
```

源方只有 reserve / lookup / cancel。claim / admit / left 属于目标适配器，分别依赖真实握手、注册与关闭事实。源方不能通过控制消息宣告 ADMITTED；源方 cancel 也不能撤销已 CLAIMED 的握手。

- 同一 TransferId、同一参数返回原预留；修改参数返回 KEY_CONFLICT，重试不延长 TTL。
- token 只允许一个连接认领；同一次连接的重复回调幂等。
- 成功注册把 pending 转成 occupied；过期任务不释放 ADMITTED 的真实占用。
- 公开直连也必须先 claimDirect，再在注册完成后 admit，不能挤占 handoff 预留。
- existingOccupancy 只计算账本以外的 AI、本地槽位等占用，不能重复计算已由账本管理的连接。
- 过期 CLAIMED 或 direct claim 后，目标必须拒绝迟到的注册完成并关闭连接；不能忽略 admit 的拒绝结果。
- accepting 回调必须同时检查 Supervisor 是否排空、游戏是否在战役室及官方开局门控。预留与开局协调仍需在目标适配器接通。

账本记录数量有界。forget 只能清除终态记录，由宿主在幂等保留窗口结束后调用；不能清除活动预留腾位置，也不能在遗忘后重新使用旧请求 ID。直连握手的待定占用默认 30 秒释放。

## 6. 转移状态机

```text
SELECTING → RESERVING → REDIRECTING → AWAITING_ADMISSION → ADMITTED
                  失败 → REJECTED
        外部目标已发包 → REDIRECT_SUBMITTED
          副作用不确定 → UNKNOWN → 继续查询目标
                              └→ ABANDONED（明确放弃观察，无成功结论）
```

TransferCoordinator 组合 TargetSelector、AdmissionClient、源 ConnectionTransport 查找与 TransferPolicy。宿主必须提供真实授权策略；LobbyTransferPolicy 叠加阶段检查，默认拒绝局内转移。局内能力保留，但须另外明确离场、结算与重连策略。

同一来源一次只有一个活动转移。异步选房消耗原始时间预算，目标预留只收到剩余预算。选房结束、预留结束到发包前都会复查源连接与策略。超时后迟到的预留会补偿取消，不发跳转；发包可能生效后不因源断开取消 token，也不重复发包。

目标报告 CLAIMED 不算成功，只有 ADMITTED 才完成受管转移。外部 Maker/Relay 地址没有我们的接纳控制面，只返回 REDIRECT_SUBMITTED。UNKNOWN 占用来源锁并继续对账；可信运维可在来源已离线且异步调用收敛后 abandon，状态仍不是成功。

状态机每轮轮转推进有限数量的操作，避免慢调用饿死后续请求。历史记录数量有界，终态由宿主按保留策略 forget；远程实现必须为自己的在途 RoomCall 提供超时结果，不能创建永远不收敛的调用。

## 7. 本地托管与现有房间接入

ServerRooms 注册稳定 RoomSpec 与可信工厂。每次 open 生成新 RoomRef，单房仍由现有 RoomHost 驱动，关闭未确认就保留旧实例。即使工厂误返回错误身份，也保留该实例进行清理，不把它遗失。

close 使用精确 RoomRef；旧实例不能关闭重建后的新房。drain 将房间从可调度状态撤出；目标账本的 accepting 回调须使用 acceptsReservations 叠加游戏阶段检查。shutdown 后不允许新增配置或重新开放。不同房间的非致命 step 异常分别关闭处理，继续推进其余房间。

ServerRuntime 组合 ServerRooms、目录及可选转移/集群/列表能力；没有 GameServer / EntryServer 继承树。ClusterAgent.report 接收带 ServerInstanceId 和递增序号的完整房间报告。控制接收方必须认证部署身份和换代权限，不能信任调用者自填的 server 字段。

当前可以在测试或后续组装入口中，用 GameRoom 包装已有 HostedGameRoom 后交给 ServerRooms。生产 launcher 的单房管理面与操作上下文仍保持现状；多房间管理 DTO、官方 worker 管理与远程控制 DTO 编解码是下一实施片。

## 8. 当前完成与下一实施片

已完成：中立契约、两种 Room 角色的组合壳、现有游戏会话连接桥、本地多房托管、本地租约目录、候选选择、目标准入账本、异步转移状态机及针对性测试。

尚未实现：

1. 官方 178 发包已接入 official115 适配器：定向连接在游戏线程复查，发送异常报告 UNKNOWN。控制台可在战役室使用 `players` 查看编号，再执行 `redirect 2 example.com 5123` 向指定真人提交跳转。此命令仅确认发送提交，目标房接纳回调与真实客户端验收尚未接通；其他未实现的适配器仍返回 UNSUPPORTED。
2. 轻量入口/官方引擎入口后端与具体问答、等待流程。EntryFlow 与 EntryBackend 是可测试的组装接口，当前没有开放新的真实监听。
3. 多官方 worker 的进程监督、端口与私有目录分配，以及生产 launcher/管理面多房接入。
4. ClusterAgent、ClusterGateway、DiscoveryPublisher 的真实网络实现、认证、线协议版本与超时。
5. 真实客户端的战役室/局内跳转验收，跨机器、列表登记、多集群与故障恢复验收。

下一片优先接目标准入与官方跳转，让一个真实客户端完成 A→B，再接 EntryBackend。随后用一个入口、两个目标、两个 Server 验证同一套异步控制流程。框架层测试只证明本地状态与依赖边界，不代表真实客户端或远程集群已通过。

## 9. 本轮验证

执行：

```text
./gradlew :room-contract:test :game-contract:test :server-api:test :server-runtime:test :game-headless:test :server-launcher:compileKotlin
```

结果：构建成功，新增 36 项框架测试通过。上述模块合计 607 项测试，其中 602 项通过、5 项按条件跳过，失败与错误均为 0。跳过项依赖尚未配置的官方测试引擎目录或当前环境不支持的符号链接。

覆盖重点：错误组装在开放监听前拒绝、旧房/旧连接隔离、租约换代与过期、预留/直连共同容量预算、重复请求与 token 认领、握手期间阶段变化、额外 AI 占用、异步选房预算、发送未知不重发、真实目标接纳才完成、单房故障不阻断其余房间，以及现有 HostedGameRoom 生命周期适配。未运行真实客户端或跨进程网络验收。

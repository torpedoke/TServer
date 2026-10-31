# Server、Room 与集群入口设计

**历史设计（2026-10-29，已被替代）**：本文保留当时的调研、转移设计和实施背景，不再是当前房间类型的规范。新模型与本篇“只有 Game/Entry 两类、Entry 可带官方引擎、仅按 GAME 角色选房”等描述不一致时，以[组合式房间架构](组合式房间架构-2026-10-31.md)和[重构计划](组合式房间重构计划-2026-10-31.md)为准；旧配置仍按[多房部署记录](多房部署接线与验收-2026-10-29.md)运行，待同批迁移。以下实施状态是当时快照，不能据此判断当前代码。

后续重构决策（2026-10-30，未实施）：[权威状态与全局编排](框架重构设计-权威状态与全局编排-2026-10-30.md)明确状态同时供调度、准入和 Web 使用，轻量模板进入跨 Server 的全局容量账本；[配置与生命周期策略](框架重构设计-配置与生命周期策略-2026-10-30.md)补充全员断连关房、无快照处置、官方预设和迁移。与本篇早期表述重叠时，以新设计的边界为后续实施依据，不能据此认定已落代码。

## 1. 设计结论

- `Server` 表示一个部署与管理单元；`Room` 表示它负责的一个运行实例。集群中的远程房间以描述和引用出现，不作为本地对象使用。
- `GameRoom` 承载权威游戏；`EntryRoom` 承载入口交互与排队。角色决定职责，后端决定实现，两者分开。
- `RoomAdvertisement` 只是列表登记项，不是房间，不加载引擎，也不单独监听端口。
- `Server` 组合房间托管、列表发布与集群接入能力；不建立 `GameServer`、`EntryServer`、`RelayServer` 三套继承体系。前两者可以作为部署预设的名称。
- 从第一版设计房间寻址、目标容量预留、连接身份、转移结果和跨节点控制。先采用单协调器，控制流不进入官方模拟与锁步。
- 跳转与大厅多房间按可实现设计；具体协议路径和客户端体验在实施时验证。第一版完整闭环包含入口、两个游戏房间和跨 Server 转移。

## 2. 联盟版的入口究竟是什么

当前参考目录中的联盟版入口使用原版引擎 session，不是单纯伪造一条列表信息：

1. `AutoHostPlugin.createManagedSessions()` 为入口与目标统一调用 `context.sessions().create()`，并建立 `SessionController`。
2. `entry_only` 限制控制策略，不是选择一个不带引擎的新运行时；启动参数将入口的 `relay_host` 置为 false。
3. `DedicatedServerRuntime.initialize()` 创建官方 `GameEngine` / `GameLogic`，持有官方网络引擎。
4. `RoomPoolCoordinator.handleConnected()` 把入口玩家移到观察位，排队或恢复原房路由；目标预留成功后发送重定向。
5. `uplist` 可覆盖列表上的地图、人数、状态等显示字段；这些显示值不改变实际容量和监听端口。

联盟版的“独立实例”也不等于独立 JVM：`SessionCoordinator.materialize()` 为每个 session 建立独立 URLClassLoader、线程组和命令执行器，再加载 `DedicatedServerRuntime`。TServer 当前有真实 CWD 与运行目录约束，因此本方案为官方引擎选择 worker 进程隔离，不直接照搬其类加载隔离方式。

参考文件：

- [入口与目标统一创建](../../联盟版/压缩文件/server-auto-host/src/main/java/cn/tesseract/soviet/server/plugin/autohost/AutoHostPlugin.java)
- [入口配置与启动参数](../../联盟版/压缩文件/server-auto-host/src/main/java/cn/tesseract/soviet/server/plugin/autohost/AutoHostConfig.java)
- [原版引擎初始化](../../联盟版/压缩文件/desktop/src/main/java/cn/tesseract/soviet/server/DedicatedServerRuntime.java)
- [session 的类加载与线程隔离](../../联盟版/压缩文件/server-bootstrap/src/main/java/cn/tesseract/soviet/server/SessionCoordinator.java)
- [排队、预留与跳转](../../联盟版/压缩文件/server-auto-host/src/main/java/cn/tesseract/soviet/server/plugin/autohost/RoomPoolCoordinator.java)
- [入口、列表显示和 lazy 目标说明](../../联盟版/压缩文件/docs/dedicated-server.md)

这说明联盟版选择了复用引擎的实现路径，不说明入口协议必须依赖完整模拟。TServer 的抽象不继承这个实现约束。

## 3. 对象边界

| 对象 | 职责 | 生命周期与限制 |
| --- | --- | --- |
| `Cluster` | 一个管理与调度域，聚合 Server 和房间目录 | 一个 Server 在第一版只归属一个主 Cluster |
| `Server` | 部署配置、受控操作、房间监督、集群连接 | 可管理多个 Room；不等同于一台物理机器或一个 JVM |
| `RoomSpec` | 可重建的配置：角色、后端、资源、监听和策略 | 是期望配置；配置存在不代表房间已运行 |
| `Room` | 一个已创建的运行实例 | 关闭后不复活；重建产生新实例身份 |
| `GameRoom` | 官方战役室、对局、规则、玩家与游戏插件 | 包含一个 `GameSession`；可运行多轮 MatchGeneration |
| `EntryRoom` | 接待、输入、排队、分配、跳转 | 不拥有对局，不开放开局或单位写入能力 |
| `GameSession` | 驱动一个官方游戏引擎的生命周期与受控能力 | 属于 GameRoom；不是通用 Room 的父类 |
| `RoomPool` | 一组按规则可分配的 GameRoom/RoomSpec | 可跨 Server；成员可按模式、版本、Mod 等筛选 |
| `RoomAdvertisement` | 游戏列表中的登记信息与连接目标 | 可以指向入口、游戏房或某个路由；不是容量事实 |
| `RoomBroker` | 选择候选目标、申请预留、编排分配 | 使用目录快照；容量最终由目标房裁决 |
| `TransferService` | 从源连接发起跳转并追踪目标接纳 | 用于 Entry→Game、Game→Game 和 Game→Entry |

这里的 GameRoom 包含战役室与实际对局两个阶段。“大厅”在文档中明确写为“游戏战役室”“入口房”或“房间目录”，避免都叫 Lobby。

Server 是部署与管理上的聚合。它的应用运行时与官方引擎 worker 可以分处不同进程；后续也不把一台机器只能运行一个 Server 写进模型。

## 4. 组合关系与模式

```text
Cluster
  ├─ RoomDirectory：存活、位置、容量提示、能力与兼容性
  ├─ RoomBroker：目标选择、排队分配
  └─ Server A / Server B / ...
       ├─ RoomSupervisor：配置实例化、worker、启停与排空
       ├─ ClusterAgent：登记、心跳、控制消息与结果回传
       ├─ DiscoveryPublisher：列表登记与撤销
       └─ Rooms
            ├─ GameRoom = GameSession + Admission + Connections + 可选 Transfer
            └─ EntryRoom = EntryFlow + Admission + Connections + Transfer
```

采用以下组合，保持可支持的配置有限且可校验：

- **角色与后端分离**：Game / Entry 是角色；OfficialEngine / ProtocolEntry 是后端。Game 只能使用具有权威模拟能力的后端。
- **能力端口与适配器**：网络动作、准入和观察通过有类型接口调用；官方对象与包编码留在适配层。
- **策略模式**：排队、选房、容量规则、公开与私有准入是可替换策略，不形成新的 Server 子类。
- **状态机与单写者**：每个房间的生命周期、准入及预留由所属运行时串行裁决；后台网络结果回投队列。
- **异步流程补偿**：转移失败释放尚未占用的预留；已发出跳转后不能假定可把客户端回滚到源连接。

不做任意组件随意拼装的通用框架。第一版只支持明确的 GameRoom、EntryRoom 两种角色，通过构造校验禁止 Entry 开局、Game 缺失引擎等组合。

`GameServer` / `EntryServer` 可作为启动预设：只托管 GameRoom / 只托管 EntryRoom。混合部署仍是同一种 Server。`RelayRoom` 留给真正的数据转发职责，不作为入口的别名。

## 5. EntryRoom 不必拥有原版引擎

两种后端遵守相同的入口业务契约：

| 后端 | 做法 | 成本与适用范围 |
| --- | --- | --- |
| `OfficialEngineEntryBackend` | 创建官方 session，限制为入口用途 | 复用现有握手、网络与战役室；消耗引擎实例、线程和内存，实际容量仍受引擎限制 |
| `ProtocolEntryBackend` | 仅实现入口流程需要的原版网络交互 | 不加载地图和对局模拟；需要独立实现并验证协议状态机与客户端兼容性 |

轻量入口的实现范围由产品体验决定：连接后直接跳转、使用 Server Question 输入选择、停留在可聊天的战役室，所需协议集合不同。它至少需要覆盖所选路径的包封装、版本/连接协商、输入与响应、超时关闭和跳转；是否需要完整注册、名单、地图与 Mod 握手，以该路径测试结果为准。

因此不把“假入口”等同于完整伪造一套游戏房间。一个只停留在连接问答阶段的入口，可以拥有入口连接和队列，却没有 GameSession 或游戏玩家槽位。需要长期停留在战役室的入口则有更多兼容工作。

建议第一版入口体验采用“连接 → 可选问答/提示 → 分配 → 跳转”。后端选择通过一次短小协议验证确定：能稳定覆盖该路径就用轻量后端；需要先复用官方引擎时，业务模型与集群契约不变。两个后端不要求第一版同时完整实现。

共用契约围绕 `ConnectionTransport`、`EntryArrival` / `EntryAnswer` 和准入。当前 `ConnectionTransport` 收拢连接查询、定向消息、问答与跳转，以能力集合声明支持范围；不要求不支持的方法假装成功。EntryRoom 不继承 GameSession，也不把现有 `GamePorts` 扩成万能引擎接口。轻量入口适配器与官方适配器可以共享纯协议编解码工具，但不共享官方网络对象。

### 入口体验与持续转发分开

EntryRoom 可以有两种交互模式，模式不与底层后端绑定：

- `REDIRECT`：玩家只经过连接、可选问答或等待流程，随后切换到目标房，不需要出现完整战役室。
- `LOBBY`：玩家实际停留在战役室，可以看名单、聊天或等待分配，但宿主拒绝开局；随后仍通过跳转进入目标 GameRoom。不能只隐藏开局按钮，网络请求与命令也必须受同一限制。

“转发”若指连接后引导玩家改连目标，就是上述 REDIRECT；若指玩家始终连着中介、游戏数据持续经过中介，则属于 Relay/Proxy 数据路径。后者与 Entry 的接待角色可以组合，但必须单独声明，不能把一次重定向与持续转发混成一个能力。

首版可只实现一种交互模式；协议轻量后端要实现 LOBBY 时，需额外验证战役室相关协议，不因没有模拟引擎就默认已具备完整战役室体验。

## 6. 列表、监听、房间和端口

```text
RoomAdvertisement ──→ JoinTarget
                         ├─ 直接连接 GameRoom
                         └─ 连接 EntryEndpoint + 可选 RouteSelector
                                                  ↓
                                           EntryRoom / RoomPool
```

- `ListenEndpoint` 表示实际绑定地址和端口；`AdvertisedEndpoint` 表示玩家可达的地址。公网地址、绑定地址、集群控制地址分开配置。
- 一个 Advertisement 不需要专属监听或引擎；多个登记项能否通过同一入口准确区分选中的路由，取决于列表/客户端是否把可识别选择信息带入连接。模型保留 selector，实际支持范围后续验证。
- 如果客户端连入时只能提供同一 host:port，且没有 selector，则服务端无法知道玩家点击了哪条同地址登记。此时选择独立端口，或连接后通过问答让玩家选择。
- 当前官方引擎后端仍按一个活动引擎绑定自己的游戏端口部署；多个 GameRoom 使用独立 worker 和游戏端口。
- Entry 使用官方引擎时同样占用一组实际游戏监听资源。轻量入口至少需要其连接路径使用的监听；TCP/UDP 是否都需要由实现路径确定。
- 共享轻量 Listener 可以按已验证的 selector 接待多个逻辑入口；不要求每个逻辑 EntryRoom 都独占端口，也不在第一版强制实现共享监听。
- `RoomSupervisor` 对端口实行预留，绑定成功才报告 Ready；释放未确认前不能复用。管理 HTTP、游戏监听、Mod 下载和集群控制端点分别核对冲突。

上架显示的人数、地图和状态与真实准入事实分开维护。入口不因为登记 `max_players=100` 就自动获得 100 人接待能力；整个集群人数也不冒充某个真实对局房人数。

## 7. 身份、寻址与状态

| 标识 | 意义 |
| --- | --- |
| `ClusterId` / `ServerId` | 管理域与稳定部署身份 |
| `RoomSpecId` | 稳定配置身份，如 entry-main、ranked-01 |
| `RoomInstanceId` | 每次创建 Room 生成的新身份，重建不复用 |
| `RoomRef` | ClusterId + ServerId + RoomInstanceId，集群命令的精确目标 |
| `SessionId` / `MatchGeneration` | 现有官方会话与对局作用域，只属于 Game 侧 |
| `ConnectionRef` | 当前 RoomInstanceId + 单次连接标识，重连必须更新 |
| `TransferId` / `ReservationId` | 一次转移流程及目标容量预留的幂等身份 |

现有 `MessageConnectionRef` 不直接升级为跨房玩家身份。后续提供独立的通用连接引用，并在官方适配边界与当前消息引用映射。游戏动作仍检查 SessionId、MatchGeneration 和对应玩家；连接跳转检查房间实例、连接有效性及操作策略，不强制让轻量入口制造 MatchGeneration。

跨房身份通过受信任的 handoff 上下文关联；昵称、IP、本地槽位、当前 PlayerId 都不作为全局账号。没有认证时只承诺持有 token 的连接被授权进入指定目标，不把 token 自动解释为账号认证。

状态分别维护：

- Room 生命周期：`STARTING → READY → DRAINING → CLOSING → CLOSED`，另有启动/清理失败；沿用当前清理未确认就保留引用的原则。
- Game 阶段：已有引擎战役室、对局、结束与返厅事实。
- 调度视图：可否接收新玩家、可用容量、版本/Mod 兼容性、报告新鲜度。

`READY` 不必然可分配；对局中、私有、排空、无容量和失联分别给出理由。未运行的 RoomSpec 是冷配置，不伪装成空闲的运行房间。

## 8. 集群控制职责

第一版采用一个显式协调器和每个 Server 的 ClusterAgent。协调器可与某个 Server 同进程部署；单机模式用本地实现，同一控制协议支持后续远程传输。

| 服务 | 权威范围 |
| --- | --- |
| `RoomDirectory` | 最近收到的房间描述；过期报告停止参与新分配 |
| `RoomBroker` | 候选排序、队列、公平与选房策略 |
| `RoomAdmission` | 目标房容量与准入；本地串行创建/消费预留 |
| `TransferService` | 源连接有效性、权限、重定向提交与流程结果 |
| `RoomSupervisor` | 所属 Server 的进程、端口、配置和 Room 生命周期 |

目录快照不是分布式锁。多个入口同时看见一个空位时，都必须向目标 RoomAdmission 申请；目标只接受能满足实际容量与预留预算的请求。直接连接与 handoff 同样进入目标准入，不能通过直连绕过预留计数。

控制消息携带 requestId、精确 RoomRef 和相对处理预算；接收端以本地单调时钟建立有效期，同一 requestId 重试不得重新延长期限。响应区分接收、进行中、完成、失败和结果未知。网络 IO 不阻塞游戏线程，不远程暴露官方对象或可执行闭包。控制通道认证部署身份并限制操作范围。

RoomPool 根据版本、地图/玩法、Mod 内容标识、是否可接新玩家等条件选房；“有空位”不代表客户端兼容。预检帮助路由，目标仍执行官方握手校验。自动开房由 Supervisor 根据 RoomSpec 和资源额度执行，不由列表发布者或插件直接启动任意进程。

游戏数据路径保持：客户端直连目标房官方网络引擎。协调器不转发锁步包，不维护第二份游戏模拟。

## 9. 跳转与接纳闭环

`Redirect` 是发送客户端重连指令的底层网络能力；`Transfer` 是受控业务流程；`Handoff` 是目标预留和接纳凭据。三者分别建模。

```text
玩家连接源 GameRoom / EntryRoom
  → 权限、源连接、模式与目标约束校验
  → Broker 选择候选 RoomRef
  → 目标 Admission 原子预留容量并签发短期一次性 token
  → 源房复查连接仍有效，提交重定向
  → 客户端连接目标并携带 token
  → 目标认领 token，完成自身注册/准入
  → 目标报告 Admitted，转移完成
```

预留至少区分 `RESERVED → CLAIMED → ADMITTED`，以及取消、过期、接纳失败。CLAIMED 表示握手占用在途，尚不能报告玩家已进房。重复消费只能关联同一次已认领尝试或被拒绝，不能产生第二份容量。成功后预留转换成实际占用，迟到的过期任务不能释放已占座位。

关键约束：

- token 由目标侧保存并验证，绑定目标 RoomInstanceId、TransferId、期限与可证明的身份上下文；目标重建后旧 token 失效。客户端看到的 query 只承载不透明 token。
- 第一版默认每个源 ConnectionRef 同时只有一个活动转移；多跳设置预算并阻止路由环。
- 发包受理不等于客户端收到；源断开不等于目标接纳。发送不确定或接纳回报超时标记 Unknown，按 TransferId 查询目标状态，禁止盲目重复发包或重新分配。
- 源正常断开可能正是跳转造成；进入发送阶段后不因源断开立即撤销有效 token。
- 发包前失败可取消预留并继续在入口排队；发包后失败无法保证源连接还在，依赖超时清理和玩家重新连入。自动回入口只有在客户端仍有可用连接时才可主动指令。
- 预留与开局互斥规则由目标串行执行：按有限宽限等待已发出的接纳，或在发包前拒绝新预留；不能无限阻止开局。
- 隐藏房是否必须 token、公开房是否允许直连、对局内精确重连分别配置。Game→Game 的对局中跳转默认拒绝，除非明确启用离场策略，不能悄悄影响胜负与结算。
- 跨服转移不携带单位、锁步状态或本局队伍，不等于迁移正在进行的对局。

任意外部 Maker/Relay 地址可作为结构化 `ExternalEndpoint`。若对方未实现我们的准入控制协议，只承诺重定向提交，不能声称已预留容量或已确认接纳。受管目标与外部目标在结果能力上明确区分。

### 跳转阶段与原房离场策略

本地 RWX 客户端源码的 `NetworkEngine` 在 packet 178 分支解析地址后调用连接切换流程，未按 gameHasBeenStarted 限制只能在战役室触发。接收线程把大于 100 的包交给同一处理路径；连接切换回调建立新连接后调用 disconnectNetworking，再接入新 socket。因此从代码路径判断，战役室与局内都可触发；本轮没有进行这两种场景的真实客户端验收。

模型允许 `Entry(REDIRECT/LOBBY) → Game`、`Game(LOBBY) → Game/Entry`，以及显式授权的 `Game(IN_MATCH) → Game/Entry`。局内转移会离开旧对局，不携带其模拟状态；旧房对断线、控制权、重连资格和胜负结算的处理遵循独立离场策略。未经验证不能把跳转等同于投降、清空单位或结算完成。

源房允许发起跳转与目标房允许接纳是两个判断：从局内离开，不代表可以作为新玩家进入另一场已开始的对局。第一版目标仍只接纳战役室新玩家，局内目标只允许已验证的原参赛者重连路径。协议能力不按 LOBBY 硬编码禁用，运行策略默认限制对局中转移。

## 10. 多集群

RoomRef 从第一版包含 ClusterId，路由目标可以是 `RoomRef`、`PoolRef(clusterId, poolId)` 或 ExternalEndpoint。

第一版一个 Server 只归属一个主 Cluster；一个 EntryRoom 的路由策略可以引用多个已配置的 ClusterGateway。因此“一个入口进入多个集群”不要求一个 Server 同时被多个协调器控制。

跨集群按明确授权的网关调用：源集群提出路由请求，目标集群选择目标并完成自己的预留；源端获取玩家可达 endpoint 与 token。各集群保留目录、准入和资源额度的权威，不合并为一套全局锁或全局队列。网络失败仍按相同 TransferId 对账。

跨集群网关是既有路由/预留契约的扩展点，第一版不做自动发现、跨集群账号同步、多主协调或复杂共识。需要公共账号与跨服资产时再接独立身份/事务存储，不能把各 worker 的本地 SQLite 文件当作集群共享数据库。

## 11. 进程与故障边界

建议部署形态：一个 Server 应用运行时监督多个官方 worker；一个官方 worker 同时只运行一个活动 GameRoom/引擎入口。轻量 Entry 可以运行在应用进程内的独立受控网络执行器中，必要时也可隔离进程。

```text
Server 应用进程：配置、管理面、Supervisor、Agent、可选轻量 Entry
  ├─ worker A：GameRoom A + 官方引擎，游戏端口 A
  ├─ worker B：GameRoom B + 官方引擎，游戏端口 B
  └─ 可选 worker E：官方引擎实现的 EntryRoom，入口端口 E
```

这是目标拓扑。当前 `EngineProcess` 只是父进程监督单个运行完整 TServer 的 worker；Web、应用插件和 RoomHost 仍在 worker 内。实施时须提取长期应用运行时和 worker 控制边界，不能只循环创建几个现有 adapter。

第一版故障处理：

- 协调器失联：已有官方对局继续；目录停止分配失联目标。没有有效预留时入口有界排队或明确提示不可分配。
- 目标 worker 退出：旧 RoomInstanceId、连接和预留失效；按配置重建新实例。旧快照/控制回复不能修改新实例。
- 协调器重启：重新登记，不凭缓存恢复“房间已存活”；在途转移询问仍存活目标，或保留 Unknown 至清理期限。
- Server 应用重启：第一版明确停止并回收受监督 worker，再创建新实例；存活探测与退出确认防止遗留进程和端口被重复接管。以后若支持保留并重接 worker，须增加 ownership fencing。
- 排空：先拒绝新分配，等待已有游戏与在途 handoff 按策略收敛，再关闭并确认资源释放。

日志关联 ClusterId、ServerId、RoomInstanceId、TransferId 和操作状态；token 不进入日志是设计目标，不是已验证事实。2026-10-31 已发现原版 worker 可能打印连接 query（含一次性 handoff token），参见[问答与身份设计](Entry房循环问答与身份接入设计-2026-10-31.md)。队列、预留、等待时长、可用房和失败原因可从管理面观察。

## 12. 与当前代码对接

| 现有位置 | 演进方向 |
| --- | --- |
| `RoomHost` | 保留单实例创建/释放状态机；上层 Supervisor 管理多个托管单元，不把它改成集群总控 |
| `HostedGameRoom` | GameRoom 角色的现有实现基础；消息、命令、插件仍随本房生命周期创建和销毁 |
| `GameSession` | 保留官方引擎与单房间游戏语义；不加入目录、RPC、跨集群选房 |
| launcher / `EngineProcess` | 组装应用与 worker；增加多 worker 监督、独立配置/目录、端口分配和控制协议 |
| runtime application | Server 应用服务、Supervisor、目录客户端、Broker/Transfer 编排 |
| `game-contract` / `game-headless` | 官方连接校验、重定向/问答动作、token 接纳接点；编码和线程操作留适配器 |
| `server-api` | 插件使用的房间引用、目录只读查询、受限选房与转移 API；按能力提供，不暴露 worker 或网络对象 |
| `server-web` | 多房间与转移管理入口，继续提交应用操作；HTTP 不直接访问官方对象 |

runtime 的组合实现位于 `tserver.runtime.room`。已新增中立的 `room-contract`：`server-api` 与 `game-contract` 都通过 api 导出它，供上层引用和官方适配边界共用；它不依赖任何引擎或插件模块。跨进程传输仍须显式定义 DTO 编解码与版本，不把 Kotlin 对象布局当成线协议。

现有插件生命周期先保留 APPLICATION / ROOM。应用插件不能假定只有一个房；游戏能力仅向 GameRoom 插件提供，入口插件获得入口能力。选房策略可由插件扩展，权限、容量裁决、token 与资源清理仍属于宿主。

## 13. 内测实施路线

### P0：先落结构与契约

- 固定 Server / RoomSpec / RoomInstance / RoomRef、Game/Entry 角色和后端边界。
- 定义目录、控制操作、准入、转移结果与结构化 endpoint；明确本地与远程调用的同一语义。
- 把现有单房作为第一个 GameRoom 接入，保持已有开局、返厅、关房与插件语义。
- 验收：旧实例操作不能作用于新房；Entry 不获得 Game 能力；单房已有闭环保持可用。

### P1：跑通网络能力和目标准入

- 实现重定向、必要的问答/输入与目标 token 接纳；短验证选择 Entry 后端。
- 完成 RESERVED / CLAIMED / ADMITTED、TTL、幂等、容量与开局协调。
- 用两实例真实客户端验证跳转路径，不因协议细节回头修改 Server/Room 职责。
- 验收：重复 token、并发抢最后一个位、源发送后断开、目标重建和接纳超时均有确定边界。

### P2：第一版集群闭环

- 增加 RoomSupervisor、多 worker 和控制通道；目录/Agent/单 Broker 可以先同机部署。
- 至少两个 Server、一个 EntryRoom、两个 GameRoom，通过同一套远程控制路径完成登记、预留和转移。
- 接入独立列表登记模型；一入口多登记的路由区分方式逐项实测。
- 验收：双入口并发不超卖；对局房不接普通新分配；杀目标/协调器不会错误报告转移成功或影响其他对局；各房插件和数据目录隔离。

### P3：跨机器与房间池运行

- 配置公网 endpoint、控制身份与网络超时；按 RoomSpec 冷启动、预热、空房回收与容量上限管理。
- 增加排空、重连路由、Mod 兼容过滤与管理面诊断。重连路由只使用可验证身份。
- 验收：跨公网地址、连接中断与启动失败下，不循环开房、重复发包或复用未释放端口。

### P4：多个集群的显式路由

- 实现 ClusterGateway，入口按模式/区域选择目标集群，复用既有预留与转移流程。
- 外部 Maker 目标以 ExternalEndpoint 接入；能力不足时保持明确的提交结果。
- 验收：跨集群超时可对账、无路由环、一个 Server 不受多个管理者争抢控制。

框架从 P0 就容纳集群；内测首个完整交付到 P2。自动扩容、多集群与协调器高可用按实际需求增加，不改变已经确定的身份、准入和结果语义。

# 联盟版与 HPS 玩家身份机制

本文只记录源码事实与据此能成立的设计边界。源码中的“UUID”“fingerprint”通常表示游戏连接标识；没有发现它们携带服务端可验证的玩家凭证。文中“建议”均为 TServer 设计提案，不是现有实现。

## 证据范围与版本

| 输入 | 实际内容 | 对本文的意义 |
| --- | --- | --- |
| `D:/1Code/RW-HPS-master - Maker` | 根目录不是 Git 工作树；Gradle 实际启用的服务端模块是 `Server-Core` 和 `Server-All`；`Server-Core` 的版本常量为 `3.0.0` | HPS 主实现 |
| 同一目录的 `RW-HPS-NEW` | 独立 Git 仓库，仅一个初始提交和 `README.md`，没有服务端身份实现 | 不能据此推断另一套用户系统 |
| 同一目录的 `API` | 主要是放置单位等工具，不是玩家认证服务 | 不属于身份链 |
| `D:/1Code/RW/联盟版/压缩文件` | 不是 Git 工作树；目标为 1.15，包含 `desktop`、`server-bootstrap`、`server-auto-host`、`server-api` 等模块 | 联盟版主实现 |
| `D:/1Code/RW/联盟版/me` | 只有 `static-mixin` 的 Maven/Gradle 产物，没有联盟版 Java 源码 | 不参与身份判断 |

没有读取或接入真实用户库、封禁名单、token 文件或外部检查服务。两个根目录的 `.agents` 中没有可用于本任务的规则文件，未发现额外的 `AGENTS.md`。

## 已确认结论

1. **原版 packet 110 的玩家标识由客户端随注册包发送。** 联盟版明确按 `packageName, registerVersion, networkVersion, clientVersion, playerName, password, connection label, fingerprint, ...` 读取；`fingerprint` 只在 `registerVersion >= 2` 时存在。
2. **HPS 的 `connectHexID/registerPlayerId` 来自同一注册包中的一个字符串。** Relay 路径直接 `readString()` 后赋值，没有在服务端重新哈希、签名或绑定账号；Headless 路径从游戏玩家对象 `playerData.O` 取得该值。源码注释称其为 “UUID-Hash”，但服务端比较链路按原字符串进行。
3. **本次检查的玩家接入链路没有发现凭证认证。** 未发现客户端 UUID 的 HMAC、服务端签名、账号密码交换、证书或可信身份服务回执。HPS 的 MySQL 表虽有 `username/pass` 列，业务代码不拿它们验证登录；HTTP `webToken`、Web cookie、控制连接 token、Relay Proof-of-Work 和联盟版手递 token 都不证明“这个 UUID 属于某个玩家”。这不是对所有历史分支或外部运营系统的认证能力作穷尽结论。
4. **IP 是服务端观察到的传输层地址。** HPS 从 socket/Netty channel 的 `remoteAddress` 取值；联盟版玩家事件不含客户端自报 IP。未发现原版注册包提供可被当作可信来源的玩家 IP。
5. **HPS 的服务端命名空间可跨重启保持。** `serverConnectUuid` 通过持久化设置首次随机生成，之后加载原值；HPS 把它写入游戏引擎的 `networkServerId`。同一数据目录重启后命名空间不变，不同数据目录或不同 HPS 实例会不同。
6. **联盟版的指纹命名空间只在当前协调进程内稳定。** `routingServerId` 在进程启动时随机生成且未持久化；所有同一进程中的 session 共享它。联盟版注释明确说明，进程重启时所有对局都已销毁，无需保留重连路由。
7. **default 兼容 provider 可以成立，但只提供“游戏提供的连接标识”级别能力。** 它可支持同一命名空间内的重连、对局恢复和服务端本地封禁；不能支持跨服合并账号、可信排行榜、凭证级管理权限或无法伪造的身份。

## packet 110 到实现字段

联盟版的注册解析给出了可用于对齐的字段顺序：

```text
packageName:           UTF
registerVersion:       int32
networkVersion:        int32
clientVersion:         int32
playerName:            UTF
password:              nullable UTF
connection label:      UTF,     registerVersion >= 1
client fingerprint:    UTF,     registerVersion >= 2
core-unit checksum:    int32,   registerVersion >= 3
integrity response:    UTF,     registerVersion >= 4
mod/integrity ext:     UTF,     registerVersion >= 5
```

依据：

- `D:/1Code/RW/联盟版/压缩文件/desktop/src/main/java/cn/tesseract/soviet/server/mixin/NetworkEngineHandoffMixin.java:29-59`
- 同一读取器注释明确说它“exposes the original packet-110 identity ... without changing the stock registration packet on the wire”，见该文件 `:18-25`。
- 联盟版另有同样的字段偏移解析，称作 “stable client fingerprint carried by packet 110 v2+”，见 `desktop/src/main/java/cn/tesseract/soviet/server/DedicatedRelayPacket.java:200-219`。

HPS Relay 对 packet 110 的读取是：

```text
readString()        // package
skip(12)            // registerVersion + networkVersion + clientVersion
readString()        // name
readIsString()      // nullable password
readString()        // connection label
registerPlayerId = readString()
```

依据：`D:/1Code/RW-HPS-master - Maker/Server-Core/src/main/java/net/rwhps/server/net/netconnectprotocol/realize/GameVersionRelay.kt:480-495`。HPS 在这一段没有检查 `registerVersion >= 2`；遇到旧包或畸形包时应按兼容风险处理，不能假设每次都有有效指纹。

HPS Headless 的后续映射是：

- `GameVersionServer.registerPlayerId` 返回 `player.connectHexID`：`Server-Core/src/main/java/net/rwhps/server/plugin/internal/headless/inject/net/GameVersionServer.kt:80-81`
- `connectHexID` 代理到游戏玩家对象的 `O` 字段：`Server-Core/src/main/java/net/rwhps/server/plugin/internal/headless/inject/core/link/PrivateClassLinkPlayer.kt:58-59`
- `PlayerHess.connectHexID` 对外暴露同一值：`Server-Core/src/main/java/net/rwhps/server/game/player/PlayerHess.kt:103-104`

因此，“UUID 从哪里来”的已确认答案是：**来自客户端注册握手所携带的 opaque 字符串，经游戏对象进入 HPS 的 `connectHexID`，或直接由联盟版读取为 `client_fingerprint`。两个服务端都没有把它升级成经认证的主体。**

源码未包含原版客户端的生成函数，所以以下仍属未确认：精确拼接顺序、哈希算法、客户端何时轮换 `networkClientId`、Android 与桌面版是否完全一致。联盟版注释称指纹由 `networkClientId + networkServerId` 派生，但只能作为实现意图，不能据此让服务端自行重算并“验证”客户端。

## 字段与用途对照

| 字段 | 生成或读取位置 | 生命周期与存储 | 源码中的比较或用途 | 信任级别 |
| --- | --- | --- | --- | --- |
| HPS `connectHexID` / `registerPlayerId` | packet 110 的尾部字符串；Headless 从 `playerData.O` 取得 | 在线对象内保存；以字符串键写入管理员、封禁和排位数据 | 重连查找、同名冲突检查、禁封、管理员、排位 | 未经认证的游戏断言；客户端可尝试伪造 |
| HPS `bannedUUIDs` | `connectHexID` | HPS `Settings.bin` 中持久化 | 玩家加入时精确字符串相等 | 仅在本 HPS 命名空间有意义 |
| HPS 精确 IP ban | channel/socket 的远端地址 | 管理数据中持久化 | 字符串相等 | 传输观察值；NAT、代理和换网会改变 |
| HPS `ipLong24` | 服务端从远端 IP 派生 | 管理数据中持久化 | IPv4 抹去末段后比较；连接限流也使用它 | 粗粒度风险桶，不能当账号 |
| HPS Relay PoW | 服务端发 challenge，客户端回 response | 单连接 | 只验证 challenge/response 是否匹配 | 证明连接端执行了协议，不绑定玩家 |
| HPS bind code / external console | 玩家输入绑定码；或向配置的外部 `apiConsole` 查询 | `bind/*.json` 等 | 按 hex 找 QQ/账号映射 | 取决于外部系统；HPS 本身只做映射查询 |
| HPS MySQL `USER.uuid` | `WipedOutResourceLogger` 把 `connectHexID` 写入 | 外部 MySQL，由插件启用 | 见下方的名称优先查找 | 未经认证的标识，不能当登录凭据 |
| 联盟版 `client_fingerprint` | packet 110 v2+ | `ConnectionIdentity` 和进程内 routing map | 精确字符串匹配，用于换房或断线后的路由 | 未经认证的游戏断言 |
| 联盟版 `connection_id` | 服务端连接实例 | 当前 socket 生命周期 | 管理操作和事件定位 | 服务端生成的会话句柄 |
| 联盟版 `player_id` | 原版游戏引擎 | 玩家对象/对局内 | 玩家列表、移动、踢人等 | 对局内编号，会复用 |
| 联盟版 `handoff_token` | 服务端随机 UUID 派生的一次性 token | 目标 session 内存，默认 30 秒 | packet 160 query 认领、默认只认一次 | 短时路由能力，不是长期身份 |
| 联盟版服务器密码 | 客户端发原版 password，原版游戏校验 | 连接或配置 | 进入房间的门槛 | 房间口令，不是玩家账号 |
| HPS/联盟版 HTTP 或控制 token | 运维配置或环境变量 | 进程/接口会话 | 管理 API、Web UI、协调器 | 管理面鉴权，不是玩家身份 |

“rawUuid”“hashedUuid”“verificationToken”这三个字面字段在本次目标源码检索中没有出现。实现中的相近名称是 HPS 的 `registerPlayerId/connectHexID/serverConnectUuid/serverHessUuid`，以及联盟版的 `client_fingerprint/handoff_token`。

## HPS 的实际行为

HPS 在在线玩家管理中把 `connectHexID` 当作玩家键：

- 已有相同 `connectHexID` 的连接会替换同一 `PlayerHess` 的连接对象，而不是建立新玩家：`Server-Core/src/main/java/net/rwhps/server/game/manage/PlayerManage.kt:57-90`
- 加入时直接检查 `bannedUUIDs.contains(player.connectHexID)`：`Server-Core/src/main/java/net/rwhps/server/game/Event.kt:43-60`
- 封禁同时记录 `connectHexID` 和当前连接 IP：同一文件 `:176-198`
- 管理员数据也以 `connectHexID` 为键：`Server-Core/src/main/java/net/rwhps/server/net/Administration.kt:95-108`
- 排位把分数存在以 `connectHexID` 为键的 `RankData.json`：`Server-Core/src/main/java/net/rwhps/server/plugin/beta/rank/RankSystemMain.kt:28-59, 79-87`

这解释了一个重要风险：重复或伪造的 `connectHexID` 会进入重连、权限、封禁和计分链路。服务端没有在这些路径中证明客户端拥有该值。

HPS Relay 还会用 `registerPlayerId` 拒绝未开局时的重复 hex，并以 `BAN$ip`、`KICK$registerPlayerId`、`KICK${ipLong24}` 分别做房间级限制：

- `GameVersionRelay.kt:496-542`
- 新协议 forwarded-client 包里的注释虽然写着 “User UUID”，该字段仍来自上述注册字符串或服务端派生的路由值，不是认证票据：同一文件 `:436-456, 588-605`

HPS 的 `NetConnectProofOfWork` 只验证服务端 challenge 的结果，验证函数比较挑战结果和类型；它没有参与 `connectHexID` 或管理员比较：`Server-Core/src/main/java/net/rwhps/server/util/algorithms/NetConnectProofOfWork.kt:23-145`。HTTP 认证把 `webToken` 换成 24 小时 cookie：`Server-Core/src/main/java/net/rwhps/server/plugin/beta/http/Authentication.kt:112-147`，同样不是玩家登录。

## server UUID、盐作用域与重启

| 实现 | 服务端标识 | 生成与持久性 | 对玩家标识的影响 |
| --- | --- | --- | --- |
| HPS | `serverConnectUuid` | `PluginData.value(UUID.randomUUID().toString())`，文件为 `data/Settings.bin`；首次生成后从文件加载 | 同一数据目录重启保持；换数据目录或新实例改变 |
| HPS | `serverHessUuid` | 首次由 `serverConnectUuid + 新随机 UUID` 做 SHA-256 后持久化 | 同一 HPS 实例重启保持；它替代协议中的服务器 UUID，不是玩家标识 |
| HPS | 引擎 `networkServerId` | `Application.serverConnectUuid` 在开服前写入 | 作为客户端感知的服务端命名输入；源码注释称设置它可避免 Admin/ban 不持久 |
| 联盟版 | `network_server_id` / `routingServerId` | 每个 coordinator 进程启动时随机；未持久化；写入该进程内所有 session | 同一进程跨入口房和目标房稳定；进程重启后改变 |
| 联盟版 | `network_client_id` | 每个 session config 缺失时随机生成；同一 session 休眠/物化时保留，是否有跨 TOML 重启持久化不由该字段保证 | 使一个 session 像独立游戏安装；与真实外部账号无关 |

HPS 依据：

- `Server-Core/src/main/java/net/rwhps/server/core/Application.kt:37-46`
- `Server-Core/src/main/java/net/rwhps/server/plugin/internal/headless/inject/core/link/LinkGameNet.kt:97-102`
- `Server-Core/src/main/java/net/rwhps/server/dependent/redirections/game/NetPacketRedirections.kt:35-40`：另一个服务端UUID读取重定向返回serverHessUuid，不能把两个持久字段混为同一个协议输入。

联盟版依据：

- `D:/1Code/RW/联盟版/压缩文件/server-bootstrap/src/main/java/cn/tesseract/soviet/server/SessionCoordinator.java:55-61, 469-488`
- `desktop/src/main/java/cn/tesseract/soviet/server/DedicatedServerRuntime.java:184-195`

因此，**同一 HPS 数据目录内**的 `connectHexID` 在重启后通常可继续对应同一本地排位或封禁记录；**跨 HPS 实例**不保证同名可移植。**同一联盟版进程内**的 `client_fingerprint` 可用于跨 session 路由；**联盟版进程重启后**不能把旧指纹当稳定的跨重启身份。以上均以客户端未轮换其 `networkClientId` 为前提，且不构成认证保证。

## 联盟版的实际行为

联盟版把 packet 110 的指纹保存到 `ConnectionIdentity.clientFingerprint`，并随事件输出 `player.connected/player.disconnected`：

- `desktop/src/main/java/cn/tesseract/soviet/server/DedicatedServerRuntime.java:3624-3648, 3970-4013`
- 断线时仅在有指纹且游戏已开局时进入 `reconnectablePlayers`：同一文件 `:3711-3745`

自动房间协调器只在 `in_game` 或 `paused` 状态按指纹建立恢复路由；踢出/封禁不建立恢复路由；全部真人离线后才开始房间级宽限倒计时：

- `server-auto-host/src/main/java/cn/tesseract/soviet/server/plugin/autohost/RoomPoolCoordinator.java:291-378, 798-821`
- 文档也明确说不会用名字或 IP 猜身份：`D:/1Code/RW/联盟版/压缩文件/docs/dedicated-server.md:474-479, 567-571`

联盟版的 `handoff_token` 是另一层：它由服务端生成，默认 30 秒，记录来源 session/connection，并通过 packet 160 query 被目标房认领；它能证明进入某个隐藏目标房的预留来源，不能证明长期玩家身份，也不能跨进程保留：

- `desktop/src/main/java/cn/tesseract/soviet/server/DedicatedServerRuntime.java:960-1020, 3634-3666`
- `desktop/src/main/java/cn/tesseract/soviet/server/DedicatedRelayPacket.java:180-198`

联盟版 `server-api` 只暴露 session 操作和事件数据；未提供账号认证接口：`server-api/src/main/java/cn/tesseract/soviet/server/api/PluginContext.java:7-26`、`SessionGateway.java:7-47`、`PluginEvent.java:3-31`。

## IP 检查的真实级别

HPS 的 IP 来自实际传输连接，而非注册包字段：

- Netty 路径取 `channel.remoteAddress()`，UDP 路径取 `socket.remoteSocketAddressString`：`Server-Core/src/main/java/net/rwhps/server/net/core/ConnectionAgreement.kt:57-77, 91-110`
- `ipLong24` 生成时 IPv4 清零最后一个 octet：`Server-Core/src/main/java/net/rwhps/server/util/IpUtils.kt:66-76, 101-109`
- 连接频率限制按完整 IP 计数，超限后把 `ipLong24` 加入自动封禁：`Server-Core/src/main/java/net/rwhps/server/plugin/beta/ConnectLimit.kt:36-69`
- 连接建立阶段检查 `bannedIP24`：`Server-Core/src/main/java/net/rwhps/server/game/EventGlobal.kt:75-80`

这意味着 HPS 有两种不同粒度：玩家/房间封禁常保存精确 IP，连接滥用则可能封一个地址块。IPv6 的 `ipLong24(... false)` 实现还会消掉各分段，源码结果不能当可靠的 IPv6 主体键，部署前需要另外验证。

联盟版的对局玩家事件不包含 IP，`ConnectionIdentity.eventData()` 只有连接、玩家、名称、指纹、版本、状态和原因：`DedicatedServerRuntime.java:3998-4013`。只有密码提示等状态事件可能携带 `remote_address`：同一文件 `:3592-3604`。它没有把 IP 用作默认跨对局身份。

结论：**IP 只适合做连接风险、连接限流和临时运维信号。** 它不能区分同一 NAT 后的玩家，也会因 NAT、IPv6 隐私地址、代理和换网而变化；没有证据表明这些源码从可信代理头取得玩家 IP。

## 外部数据库与检查接点

HPS 唯一明确的外部玩家相关存储是 `UserDatabase`：

- `DatabaseConfig` 的 schema 为 MySQL `host/port/database/username/password/useSSL/timezone`：`Server-Core/src/main/java/net/rwhps/server/plugin/beta/database/DatabaseConfig.kt:8-27`
- `USER` 表 schema 为 `id,name,uuid,qq,username,pass,stuff`，其中仅 `uuid` 唯一：`Server-Core/src/main/java/net/rwhps/server/plugin/beta/database/UserDatabase.kt:88-127`
- 业务代码不读取 `username/pass` 做玩家登录；创建行时这两列写 `null`：同一文件 `:192-207`
- 保存资源时先按玩家名查，再按 `uuid` 查：同一文件 `:279-316`。这让同名玩家存在串号风险，不能作为全局身份模型。
- 使用它的 `WipedOutResourceLogger` 在 `LoadCoreCustomPlugin.kt:66-69` 被注释掉；默认加载清单没有启用该数据库用户链路。

HPS 的绑定插件会向配置的 `apiConsole` 发 `/api/getBindData?hex=...`，或在本机 HTTP 接口按绑定码登记 hex/name/IP，见 `BindEvent.kt:35-75`、`PlayerBindMain.kt:73-121`、`BindDataJson.kt:9-15`。这是外部映射接点；外部系统是否存在凭证验证不在本仓库内，不能仅凭它宣称 HPS 已有账号认证。

联盟版没有找到玩家账号数据库或外部玩家检查服务。只有进程控制 token、一次性房间 handoff token、原版房间密码和 Web renderer bearer token。

## 默认兼容 provider 的成立边界

默认 provider 可以采用以下分层，且必须把这些字段分开暴露：

| 层 | 默认值 | 可做的事 | 不可做的事 |
| --- | --- | --- | --- |
| `connection` | 服务端生成的连接实例 ID | 踢人、移动、发送、日志关联 | 跨断线身份 |
| `game_subject` | packet 110 的 hex/fingerprint opaque 字符串，附 `GAME_ASSERTION` | 同命名空间重连、临时玩家记录、本地排位 | 证明玩家、跨服合并 |
| `namespace` | HPS 持久 `serverConnectUuid`；联盟版仅进程生命周期 `routingServerId` | 隔离两个服务端上的同名标识 | 当作账号 ID |
| `network_context` | 远端 endpoint；可选粗粒度 IP 桶 | 限流、风险提示、运维排查 | 玩家主键 |
| `account` | 默认无 | 由显式 credential provider 填写 | 从 UUID/IP 推导 |

建议内部采集provider保留原始`game_subject`、来源方案、`assurance=unverified`、`namespace`和服务端`connection_id`，但公共插件接口默认只给脱敏指纹与长期档案引用。需要持久化时，保存`(namespace, scheme, subject_digest)`和审计证据，subject_digest使用部署独立密钥摘要，只用于去重和隐私收敛，不能宣称认证。credential provider成功验证后另给account_ref与assurance=verified；两者不要覆盖或伪造同一UUID。

**这个默认 provider 可以成立**，作为“原版/联盟版/HPS 无凭证客户端兼容层”，覆盖断线重连、同一部署内的本地排位、临时封禁和插件观测量。**它不能成立为跨服账号系统或可信排位身份源。** 插件判断权限或合并成绩时必须以 assurance 和 namespace 为条件；未认证主体只能进入 guest/provisional 通道。

对无凭证客户端建议保持以下行为：

- 允许进入普通或兼容模式，使用 `game_subject` 作为命名空间内 provisional ID；缺失 fingerprint 时只使用本次 `connection_id`。
- 同一部署内可恢复本地积分和封禁；跨部署只产生新 guest，不自动认领旧账号。
- 同一fingerprint并发连接进入明确冲突状态；重名但不同ID不合并；缺失指纹降为当前会话访客，不伪装成已解析长期档案。这些是不同状态，不应一律叫“冲突”。
- IP 只附风险标签和限流计数，不决定账号归属。管理员操作使用服务端控制凭证，不从协议 UUID 推导权限。
- 需要可信账号、跨服排行榜或可申诉身份时，增加显式credential provider或一次性的外部报名/绑定流程；已检查的原版游戏注册包未提供这类可复用的玩家凭证。

## 仍未确认

- 原版客户端生成 packet 110 指纹的精确公式。两份源码只能确认字段位置与 `networkClientId + networkServerId` 的实现意图，不能确认哈希细节。
- 各历史 HPS/联盟版分支、Android 客户端和不同注册版本的字段兼容性；本文只覆盖上述快照。
- 客户端何时创建、恢复或轮换 `networkClientId`，以及用户是否可主动使 fingerprint 变化。
- HPS 的 IPv6 粗粒度封禁在真实 Java 运行时的效果，以及 NAT/代理部署下的实际碰撞率。
- 是否存在本仓库之外、由运营商自行实现的 credential provider；本次没有访问任何外部服务或真实数据库。

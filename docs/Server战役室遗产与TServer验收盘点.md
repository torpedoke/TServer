# Server 原版战役室遗产与 TServer 验收盘点（只读调研）

范围：`D:/1Code/RW/Server` 原版实现与 `D:/1Code/RW/TServer` 当前代码。本文只记录源码证据；截图展示的房主按钮/名单/聊天作为验收目标，未在源码或截图验证的功能不视为已实现。

## 可复用的 Server 机制

| 验收项 | Server 证据（路径:行） | 官方调用/传播路径 | 复用与边界 |
|---|---|---|---|
| 名单：名字、槽位、队伍、颜色、ping、AI/旁观状态 | `server-api/src/main/java/cn/rwserver/api/PlayerView.java:4-80` | `PlayerView` 是只读引擎快照；`index/name/team/color/pingMs/spectator/ai` 直接对应客户端战役室字段 | 以稳定引擎槽位为主键；不要按昵称识别。`connectionId/clientId` 只能做连接/设备记录，不能当认证（同文件:43-60）。 |
| 房间规则：初始资金、迷雾、全图、AI 难度、初始单位、收入、禁核、共享控制 | `game-headless/src/main/java/cn/rwserver/game/RoomSettings.java:57-95` | 规则 owner 区分 ROOM/NETWORK；`set()` 写官方字段后 `RoomBroadcast.publish()`（同文件:126-164） | 规则键已稳定化：`starting_credits,fog,revealed_map,ai_difficulty,starting_units,income_multiplier,no_nukes,shared_control` 等。静态全局注册不要搬到 TServer；应放进会话/引擎实例端口。 |
| 规则值校验/语义 | `RoomSettings.java:184-208,317-346`；`game-headless/src/main/java/cn/rwserver/game/commands/RoomRuleQuickCommands.java:8-61` | `-qc credits/income/fog/ai/startingunits/nukes/sharedcontrol` 别名映射，再调用 `HostRoomCommands.setRoomRule()`；禁核命令故意把用户值取反写成 `no_nukes` | 初始资金是官方 0..8 档位，不是任意现金（RoomRuleQuickCommands:64-90）；截图 Game Options 的 UI 值需映射后验收。 |
| 选图/地图类型/路径 | `RoomSettings.java:210-239,247-267`；`OfficialGameHost.java:1784-1793` | map selector 写 ROOM 的 map path/type 与 NETWORK map path；随后 `RoomBroadcast.publish()` 发 SERVER_INFO(106)+TEAM_LIST(115)。启动还要求 `OfficialGameHost` 运行时把网络 map path 序列化到 `ae()`（Server `OfficialGameHost.java:1520` 附近、TServer 当前 `Official115Engine.kt:176-200`） | 验收要同时看类型、预览/名单刷新、实际 Start；只改 UI filename 不够。 |
| 双广播与重连补发 | `game-headless/src/main/java/cn/rwserver/game/internal/RoomBroadcast.java:7-69` | `publish()` 调官方 `L()` 后 `Q()`；名单单改用 `publishRoster()`；重连用 `publishToConnection()` 发 106+115 | 这是最应复用的传播模型；不要每个字段单独发包，规则批量写应用一次 publish（RoomSettings:151-160）。 |
| Start | `HostRoomCommands.java:8-12`；`QuickCommandHandler.java:197-207`；`ProtocolHostBridge.java:59-89` | 客户端 Start/`-qc start` 进入协议房主队列；`ProtocolHostRegistry.requestProtocolHostStart()`，会话线程消费后调用官方 start | Start 是房主权限，不是聊天文本自称。TServer 已有类似契约，但需适配器实际实现。 |
| +New AI | `VanillaCommands.java:179-187`；`OfficialGameHost.java:1717-1735` | 官方 `addAIToGame`，成功后官方名单广播；Server 另发 `SERVER:` 系统消息描述新槽位（`OfficialGameHost.java:1722-1729`） | SERVER 特殊字体/前缀消息可作为可选插件体验；底座只需系统聊天/广播能力。截图未验证 AI 难度是否随新增 AI 立即改变，需单独测。 |
| 踢人 | `VanillaCommands.java:114-121`；`OfficialGameHost.java:624-632`；`RoomCommandExecutor.java:39-45` | 槽位→官方 player 对象→官方 `kickPlayer(network, player)`；由官方协议处理客户端断开 | 以槽位/连接为目标，保留 reason 仅用于日志；不要昵称匹配。TServer `RoomControl.disconnect` 不是已证明的 vanilla kick 等价物。 |
| 房主调整他人位置/队伍 | `RoomCommandExecutor.java:48-62`；`OfficialGameHost.java:634-655,657-663`；`VanillaCommands.java:123-139` | `applyPlayerSlot` 移槽，或写 `PLAYER_LOBBY_TEAM`；随后 `publishRoster()`。`-qc move/team` 由 `QuickCommandHandler.java:219-258` 路由 | 仅战役室可移动/换队；Server 对固定盟友队伍、旁观目标还有额外检查（`OfficialGameHost.java:1394-1433`）。 |
| 玩家自身换位置/换队 | `QuickCommandHandler.java:280-317`；`PlayerChatBridge.java:123-155` | `self_team/self_move` 从当前连接/官方 player 槽位取自身位置；战役室走 `HostSlotCommands`，对局中走 `changePlayerTeamInGame` | 必须从已认证连接推导 actor；不要从用户输入昵称/位置认领身份。对局中换队是不同路径，需 roster/resync。 |
| 对局中换队/共享控制相关同步 | `CommandBridge.java:47-90`；`OfficialGameHost.java:730-810`；`RoomCommandExecutor.java:70-87` | 游戏线程队列执行，必要时 `InGameRosterMutation`、team-list/quick-resync，再发送 ack | 不要把战役室直接写字段的廉价路径扩展到对局；TServer 当前 contract 没有对应能力。 |
| 聊天底座 | `CommandBridge.java:13-24`；`VanillaCommands.java:71-103`；`PlayerChatBridge.java:34-79` | `sendSystemMessage` 广播；单播使用官方 chat.reply 路径；插件聊天命令先插件桥再官方命令 | SERVER 特殊字体消息是可选表现；底座只需可靠系统聊天。 |

## `-qc`/入口与传播链

`PlayerChatBridge.tryHandleIngressQuickCommand()`（`game-headless/src/main/java/cn/rwserver/game/protocol/PlayerChatBridge.java:123-131`）→`QuickCommandHandler.tryHandleIngress()`→`ProtocolHostBridge` 校验连接/玩家房主→`ProtocolHostRegistry.hostRoomCommands()`→`RoomCommandExecutor`→`OfficialGameHost`→游戏线程→官方反射字段/方法→`RoomBroadcast` 或官方协议广播。

`QuickCommandHandler` 的房主判定优先比较连接/玩家对象；只有 legacy relay 的 `connection == null` 才按昵称回退（`QuickCommandHandler.java:173-192,355-369`）。昵称回退会把同名玩家当房主，不能搬成主路径。

同一 `.command` 可能从聊天 hook 与 lockstep 队列重复到达；Server 用 `PlayerChatBridge` 静态 `lastDotCommandKey/lastDotCommandAt`、1.5 秒去重（`PlayerChatBridge.java:15-16,45-46,81-121`）。这是历史兼容补丁，不应复制为 TServer 的跨房间静态状态；去重应挂在会话/连接/代次。

`ProtocolHostRegistry` 是全局静态 AtomicReference/volatile 注册表（`game-headless/src/main/java/cn/rwserver/game/protocol/ProtocolHostRegistry.java:10-24,37-87,135-149`），还持有全局 network、commands、chat observer。它适合 Server 单引擎字节码 hook，但不要在 TServer 多房间底座照搬；应以 `GamePorts`/会话实例传递能力，避免房间互串和旧引用泄漏。

## TServer 当前状态（截至当前工作树）

| 能力 | 现状证据 | 验收结论 |
|---|---|---|
| 生命周期、房主选举、Start 授权 | `server-runtime/src/main/kotlin/tserver/runtime/GameSession.kt:38-69`、`RoomHostPolicy.kt:6-18` | 已有契约化的代次、连接、remoteHuman 校验；这是可复用底座。 |
| 聊天 | `game-contract/src/main/kotlin/tserver/game/RoomControl.kt:30-32`；`GameSession.kt:110-115`；`game-headless/src/main/kotlin/tserver/headless/official115/Official115Adapter.kt:270-275` | 有接口传播，但 Official115Adapter 当前 `sendChat` 为 `unavailable()`（该文件约 270 行）；不能宣称已接通官方聊天。 |
| 玩家自身/房主换队 | `RoomControl.kt:34-35`；`GameSession.kt:125-134`；`Official115Adapter.kt:约319` | 有 `assignLobbyTeam` 接口及代次/大厅门禁；Official115Adapter 当前实现 `unavailable()`，不能宣称已接通官方队伍广播。 |
| 房主调整位置、颜色、踢人、AI | TServer `RoomControl.kt` 仅有 disconnect/team；`Official115Engine.kt:14-23` 仅 controller/start/connections，未提供 kick/move/addAI/room-rule/map 端口 | 当前未发现可验收实现。截图房主 UI 显示不等于这些设置已接通。 |
| Game Options 规则/选图 | TServer `Official115Engine.kt:80-91,176-200` 只读/设置启动 map path 的少量官方字段；无 RoomSettings 规则表和 publish 双广播端口 | 当前未发现初始单位、迷雾、资金、收入、禁核、共享控制、AI 难度等已接通。 |
| 名单快照/ping/队伍 | `Official115Adapter.kt:159-174` 只有内部 `Official115Connection(slot,connected,remoteHuman)`；`MatchSnapshot`/Player 公开模型需另查 | 不能把 UI 显示或 controller snapshot 当成完整名字/队伍/ping 验收通过。 |
| 全局注册/多入口去重 | TServer adapter 自持 `identities/startRequests/controller/generation`（`Official115Adapter.kt:49-74`），未见 Server 的 `ProtocolHostRegistry` | 当前方向更适合每会话状态；保留此边界。 |

## 验收最小闭环

1. 房主打开战役室：名单能读出槽位、名字、队伍、ping、AI/旁观；远程真人房主权限来自连接/代次，不能由昵称声明。
2. Game Options 每项写入官方状态后，所有客户端收到一次 SERVER_INFO+TEAM_LIST；重连客户端能补发；应用/取消语义需明确，取消不落字段。
3. Start、+New AI、踢人、房主调他人位置/队伍、玩家自换位置/队伍分别走对应官方路径；每个操作在非大厅/空槽/旁观/过期代次时拒绝。
4. 聊天只验收系统广播能力；SERVER 特殊字体与内容触发归插件，不作为底座必需项。

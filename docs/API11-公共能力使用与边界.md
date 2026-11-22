# API11 公共大厅能力、结果查询与安全生成

> **当前约定更新（2026-11-03）**：API12 只支持当前开发基线，旧 API6–11 的二进制兼容承诺不再适用。能力/架构设计仍保留，历史版本和验收属于当时记录。见[早期开发 API 演进约定](早期开发API演进约定.md)。


日期：2026-11-03。本页描述本轮源码契约；验证状态和发行边界以[公共能力重构与验收](2026-11-03-公共能力补足重构与验收.md)为准。升级 API 不等于已经更新线上服务。本页能力最初于 API11 引入；当前宿主 CURRENT=12、MINIMUM=CURRENT，不保留旧 API 二进制兼容。使用下列类型的插件应从当前 SDK 重编译并声明 api-version=12。

## 1. 一条观察/执行链，不再为插件增加 loop 分支

宿主发布本轮只读事实 → 插件提交意图 → 协调器按写域授权、身份与 revision 预检 → 所选写前策略合取 → 官方游戏线程最终复核 → 宿主回读并保存逐项结果。业务规则、队伍算法、地图池状态机、插件数据仍由插件实现；宿主只维护共用能力和一致性约束。

这是领域能力/策略接口，不是可任意改官方对象的反射接口。不同后端可以只支持子集；先读取实际 supportedOperations，不因 DTO 或 enum 存在就调用。注册策略不等于被选择，supports 不等于授权，ACCEPTED/Recorded 不等于执行成功。

## 2. 最小授权与配置

假设插件 ID 为 team-rules，描述符只声明它确实实现的能力与提供者：

tserver-plugin.properties：

```properties
id=team-rules
name=Team rules
version=1.0.0
main=example.TeamRulesPlugin
api-version=11
lifecycle=room
host-capabilities.required=core.room.automation,core.room.policies
room.policy.providers.lobby_action_gates=team-rules:rules
```

房间 server.properties（按需选域；这里只开放队伍域）：

```properties
room.spec.writers.teams=team-rules
room.spec.policies.lobby_action_gates=team-rules:rules
room.spec.grants.team-rules.policy_domains=lobby_action_gates
```

tserver-plugin.properties 中的 lifecycle 使用小写 room 或 application。房间配置在实际 worker 的 config/server.properties；修改文件/JAR 后重启相应进程，room restart 仍复用已冻结的配置，不是配置热加载。

### 各写域必须单独选 owner

| 字段 | 授权动作 | 缺省 |
| --- | --- | --- |
| room.spec.writers.teams | 换队、换位、锁队、fixedTeams、显式交换 | none |
| room.spec.writers.settings | 地图、普通规则、allowSpectators | none |
| room.spec.writers.members | 添加/移除 AI | none |
| room.spec.writers.moderation | 定向踢真人 | none |

混合计划需要拥有涉及的全部写域；不同插件不能靠注册先后来抢相同域。能力不满足、owner 未启用或所选策略未真实注册，开准入前就拒绝，而不是接收玩家后才发现失败。不要为了让一个普通队伍插件运行而把 members/moderation 顺带开放。

新 lobby gate 域**不继承旧策略域的默认授权**。只声明或注册不会生效；明确 grant + selection 后才生效。PROTOCOL 等没有实际原生写前拦截的后端不能选择它。

## 3. 大厅快照与计划

在 roomAutomation.subscribe 的本轮回调里调用 lobbyAutomation.snapshot(snapshot)。快照含：

- 当前 scope、revision 和采样 tick；未知 tick 不补 0。
- 含 AI 的名册，成员引用是 id + joinSequence + slot，不是名字或单独槽位。
- 已采到的当前设置、fixedTeams、allowSpectators 和容量；null 表示未知。
- 真实同代次地图目录、关闭的地图来源；startingUnits 可选目录没有完整证明时为 null。
- 该后端实际支持的操作集合。

用 LobbyPlan(state.revision, changes) 提交，最多 32 项，operationKey 在当前插件租约/scope 内幂等。保存宿主返回的 LobbyOperationId 后调用 operation(id)，不要把读取查询当作重试。相同 key 和完整请求返回原 ID；换内容冲突；键/历史达到上限拒绝新请求，不淘汰旧 UNKNOWN 后重新执行。

计划是**全体预检 + 顺序执行 + 逐项回读**，不是事务。宿主预算耗尽时，尚未开始的 API11 计划项保持 PENDING，在后续观察轮重新校验 scope/租约/订阅和完整预期事实后继续；等待期间禁止开局，取消只影响未执行项。已经确认的前项不会因为后项拒绝而回滚；读取每个 change.status/code/affectedMembers，而不是只看顶层状态。

| 结果 | 应如何处理 |
| --- | --- |
| PENDING / RUNNING | 尚未完成；继续查询，不重复生成新 key |
| CONFIRMED | 服务端当前权威事实符合预期；不等于客户端效果 ACK |
| REJECTED / CANCELLED | 查看每项；取消仅阻止未执行项 |
| PARTIAL | 有已确认效果和明确未执行后项；业务基于新快照决定新意图，不重发原计划 |
| UNKNOWN | 可能有副作用；同 scope 写入/开局隔离，不能凭“报错”退款或自动重发 |

AddAi 的确认项返回实际新增成员 ref；同一计划不提供“未来 AI 的占位引用”，取得真实 ref 后再编排。Move 只移动到空位，不隐式交换；SwapPlayers 是普通成员的显式交换，fixedTeams 开启时不支持。观战请求 slot=null、team=null；不支持以临时观战搬运冒充原子全房交易。当前不通过计划踢 controller，需要先由房主策略处理控制者转交。

选图必须取当前目录的 SKIRMISH/CUSTOM，且独立于其他设置提交；SAVED_GAME 只是历史枚举，不代表可恢复存档。fixedTeams=true 时显式 team 与槽位奇偶不相容会在写前拒绝，避免官方覆盖后被误判 UNKNOWN。

## 4. 原生写前策略

PluginPolicies.registerLobbyActionGate(name, policy) 接收宿主绑定的 PLAYER / TRUSTED_HOST / PLUGIN 来源、实际 actor、typed intent、完整名册与设置。插件不能自己声明“这是管理员操作”来绕过 gate。Allow 也不能绕过阶段、容量、固定盟队、权限和身份有效性。

同域选中的多个 gate 按稳定顺序合取；任一 Deny、异常、失效或超出协作式时间预算都会失败关闭。回调只读，在宿主线程，不在网络/游戏成员锁内执行。策略应只读快照、快速返回；不能阻塞 IO、在 gate 里发起写入或以重入方式取消安全检查。100ms 是协作式预算，不是 JVM 沙箱，也不能抢占死循环。

## 5. 同 session 有限比赛结果查询

PluginEvents.matchHistory(afterSequence=0, limit=32, expectedSession=null) 返回最多 64 条内存历史中的一个有界页。首次拿到 page.session；后续传 nextAfterSequence 和相同 session。晚订阅者可查已经确认的结果，但 RoomEvent 订阅本身不回放。

- page 提供 oldest/newest/droppedThroughSequence、cursorGap、hasMore；不能静默把被淘汰的缺口当成无比赛。
- 结果来源和 sampledTick 明确；match 只关联真实开局 origin，不用另一 UUID 假装同一比赛。
- CORRELATED 只说明真实比赛身份 + READY 名册及结果参赛者关联等证据齐备。PARTIAL 会列出缺口，不凑完整数据。
- 不是最终单位帧、不是比赛录像、不是持久结算日志；重启或新 session 不能沿用旧 cursor。

## 6. 可关联的安全 spawn

先读取 supportsTrackedSpawns，再从实际当前单位事实取得 GameplayContext，从可信开局名册取得 participantId/slot；调用 spawnTracked(operationKey, TrackedUnitSpawnRequest)。后端最终同时检查 context、参赛者和当前槽位对象，防止换代、resync 或同槽换人继承旧权限。普通和跟踪生成都只接受当前官方同步列表中的自定义类型，并检查玩家终局状态。

服主可在 `config/server.properties` 设置刷兵类型过滤，重启后生效：

| 配置 | 生效规则 |
| --- | --- |
| 两个键都省略 | 允许当前启用的自定义类型 |
| `gameplay.spawn_whitelist_enabled=true` | 只允许 `gameplay.spawn_units` 列出的精确 typeKey，省略或留空名单均拒绝全部 |
| `gameplay.spawn_whitelist_enabled=false` | 关闭类型过滤，即使保留了旧名单也按关闭处理 |
| 只设置 `gameplay.spawn_units` | 沿用旧配置的限制，逗号分隔的非空名单只允许列出类型，显式空名单拒绝全部 |

开关接受小写 `true` 和 `false`。开启过滤时会校验名单，非空名单要求启用 Mod。显式关闭时忽略保留的名单。

返回 TrackedSpawnSubmission.Recorded 表示已登记，必须继续检查 operation.outcome：

- Queued：仅进入锁步队列，targetTick 不是生效 tick。
- Rejected：明确没有入队；原 key 仍保留，不自动重试。
- Unknown：可能已经提交；异常、无效回执不能推断为没有效果。

spawnOperation(id) 不触发写入；同 key 完整请求相同返回原结果，不同请求 KEY_CONFLICT。每租约最多 512 条，不因为比赛换代清掉旧去重证据；需更长寿命/跨重启对账时先设计业务持久日志。

旧 spawnUnit 和 action 入口保留兼容。whenAvailable/“场上出现同类型单位”仍不能证明某一次提交创建了该单位，更不能自动成为 DB 与游戏的原子结算依据。

## 7. 本轮仍不提供

统一业务配置 schema/热重载、可信账号凭证与认证链、跨 worker 通用管理事务、任意局内字段 set/联盟转属、客户端新 HUD/准备协议、效果/客户端 ACK、可恢复存档/热换 Mod、最终单位冻结帧、持久比赛结果日志、DB 与锁步动作原子提交。raw storage.import 的生产授权仍默认关闭，不因 DB FIFO 修复就开放全库。

这些不是为每个新插件加 loop 分支就能解决的问题：可复用的窄能力先验证底层和生命周期，再扩接口；已经能表达的业务规则只更新插件。

## 8. 无核心依赖的验证入口

仓库保留独立消费者源码 `scripts/probes/PublicLobbyProbe.java`，仅依赖分发 SDK 编译。维护者构建 SDK/installDist 后可执行 `python -X utf8 scripts/test-public-capabilities.py --engine-dir <官方1.15目录>`，自动创建隔离目录和端口，不使用线上配置或凭据。它验证真实目录/容量、AI、规则、交换、gate 拒绝、原ID多项计划、两 AI 的完整开局名单、历史查询接线和 whitelist/participant 受控的生成票据；不替代 PC/Android 真人操作、断网压力或效果 ACK 验收。

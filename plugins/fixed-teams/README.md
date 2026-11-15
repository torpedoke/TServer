# Fixed Teams（API14）

内置事件驱动编队插件。默认不自动改队；无需为混战/自定义编队增加核心 loop 分支。

- `setteams 2t / 3t / ffa / spectators / 2v2v2v2`：一次性分队。
- `teammode ffa / 2t / 3t / 2v2v2v2`：会话内持续规则；新人补位，离开不全员重排。
- `teammode off`：停止规则，保留现有队伍和锁。
- `fixedteams` / `teamstatus`：查看确认状态与具体问题。

真人聊天按部署使用命令前缀（默认 .）；写操作仅房主/控制台、仅大厅。**不是原版代理房主 Set Teams 按钮的远程协议实现**：原版按钮只在实际主机调用本机引擎。本插件保留参战出生位，只随机队伍；不复刻原版随机搬槽。

## 必要授权

~~~properties
room.spec.writers.teams=tserver-fixed-teams
room.spec.policies.start_gates=tserver-fixed-teams:fixed-teams
~~~

未选 writer 的改队请求明确拒绝。未选 start gate 不承诺严格人数开局门禁。保留原有其他 gate，不能覆盖其列表。团队写者只能选一个。

插件数据目录 fixed-teams.properties：

~~~properties
enabled=true
mode=2v2v2v2
includeAi=true
lockTeams=true
~~~

默认 enabled=false；mode 留空可继续使用 slot.0=0 等 0-based 映射；mode 与 slot.* 互斥。GROUPS 严格人数、观战不计、默认 AI 计入；includeAi=false 时必须先移除或转观战已有 AI。旧槽位映射仍只是对应关系，不保证指定槽位满员。

房间必须提供完整权威名册/设置。原生 fixedTeams=true 会先通过同一队伍 writer 的计划关闭；自定义锁用 teamsLocked。多余参战者只在允许且支持观战时转观战，不会踢人；现有观战不会自动上场。

subscribeChanges 仅在事实/回执变化或显式请求时调用业务；宿主集中采样和游戏循环仍存在。ACCEPTED 仅为队列受理，随后查询 LobbyPlan 结果并用权威事实确认。UNKNOWN/回执缺口不自动重试，也不能靠停启插件清除宿主不确定性保护。计划有界非事务，不宣称所有客户端已收到显示。

命令模式只在会话保存，跨进程持久化用配置。server.properties 要按部署边界重建 worker/重启；插件配置在 onEnable 重读。

## 固定槽位 AI：每个新房间只初始化一次

`bootstrapAiSlot` 可选，留空（默认）不生成 AI。只有 `enabled=true` 且使用 `slot.*` 槽位模式才执行；它必须是 **0-based 非负整数**，并有对应的 `slot.<槽位>` 队伍映射。与 `mode` 互斥。

例如 13 个普通槽位，玩家界面 2 号固定为 AI、其余六对配队：

~~~properties
enabled=true
mode=
lockTeams=true
bootstrapAiSlot=1
slot.0=0
slot.7=0
slot.1=1
slot.2=2
slot.8=2
slot.3=3
slot.9=3
slot.4=4
slot.10=4
slot.5=5
slot.11=5
slot.6=6
slot.12=6
~~~

宿主的真实普通槽位容量至少须为 13，地图也须实际具有所需出生位。本插件不修改容量、地图或 Mod。

**部署必须同时选择两个 writers 和两个不同领域的门禁**（保留既有其他 provider，不覆盖其列表）：

~~~properties
room.spec.writers.teams=tserver-fixed-teams
room.spec.writers.members=tserver-fixed-teams
room.spec.policies.start_gates=tserver-fixed-teams:fixed-teams
room.spec.policies.connection_admission=tserver-fixed-teams:bootstrap-ai
# 如部署显式收紧了该插件的领域授权，需要保留这两个领域：
room.spec.grants.tserver-fixed-teams.policy_domains=start_gates,connection_admission
~~~

- `bootstrap-ai` 是 **申请者级 connection_admission provider**，不是 `admission_gates`。初始化未完成时，拒绝 RESERVE / DIRECT / CLAIM / FINAL_REGISTER 连接申请；AI 的内部名额分配不经过这个路径。**不要用房间级 admission gate 来替代**：关闭全房 ledger 会使 `AddAi` 也被拒绝，产生初始化死锁。
- `fixed-teams` 开局 gate 在初始化未完成、结果未知或目标槽位不是参战 AI 时拒绝开局。完成后仍检查 AI 槽位及既有编队规则，但不主动补 AI。
- 初始化 COMPLETE 后，申请者级 provider 不再附加大厅阶段限制；跨代次、局中原玩家重连仍交给宿主的 `joinInMatch`、生命周期及其他既有准入规则决定。
- 推荐片段 `tserver-fixed-teams:bootstrap-ai` 声明上述两种 gate。导入推荐并不授予 writer 或领域权限；必须核对宿主最终解析后的选择与授权。
- 注册不等于选中。API14 没有向房间插件提供 policy selection 查询；能力/注册授权缺失会明确 `BLOCKED`，writer 缺失在同一计划 preflight 明确拒绝，但**仅安装/注册 provider 不能证明门禁已被选中**。部署验收须核对 `CONNECTION_ADMISSION` 和 `START_GATE` provider 均为 selected/authorized/active。没有 deferred-registration 支持的宿主不能启用本初始化能力。
- 不提升插件整体 `host-capabilities.required`：未配置 AI 初始化的原有编队模式仍可使用。启用初始化却缺少策略或连接申请接口时，不添加 AI，并在 `fixedteams` 输出具体授权原因。

### 初始化确认链

1. `onEnable` 只读配置和注册，不添加 AI；每个新 host 的首次权威大厅观察先核对目标。目标槽位已有参战 AI 则直接接受、不生成；目标真人、未知或非参战 AI 则 `BLOCKED`，不覆盖、不踢人、不交换。
2. 目标为空时只请求**一次** `requestObservation()`，让本轮 Main/Worker 完成初始 ledger 准入发布；下一合法观察才提交计划。没有 sleep、每 tick 回调或定时补偿循环。
3. 一个 LobbyPlan 先提交保持当前 `teamsLocked` 的无变化 patch，再提交 `AddAi`。这让 teams/members 两域在同一次 preflight 都被验证，避免只有 AddAi 权限却无法 Move 的半配置。
4. `Accepted` 只是入队。必须取得 `CONFIRMED`、完整步骤回执及 AddAi 的唯一 `affectedMembers`，再用 **id + joinSequence + slot** 对当前权威名册做精确匹配，且确认仍为参战 AI。不能按昵称、槽位或“新增最后一个成员”猜测目标。
5. 若默认生成在 0 号等其他槽位，使用单独的 `Move` 计划移至目标；目标后来被占用、化身变化、Move 回执缺失都停止，不隐式交换或回收真人。随后复用原有 slot 映射和锁队计划；槽位、队伍和锁都真实回读后才 `COMPLETE`，才放行连接申请。

**只初始化目标槽位，不删除或挪用其他 AI。** 例如 slot.0 已有 AI、slot.1 为空时，会保留 slot.0 的原 AI，再新增一个 AI 到 slot.1；不是要求全房只能有一个 AI。其他 AI 仍参与既有 slot.* 队伍映射，但不会被本初始化移动到目标槽位。

**这不是持续补 AI。** 初始化按 `host sessionId + instanceId` 消费，而非 match generation/phase；完成后 AI 被移除、离开或跨局都不再添加。新 host 重建才允许重新初始化。初次被真人占位而失败，即使真人后来离开，也不在本房间重新执行。

`PENDING/RUNNING` 只查原操作，不再提交 AddAi；UNKNOWN、回执缺口/查询失败、作用域过期和确定拒绝都不盲重试。队伍编排中未知也保持保护。出现问题请用状态/管理员命令核验，必要时**显式重建房间**；没有 retry/bootstrap-reset 命令。初始化未确认前也不能用 `teammode off` 等指令绕过保护。

一次性记录保存在插件实例、按 host 分隔并有界保留（不淘汰旧 host 以获得重试权限）；同实例停启不清除。API 的回执/记录不承诺跨进程或类加载器替换持久化。不要以热卸载/重新加载插件代替新房间重建，尤其是在结果 UNKNOWN 后。

### 诊断与验收

`fixedteams` / `teamstatus` 输出稳定字段：

- `AI初始化=DISABLED|WAITING|ADD_PENDING|MOVE_PENDING|VERIFYING|COMPLETE|BLOCKED|UNKNOWN`
- `bootstrapAiSlot=1`
- `AI初始化原因=<代码及中文解释>`；常见代码包括 `TARGET_HUMAN`、`STALE_AI`、`TARGET_OCCUPIED_AFTER_ADD`、`NOT_ALLOWED`、`RECEIPT_UNAVAILABLE`、`RECEIPT_GAP`、`SCOPE_EXPIRED`。
- 完成后 AI 缺失保留 `COMPLETE`（代表初始化已消费），另报 `BOOTSTRAP_AI_MISSING`，开局 gate 拒绝但绝不复活 AI。

新增单测覆盖单次让步、最小空槽生成→精确移动→编队锁确认、目标已有 AI、非目标 AI 保留且仅新增目标 AI、真人/未知占位、申请者各阶段门禁、目标竞态、陈旧化身、稳定通知/进退/跨局不再添加、新 host、UNKNOWN/回执缺失、双 writer 及 gate 授权失败、局中重连放行。原有编队测试保留。真实集成必须带 `LedgerRegistrationAdmission` 且首次 ledger 为 accepting=false、step 尾才发布，以同时发现全房 gate 自锁和首观察抢跑；另测真实客户端准入与 Mod 同步。单测不等于真实客户端已验证。

完整设计、协议证据和验证边界见 [编队模式与事件驱动](../../docs/2026-11-04-编队模式与事件驱动.md)。

固定分队开局门禁拒绝时会向房间控制者提交具体原因并写日志，包括 AI 初始化、编队操作、锁队和槽位映射。提示不改变原有门禁判定；底层通用拒绝码仍由宿主返回。

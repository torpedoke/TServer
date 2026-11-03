# Fixed Teams

按真实大厅槽位固定队伍。当前插件使用 API 10（含执行回执），通过
`context.roomAutomation.lobbyAutomation` 提交写入请求，不自行创建线程，也不直接操作引擎。

## 配置

首次启用时生成 `<插件数据目录>/fixed-teams.properties`。文件使用 UTF-8：

```properties
enabled=true
lockTeams=true
slot.0=0
slot.1=0
slot.2=1
slot.3=1
```

- `enabled`：关闭时插件不写入任何队伍或锁。
- `lockTeams`：分配完成后通过公开设置入口写入 `teamsLocked=true`。
- `slot.<槽位>=<队伍>`：槽位和队伍均为非负整数，队伍范围为 `0..99`。未列出的槽位
  保留官方自动队伍；配置槽位没有在线玩家时不伪造对应写入，也不宣称已锁定。

配置在插件启用时读取，修改后需重建房间。非法键值会使插件在注册命令和观察者前失败。

## 固定队伍与开局检查

插件在每次现有 `RoomAutomationListener.observe` 回调内读取同一轮真实名册：

1. 仅对当前在线、槽位匹配的配置玩家调用 `setTeam(snapshot, ..., expectedSlot)`。
2. 全部队伍请求被受理后调用 `updateSettings(snapshot, teamsLocked = true)`；这把锁走
   `LobbySettingsPatch.teamsLocked` 和内部 `LobbyAction.UpdateSettings` 路径。
3. 只有后续观察到的名册与配置一致且真实锁状态符合要求后才标记该代次已应用。
4. 插件注册 `tserver-fixed-teams:fixed-teams` StartGate，开局前检查最新后端名册中
   配置槽位的队伍是否一致。

每轮改回队伍不能替代入口锁。真正阻止玩家自行改队依赖官方适配器执行
`LobbySettingsPatch.teamsLocked`；若该字段或官方执行路径不可用，写入会失败关闭，
不会把“自动纠正成功”报告为锁定成功。

## RoomSpec

StartGate 只有被 RoomSpec 显式选择后才会参与开局门槛。插件描述符已经声明
provider 与本地推荐，但推荐仍需显式导入或直接用下面的配置选择：

```properties
room.spec.writers.teams=tserver-fixed-teams
room.spec.policies.start_gates=tserver-fixed-teams:fixed-teams
```

若使用推荐导入，固定引用插件版本与摘要：

```properties
room.spec.recommendations.import=tserver-fixed-teams:fixed-teams@0.1.0#<插件JAR摘要>
```

没有选择 StartGate 时，队伍写入和 `teamsLocked` 仍会执行，但其他玩家触发开局时不会
经过本插件的名册一致性 gate。该限制必须在部署配置中显式处理。

## API10调度与执行结果

ACCEPTED只证明进入本轮队列，所有自动化观察完成后才执行。插件通过下次观察的真实名册/锁状态确认已应用，并消费drainExecutions回执。UNKNOWN或回执丢失时停止当前scope自动重试，管理员核验后重建房间；不能靠停用再启用清除宿主保护。

writers.teams同时覆盖改队、换位、队伍锁，未配置时拒绝插件写入。StartGate推荐导入不会自动授权writer，仍需显式补上该配置。writer选择来自server.properties：部署OFFICIAL须重建worker JVM重读房间文件；单进程Main须重启宿主进程，单纯room restart不重读。这里与本插件自身配置在onEnable重读是两种边界。旧宿主不认识新回执，不能只降描述符后继续使用此版插件。

## 验证范围

单元测试覆盖配置解析、真实槽位映射、顺序写入、锁失败后的“未应用”状态、缺席槽位、
禁用模式和 StartGate 名册不一致拒绝。端到端入口锁需要官方适配器实际执行
`teamsLocked`，并由主代理统一编译与集成验证。

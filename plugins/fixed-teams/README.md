# Fixed Teams（API13）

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

完整设计、协议证据和验证边界见 [编队模式与事件驱动](../../docs/2026-11-04-编队模式与事件驱动.md)。

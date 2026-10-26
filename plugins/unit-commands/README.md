# Unit Commands

默认分发的单位读写插件，只依赖 `server-api`。它演示并验证 `PluginContext.gameplay` 的查询、Memory/标签读取和无参数 Mod action 提交，不含官方引擎对象或特权路径。

## 命令

均在 `IN_MATCH` 阶段可用，使用独立 `DEBUG` 权限。控制台可用；房主默认无权限，受控调试房间显式开启后仅当前在线真人房主可用。详见[调试权限策略](../../docs/调试权限策略.md)。

| 命令 | 作用 |
| --- | --- |
| `units [页码]` | 按 long 单位 ID 排序列出最多 16384 个单位，每页 5 个 |
| `unit show <单位编号>` | 查看类型、归属、HP、坐标、实例/声明标签、Memory 和可用 action |
| `unit action <单位编号> <动作ID>` | 提交宿主白名单内的无参数 Mod action |

动作 ID 必须来自 `unit show` 的「动作」行，例如 `clab0001`。插件会先重新采样并确认该 ID 仍在当前单位可用列表中，再生成 operationId 提交。

## 配置

控制台读取无需额外配置；需要在客户端以房主身份调试时，在安装根 `config/server.properties` 显式开启。写入另外要求启用 Mod 并登记动作：

```properties
debug.allow_room_controller=true
mods.enabled=tserver-l4-probe
gameplay.unit_actions=tserverProbe/clab0001,tserverProbe/cburst0001
```

配置在 worker 重启后生效。客户端和服务端必须加载相同内容的 Mod。白名单是宿主的授权，不是插件可以自报的能力。

所有查询遵守[资源预算](../../docs/单位查询资源预算.md)，超预算整体拒绝；`unit show` 和 `unit action` 按单位 ID 查询，仅采样目标的扩展字段。第三方插件可用 `UnitQuery(unitId = id, memory = true, memoryKeys = setOf("seq"))` 进一步投影所需 Memory。`units` 的页码只对一份完整快照分页，不绕过扫描或结果上限。

## 结果边界

`unit action` 返回「已提交」只表示进入官方锁步队列并给出目标 tick，不代表客户端已执行。结果不确定时返回「结果未知」并要求先核对 Memory/回执，不要盲重试。`operationId` 去重只在本次插件启用租约内有效，不承诺跨重启 exactly-once。

ref、gen、epoch 绑定当前对局；quick resync、返厅或新局后必须重新执行 `units` 和 `unit show`。

# 单位读取与 Mod action 插件 API

普通房间插件通过 `PluginContext.gameplay` 获取 `tserver.api.gameplay.PluginGameplay`，只依赖 `server-api`。第一版提供对局内同步查询和无参数 Mod action 提交。它不提供直接设置 HP、资金、坐标或 Memory 的方法。

发行包同时附带默认插件 `tserver-unit-commands.jar`，提供 `units [页码]`、`unit show <单位编号>` 和 `unit action <单位编号> <动作ID>`。三者使用独立 `DEBUG` 权限：控制台可用，房主默认无权限；受控调试房间可通过 `debug.allow_room_controller=true` 显式开放给当前房主，详见[调试权限策略](调试权限策略.md)。可在 `plugins.disabled` 中单独禁用 `tserver-unit-commands`。

管理面也会由房间循环每 5 秒发布一份只读单位快照。`GET /plugins/tserver-admin/api/v1/status` 的 `room.units` 包含总数、按槽位/类型汇总和采样时间；`GET /plugins/tserver-admin/api/v1/units` 返回当前缓存的完整基础单位列表。两者使用 `server.read` 权限，HTTP 工作线程只读不可变缓存，不会同步阻塞游戏线程。未开始采样或查询失败时，状态中的 `unitSampleFailure` 给出稳定失败名。

## 查询单位

在插件宿主线程（例如房间命令回调中）调用：

```kotlin
import tserver.api.gameplay.*

val result = context.gameplay.readUnits(UnitQuery(
    typeKey = "tserverProbe", // 省略则查询所有类型
    tags = true,
    memory = true,
    actions = true,
))
when (result) {
    is UnitQueryResult.Available -> {
        val snapshot = result.snapshot
        for (unit in snapshot.units) {
            context.logger.info("tick=${snapshot.tick} id=${unit.ref.id} hp=${unit.hp} type=${unit.typeKey}")
        }
    }
    is UnitQueryResult.Rejected -> context.logger.info("查询拒绝：${result.reason}")
}
```

基础字段包括单位引用、类型键、归属槽位、队伍、HP/最大HP、坐标及死亡标记。可按 ownerSlot、typeKey、unitId 过滤；默认排除死亡单位。标签、Memory、action ID 按需采样，Memory 可使用 `memoryKeys = setOf("seq")` 投影。默认最多2048个匹配单位，可显式设置1..16384；匹配数量超出limit会返回LIMIT_EXCEEDED，不返回被静默截断的统计结果。扫描量、扩展字段、字节和时间另有累计预算，超限返回BUDGET_EXCEEDED；插件/会话查询过密返回RATE_LIMITED，详见[单位查询资源预算](单位查询资源预算.md)。没有分页，因此一次统计应使用一份完整快照。

快照及内部集合均为脱离官方对象的不可变值。`ref.context` 携带会话、对局代次和simulation epoch；quick resync后即使long ID相同，也必须重新查询取得新引用。不要缓存引用跨返厅、新局或resync继续操作。

`memory == null` 表示未采样；空map表示采样后没有Memory。键在引擎中会被规范为小写。`map[key] == null` 表示没有该键；`UnitMemoryValue.Missing` 是scope中明确的缺值；Number(0)、Bool(false)、Text("")均为真实值，Text(null)保留有类型的空字符串引用，Unit(null)是有类型的空单位引用。暂不支持的类型返回Unsupported(type)，不伪装为零值。

标签分别表达实例当前标签与类型声明标签。原版类型未提供自定义标签时为null，不能用null推断它一定没有其他引擎分类。

## 配置并提交 action

宿主 `config/server.properties` 显式选择 Mod 和已验收的 typeKey/actionId：

```properties
mods.enabled=tserver-l4-probe
gameplay.unit_actions=tserverProbe/clab0001,tserverProbe/cburst0001,tserverProbe/cburst0002,tserverProbe/cburst0003
```

空白名单默认关闭写入。配置在新worker加载时生效；运行中的旧实验宿主不会热更新成新API。原版与RWJS必须加载相同内容的Mod。白名单是服务端管理员选择，插件不能用自报的“客户端已验证”或能力声明自行授权。普通插件是可信同JVM代码，插件侧提交视为Server来源；若通过玩家命令触发，插件必须为该命令选择合适的访问级别并校验业务权限。

真实ID取自查询的 `actionIds`，包含官方`c`前缀。该列表只列出白名单内、当前可用的动作。白名单本身不证明每一个新action均已通过双端测试；需要位置、目标点、资源参数或自定义业务operationId编码的动作不在第一版支持范围。

2026-10-26复审后，编码器还会检查实际CustomAction模式以及官方可见性/激活/锁/队列/冷却/资源检查，误填白名单的需坐标动作不再通过无参数接口入队。Memory中的坐标marker暂返回Unsupported("unit-marker")，不伪装成真实单位ID。后续已补独立调试授权和查询预算，验证范围见[第二核心复审](第二核心设计与实现复审-2026-10-26.md)。

```kotlin
val snapshot = (context.gameplay.readUnits(
    UnitQuery(typeKey = "tserverProbe", memory = true, actions = true)
) as? UnitQueryResult.Available)?.snapshot

val target = snapshot?.units?.singleOrNull()
if (target != null && "clab0001" in target.actionIds.orEmpty()) {
    val submitted = context.gameplay.submit(
        operationId = "probe-round1-step1",
        target = target.ref,
        actionId = "clab0001",
    )
    context.logger.info("提交结果：$submitted")
}
```

operationId由插件生成，为1..128字符的字母、数字及`._:-`（首字符必须字母或数字）。同一插件启用租约内只允许使用一次，4096条账本满后拒绝新操作，不淘汰旧键再让其重发。拒绝或Unknown后的ID也已占用。账本不跨插件重新启用或进程重启持久化；业务需自己保存和对账，不能声称exactly-once。这个ID属于宿主账本，不会自动作为参数编码进Mod Memory。

返回值区分：

- `Queued(context,targetTick)`：已进入官方锁步队列。不是业务效果回执，也不是客户端确认。
- `Rejected(reason)`：阶段、上下文、白名单、目标、可用性、线程或租约校验未通过。
- `Unknown(context)`：异常或等待超时导致可能已经入队；不得自动换ID重发。先读取实际状态与业务记录对账。

单位生成 `spawnUnit(ownerSlot, typeKey, x, y)` 同样区分 `Queued(targetTick)`、`Rejected(reason)` 和 `Unknown`。只有确定拒绝才可按“未受理”处理；入队调用、入队后回执读取或游戏线程等待异常都会保守返回 `Unknown`，禁止自动退款或重发。`Queued` 仍需重新采样确认效果，不是客户端执行回执。官方插件与宿主需一起构建更新，并在穷尽 `UnitSpawnSubmission` 的分支中处理 `Unknown`。

插件停用后旧服务拒绝调用，跨线程拒绝调用。长计算在其他线程完成后，应在后续宿主回调重新查询并提交，不能把官方对象或游戏线程任务暴露给插件。第一版没有异步调度、因果回执流或崩溃恢复服务。

引擎将最终上下文校验、目标解析、白名单校验、真实action解析与单次入队放在同一个游戏线程任务。通过官方命令传播共享状态；旧字符串`LockstepCommand`占位接口仍然不开放任意写入。

## 验证范围

本轮在原版和RWJS双端验收的是固定四动作探针路径。新生产读取/提交实现另有隔离真实引擎smoke：四动作各一次、四种ACK各一个、seq=4/op1..4各1、resync后数据保留、旧引用提交被STALE_CONTEXT拒绝；也检查白名单拒绝和查询超限。不能把此单机API smoke写作新插件API已再次完成真实双端验收。

后续调试权限与查询预算补齐后，全量测试638项、0失败/错误、3跳过，分发ZIP构建通过；日志`.testlab/query-budget-final-tests.log`。真实引擎投影及预算拒绝的单机验证另见[第二核心复审](第二核心设计与实现复审-2026-10-26.md)，新包位置见[最新交接](开发交接-2026-10-24.md)。

可复用测试知识与排错方法见[第二核心读写测试知识](知识库/第二核心读写测试知识.md)。测试结果应分别注明代码检查、自动回归、真实主机实验和双端客户端观察，不将这些证据合并为一个不分范围的“全部通过”。
本次自动回归、真实引擎插件链路和发行产物的具体范围见[验收记录](单位读写API验收记录-2026-10-26.md)。

# 单位读取与 Mod action 插件 API

普通房间插件通过 `PluginContext.gameplay` 获取 `tserver.api.gameplay.PluginGameplay`，只依赖 `server-api`。提供对局内同步查询、无参数 Mod action 提交，以及 API15 的只读行动准入规则查询和 API16 的玩家／指定单位资源读取。API18 增加 ResourceKeys.global/local 资源节名键构造与可选 UnitView.displayName；显示名只用于呈现，分组仍使用 typeKey。它不提供直接设置 HP、资金、坐标或 Memory 的方法。

发行包同时附带默认插件 `tserver-unit-commands.jar`，提供 `units [页码]`、`unit show <单位编号>` 和 `unit action <单位编号> <动作ID>`。三者使用独立 `DEBUG` 权限：控制台可用，房主默认无权限；受控调试房间可通过 `debug.allow_room_controller=true` 显式开放给当前房主，详见[调试权限策略](调试权限策略.md)。可在 `plugins.disabled` 中单独禁用 `tserver-unit-commands`。

管理面也会由房间循环每 5 秒发布一份只读单位快照。`GET /plugins/tserver-admin/api/v1/status` 的 `room.units` 包含总数、按槽位/类型汇总和采样时间；`GET /plugins/tserver-admin/api/v1/units` 返回当前缓存的完整基础单位列表。两者使用 `server.read` 权限，HTTP 工作线程只读不可变缓存，不会同步阻塞游戏线程。未开始采样或查询失败时，状态中的 `unitSampleFailure` 给出稳定失败名。

## 生命周期读取边界

**延时返厅的倒计时不是最终采样窗口。** 宿主生命周期执行器一旦受理结束请求，`readUnits`、单位计数和玩家/指定单位资源实时查询即可能返回 `NOT_READY`，即使仍显示对局中；返厅事件、旧 context 和 `includeDead` 都不能解锁旧局读取。已复制快照只保留历史事实，管理面缓存不是最终帧存档。需要最终证据时先采样并持久化，再提交结束；缺失保持未知，见[插件收尾流程](插件开发指南.md#收尾采样与延时返厅)及[生命周期说明](生命周期架构与结束流程.md#lifecycle-read-barrier)。

## 查询资源（API16）

通过 `readPlayerResources(PlayerResourceQuery)` 或 `readUnitResources(UnitResourceQuery)` 查询指定内部资源键，返回实际玩家／单位归属、采样 context/tick 和不可变资源 Map。玩家查询支持全局自定义资源及 credits；指定单位查询同时支持局部、所属玩家全局和内置资源，并标明实际 `PLAYER`/`UNIT` scope。未知／失败不补零，旧单位引用拒绝，复用查询限流；详细用法、资源键和限制见[玩家与指定单位资源查询 API](2026-11-10-玩家与指定单位资源查询API.md)。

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

<a id="direct-client-action-rules"></a>

## 客户端主动行动准入规则（API15，2026-11-09）

宿主在创建引擎前，将 `gameplay.unit_actions`（允许插件提交）和 `gameplay.server_only_actions`（拒绝客户端主动提交）编译为同一份不可变规则表。规则最多 4096 条，按单位类型与原生行动名称/ID 匹配；非法配置拒绝加载，Mod 加载后在监听前校验目标类型及行动是否存在/歧义，不从另一份 INI 推算 ID。hiddenAction 可以被定位和列为规则，但这不使其变为原版可执行的普通命令。

`server_only_actions` 缺省继承允许提交集合；显式空值用于客户端手动对照。两个维度独立，拦截不授予插件写权限。名称/自动 ID 按类型匹配，旧显式 `c...` ID 保留历史的全局客户端封锁，并在快照/命令中明确标记为 `LEGACY_GLOBAL_ID`。

只在原版 packet 20 客户端命令准入检查：普通行动、取消及 waypoint 的 `triggerAction`/`triggerActionWhenInRange` 行动载体统一解码。混合选择命中任一受保护单位时整条拒绝，不修改选择列表；无目标/无法解析/预算超限失败关闭。正常移动和原版无单位目标的地图标记仍走原版校验。**不追踪 alsoTriggerAction、AI、地图脚本或 Mod 自动触发，不检查效果是否等价。** 插件由玩家聊天命令转发提交时仍须独立鉴权，不能自报 Server 身份绕过业务权限。

```kotlin
val rules = context.gameplay.readActionRules()
if (rules is UnitActionRulesResult.Available) {
    val snapshot = rules.snapshot
    // context、revision、rules、deniedClientCommands、failedClientChecks 均为副本。
    // serverAllowed/clientDenied 是配置事实，不是动作当前可用性或业务 ACK。
}
```

查询在大厅/对局由既有宿主线程调用，遵守租约、上下文和查询预算；未装配后端返回 Unsupported，旧租约/错误线程/返厅等返回明确失败，不能把读取失败解释成空规则。插件没有规则写入、解除封锁或动态扩大授权接口。DEBUG 命令 `unit rules` 可读版本、最多 32 条规则及计数；完整表通过 API 查询。

规则在本引擎/worker 生命周期冻结，修改配置需重建 worker。规则与拦截注册不依附业务插件启停，插件停用不会解除客户端保护；新引擎重新绑定，新局/resync 单位引用按原约束失效。失去已发布表或拦截接点不匹配时禁止静默开放受保护行动。规则拒绝与解析失败分别累计，计数不覆盖原版其它拒绝、AI/Mod 效果或业务回执。已入官方锁步队列的指令不能通过修改本地规则撤回，Queued/Unknown 的原有语义不变。

本轮只做冻结表、统一解码、只读能力与诊断，不新增网络协议、任意标签/Memory 写入、热更新、插件写规则或新的房间/线程编排。

<a id="client-prediction-queue-limit"></a>

### 客户端预测队列与拒绝回执限制（2026-11-09）

**服务端准入拒绝不等于客户端预测已经回收。** 原版在发出 packet 20 前，经 Command.j() 调用单位 b(action, cancel)，将暂存项加入本地预测队列；服务器接受后广播 packet 10，各端的 Command.k() 才在实际效果前经单位 a(action) 回收匹配预测项。当前封锁整条丢弃提交，没有原版专用的拒绝回执。玩家点击可见但受封锁的普通 action，仍可能留下预测数量、资源预占或 UI 队列残影；这不表示服务器已接受建造或实际执行了效果。

不要把普通锁步取消当作通用修复：它在回收预测后还会删除最后一个同 ID 的真实队列项，可能撤掉插件合法提交的动作；只清服务端对象上的预测列表也不能清客户端副本。不因队列残影解除服务端保护，不全量清队列，不用全局 resync 代替每条拒绝反馈。

**本轮处理决策：只允许修改服务端，不修改客户端；暂时接受预测队列残留这一已知缺陷。** 当前尚无已验证、适用于任意受保护行动且不会误删合法队列的服务端通用清理方案，因此保留服务端准入封锁，不自动补发取消、不全量清队列、不引入新协议或客户端配套。此状态是接受限制，不是已经修复，也不是已经证明所有服务端方法都不可行。后续再与其它服务端／共有 Mod 方案一起评估，不把客户端改造列为当前实施路线。

原版 `canPlayerCancel:false` 会使自定义单位跳过真实取消分支，但不会跳过此前的预测回收。隔离测试验证了该条件的局部语义；它不是现有通用取消接口，也不保证单位转换、延迟、混合目标或可取消的原版动作安全。只有声明不可取消、目标类型/行动语义在回执执行时仍满足条件的专用 Mod，才适合后续与其它方案一起评估取消式对消；本轮不改变 Mod、不实施对消，也不能对任意被封锁命令盲目补发。

2026-11-09 已用同版原生类的隔离 fixture 验证预测残留、普通取消误删同 ID 真实项、不可取消条件下保留真实项。此证据不等于客户端端到端回执验收；未更改 Mod、客户端、生产拦截路径或锁步语义。

## 配置并提交 action

宿主 `config/server.properties` 显式选择 Mod 和已验收的 typeKey/actionId：

```properties
mods.enabled=tserver-l4-probe
gameplay.unit_actions=tserverProbe/clab0001,tserverProbe/cburst0001,tserverProbe/cburst0002,tserverProbe/cburst0003
```

空白名单默认关闭写入。配置在新worker加载时生效；运行中的旧实验宿主不会热更新成新API。原版与RWJS必须加载相同内容的Mod。白名单是服务端管理员选择，插件不能用自报的“客户端已验证”或能力声明自行授权。普通插件是可信同JVM代码，插件侧提交视为Server来源；若通过玩家命令触发，插件必须为该命令选择合适的访问级别并校验业务权限。

真实 ID 取自查询的 `actionIds`，既支持显式 `id:` 产生的 `c...`，也支持引擎自动生成的 ID（例如 `_0`、`tank_7`）。该列表仍只列出白名单内、当前可用的动作。白名单本身不证明每一个新action均已通过双端测试；需要位置、目标点、资源参数或自定义业务operationId编码的动作不在第一版支持范围。

### 原生行动名称映射（2026-11-09）

不必给 Mod 增加显式 `id:`。可以按引擎已经加载的行动节名后缀授权：

```properties
mods.enabled=test-actions
gameplay.unit_actions=actiontor/action:撤离233666
# 对照测试允许客户端自己点击；生产配置省略此项时默认继承上述白名单。
gameplay.server_only_actions=
```

对于 `[action_撤离233666]`，选择器是 `action:撤离233666`；按钮的 `text:` 不是身份键。
核心从目标单位当前原生行动表读取节名和真实 ID，不解析另一份 INI、不复制生成算法、不跨对局缓存编号。
查询返回授权行动的真实 ID；提交既可使用该 ID，也可使用名称选择器：

```text
unit show <当前单位ID>
unit action <当前单位ID> action:撤离233666
```

核心在同一个游戏线程任务里重新定位单位、唯一解析行动、验证白名单与原版可用性，再使用原版注册的行动 ID 对象入队。
不同单位类型可共享自动编号；名称和不带 `c` 前缀的原生 ID 的客户端保留规则按单位类型匹配，不把所有 `_0` 一起封禁。
旧配置中原生 `c...` ID 的全局客户端保留规则继续保留；需要严格按类型保留时优先采用名称选择器。
名称只是解析方式，不是新权限，也不绕过建造队列或锁步。
行动名称映射轮未改变公共 DTO/JVM 签名；后续本轮新增规则只读接口，当前基线为 API15，外部测试插件按新 SDK 重编译。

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

单位生成的类型过滤由 [刷兵白名单配置](API11-公共能力使用与边界.md#6-可关联的安全-spawn) 控制，默认允许当前启用的自定义类型。

`spawnUnit(ownerSlot, typeKey, x, y)` 同样区分 `Queued(targetTick)`、`Rejected(reason)` 和 `Unknown`。只有确定拒绝才可按“未受理”处理；入队调用、入队后回执读取或游戏线程等待异常都会保守返回 `Unknown`，禁止自动退款或重发。`Queued` 仍需重新采样确认效果，不是客户端执行回执。官方插件与宿主需一起构建更新，并在穷尽 `UnitSpawnSubmission` 的分支中处理 `Unknown`。

插件停用后旧服务拒绝调用，跨线程拒绝调用。长计算在其他线程完成后，应在后续宿主回调重新查询并提交，不能把官方对象或游戏线程任务暴露给插件。第一版没有异步调度、因果回执流或崩溃恢复服务。

引擎将最终上下文校验、目标解析、白名单校验、真实action解析与单次入队放在同一个游戏线程任务。通过官方命令传播共享状态；旧字符串`LockstepCommand`占位接口仍然不开放任意写入。

## 验证范围

本轮在原版和RWJS双端验收的是固定四动作探针路径。新生产读取/提交实现另有隔离真实引擎smoke：四动作各一次、四种ACK各一个、seq=4/op1..4各1、resync后数据保留、旧引用提交被STALE_CONTEXT拒绝；也检查白名单拒绝和查询超限。不能把此单机API smoke写作新插件API已再次完成真实双端验收。

后续调试权限与查询预算补齐后，全量测试638项、0失败/错误、3跳过，分发ZIP构建通过；日志`.testlab/query-budget-final-tests.log`。真实引擎投影及预算拒绝的单机验证另见[第二核心复审](第二核心设计与实现复审-2026-10-26.md)，新包位置见[最新交接](开发交接-2026-10-24.md)。

可复用测试知识与排错方法见[第二核心读写测试知识](知识库/第二核心读写测试知识.md)。测试结果应分别注明代码检查、自动回归、真实主机实验和双端客户端观察，不将这些证据合并为一个不分范围的“全部通过”。
本次自动回归、真实引擎插件链路和发行产物的具体范围见[验收记录](单位读写API验收记录-2026-10-26.md)。

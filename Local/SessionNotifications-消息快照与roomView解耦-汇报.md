# SessionNotifications 消息快照早退与 roomView 耦合修复汇报

日期：2026-10-27　仓库：`D:\1Code\RW\TServer`（分支 `codex/modsync-native-services-20261027`）

## 一、范围

- 仅修改：
  - `server-runtime/src/main/kotlin/tserver/runtime/notification/SessionNotifications.kt`
  - `server-runtime/src/test/kotlin/tserver/runtime/notification/SessionNotificationsTest.kt`
- 未改官方适配器、插件、`SessionRoomView`、`FakeGame` 或其他模块。

## 二、审查发现（可证实缺陷）

原实现把“消息接收快照”当成整轮通知的硬前置，`session.messageSnapshot()` 抛错、返回 null
或与引擎快照不一致时直接 `roomView.clear(); return`。由此产生三个同源缺陷：

1. **roomView 与消息层强耦合。** 目录的事实来源是引擎 `MatchSnapshot`
   （`players`/`participants`/`startParticipants`），消息 recipients 只补充可选
   `MessageTarget`（`MatchRosterEntry.connectionAtStart` 允许为空，见 `RoomView.kt` 注释与
   设计文档 4.3 第 2 条“名册不依赖消息接收列表”）。消息层一次读取失败就把已发布目录下架，
   属于错误耦合。
2. **消息快照早退会永久丢失只依赖引擎/生命周期的事实。** `MatchEvent.Finished`、
   `ReturnStarted`/`ReturnedToLobby`/`ReturnFailed` 与 recipients 无关；早退时它们既不发布
   也不进入去重集合，因而不会在后续轮次补发，是事实丢失，而不只是延迟。
3. **消息快照不可信时仍保留旧 `currentScope`。** 快照异常或代次/阶段不一致时函数只清
   roomView，`currentScope` 仍是上一轮上下文，插件消息会被当作“当前阶段”受理，与
   `PluginMessageBridge` 中 `NotReady`（快照暂不可用）的约定相反。

## 三、修复要点

- 房间阶段改由权威的 `session.report()` 决定；`messageSnapshot()` 只负责实例与收件人。
- 消息快照不可用/不一致时：
  - 不再清空 roomView，仍用引擎快照发布只读目录，recipients 传空列表（target 为 null）；
  - 跳过 `observeConnections`，避免把“读不到”计成连续缺失并伪造 `PlayerLeft`；
  - `currentScope = null`，插件消息明确得到 `NOT_READY`；
  - `MatchStarted`/`MatchFinished`/返厅生命周期继续按引擎事实发布。
- `report()` 读取失败不再清空 roomView（没有“房间已消失”的证据，保留最后发布值）；
  `report` 与 `snapshot` 会话/代次不一致时仍清空目录与阶段作用域。
- 明确不伪造完整性：`startParticipants == null` 时名册保持 `COLLECTING/INCOMPLETE`，
  修复不改变任何完整性判定，也不生成 target。

## 四、新增测试（`SessionNotificationsTest`）

| 测试 | 覆盖 |
| --- | --- |
| `message snapshot outage keeps the engine roster and never invents leaves` | 消息读取抛错 4 轮：目录仍 Available、状态仍 `COLLECTING`、target 变 null、无 `PlayerLeft`、新参赛者仍进入名册 |
| `stale message snapshot drops the stage scope but keeps engine-only facts` | 消息快照代次过期：插件消息 `NOT_READY`，但 `MatchFinished` 仍发布，目录仍可用；快照恢复后作用域恢复 |
| `message snapshot outage does not swallow return lifecycle facts` | 消息中断时 `ReturnStarted` 与 `ReturnedToLobby` 仍各发布一次 |
| `report read failure keeps the last published room view without inventing facts` | `report()` 抛错时跳过本轮，目录 revision/条目保持不变 |

测试用 `FaultyGame` 仅委托 `FakeGame` 并注入 `report`/`messageSnapshot` 故障，未改动共享测试设施。

## 五、验证

环境：Git Bash + `./gradlew`（JDK 21）。

1. 正向：

   ```text
   ./gradlew :server-runtime:test --tests "tserver.runtime.notification.*"
   BUILD SUCCESSFUL
   SessionNotificationsTest 21 tests, 0 failures, 0 errors, 0 skipped
   SessionRoomViewTest       7 tests, 0 failures, 0 errors, 0 skipped
   ```

2. 反证：把 `SessionNotifications.kt` 临时换回 `HEAD` 版本、保留新增测试，运行同一测试类：

   ```text
   21 tests completed, 4 failed
   - message snapshot outage keeps the engine roster ...
   - stale message snapshot drops the stage scope ...
   - message snapshot outage does not swallow return lifecycle facts
   - report read failure keeps the last published room view ...
   ```

   说明 4 个新测试确实抓住原缺陷；换回修复版后全部通过。

3. 全量 `:server-runtime:test`：375 项中 374 通过，唯一失败为
   `tserver.runtime.io.PluginSchedulerTest` 的
   `callback failures are isolated ...`（`expected: <3> but was: <1>`）。
   该断言依赖 `drain(maxNanos = 2ms)` 的时间预算，且失败堆栈发生在失败回调的 `System.err`
   日志之后；与本改动文件无关，未改其源码，属并发高负载下的既有计时敏感用例。

## 六、限制与未解决

- `RoomViewFailure` 仍没有设计文档提到的 `STALE_CONTEXT`；本改动未扩展公开 API。
- 消息层不可用时目录沿用“最后一个已确认实例”构造 `scope`，因此 `RoomViewSnapshot.scope.instanceId`
  可能是上一实例；由于 recipients 为空，不会产生伪造 target。若从未确认过实例，本轮只跳过。
- `report()` 读取失败时保留最后目录，新鲜度需由使用方结合 `revision`/`sampledTick` 判断；
  本轮没有引入过期判定（API 无对应拒绝原因）。
- 验证期间工作区存在其他并行改动：`plugins/search-withdraw-*` 多次处于编译中间态，
  曾阻塞测试编译；另行出现的 `PluginSchedulerTest` 计时失败未处理。

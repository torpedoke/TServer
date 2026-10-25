# returnToLobby：老服调研与 TServer 方案（**未实现，待审查**）

> 状态：只读调研 + 方案草案。**没有改任何业务代码**，也没有在真实对局里验证过任何一步。
> 用途：给 Codex 审查后再决定是否按此实现。
>
> 2026-10-24 审视：runtime 已增加独立的结束操作状态与确认框架，见[生命周期架构与结束流程](生命周期架构与结束流程.md)。下文“不改契约、适配器内部 returning”只保留为历史候选；当前采用引擎事实与 runtime 结束操作分别表达。官方调用顺序仍未验证，不能照本草案直接判定完成。
>
> 2026-10-24 映射纠正：下表继承自旧 Server 的 `p()=淘汰、I/J=科技失败/全灭、w=旁观` 解释不可作为实现依据。当前 PC 1.15 的 p() 是 I || J（共享控制），科技失败/单位全灭为 F/G；E 是投降，H 是胜利广播标记。见[映射验证记录](知识库/官方映射与验证记录.md)。下文清理顺序仍须逐项核对官方返厅代码。

## 2026-10-24 复核：当前采用的方向

TServer 已接入 Official115Adapter 的官方请求与完成轮询，并由普通返厅插件提供 `.return` 等命令；客户端返厅及再次开局尚待真机验收。不会因胜负记录自动返厅。当前用法见[插件框架与返厅插件](插件框架与返厅插件.md)。

原版 PC 菜单也不提供远程控制者返厅按钮：本机 jar 的 `com.corrodinggames.librocket.scripts.Multiplayer.multiplayerExitPrompt()` 只在 `NetworkEngine.C`（本客户端就是服务器）为 true 时加入「返回至战役室」，点击调用 `sendReturnToBattleroomEvent()`。TServer 的远程房间控制者仍是客户端，不会因此变成原版 isServer；能在战役室开局／改图不代表拥有这项游戏内主机菜单。保持原版客户端时，返厅应从服务端控制台或带授权的聊天命令请求，再由主机走官方返厅链通知全部客户端。

| 实现 | 实际做法 | 可借鉴／风险 |
| --- | --- | --- |
| HPS 手动 `/battleroom` | 管理员调用 `netEngine.d(time)`，保留连接；同时立即清 HPS 房间业务状态 | 有官方同进程返厅能力，但 HPS 没等官方倒计时完成就将业务标为战役室，不能照搬此完成判定 |
| HPS 自动结束 `gr()` | 清业务状态，断开玩家，关闭并重新启动网络服务器 | 同 JVM 的网络服务重建，并非必然重启操作系统进程；不适合需要保留连接的原地返厅 |
| 联盟版 | 游戏线程调用官方 scheduleReturnToBattleroom(0)，官方实际返厅 TAIL 补充资源释放、停止模拟并通知 runtime | 与当前目标最接近；DedicatedClientAI 等专有清理不照搬 |

当前 PC 1.15 jar 字节码确认的官方链：

```text
NetworkEngine.d(float) 设置返厅计时器
  → 网络更新倒计时到期
  → i(null) 广播官方 122 号返厅包，并设置本地返厅 pending
  → aD() 执行实际返厅
      engine.g() 清对象、network.s() 重置网络对局状态
      tick 清零、Player.n() 对各槽位执行 Z() 复位、刷新网络状态
```

`Player.Z()` 本身已清 E/F/G/H/I/J；network.s() 本身已清 aW（开局）、bd（模拟就绪）等。优先复用官方链，禁止照旧 Server 的 p() 淘汰解释再次手工清字段。联盟版尾部额外 `resetGame(false)` 的目的，是释放原版返厅后仍持有的地图、寻路及任务等资源；同时设 isStopped=true，使无头环境停止模拟但仍能处理控制请求。

TServer 接入顺序：先做管理员手动入口 → headless 在游戏线程请求官方返厅 → 官方实际完成后补足无头资源收尾 → 清自身参赛／结果采样缓存并推进代次 → 确认 LOBBY 后由 runtime 完成结束操作。随后测试两客户端保留连接、败者恢复可用、规则与房主正确、第二次开局。通过前不接自动返厅，不把请求成功当作完成。

实际入口复核：联盟版 resetGame(false) 对应 GameLogic.b(boolean)。旧 Server 的 engine.e() 会先 K() 停游戏线程；不能用于本项目需要持续处理控制请求的原地返厅。当前实现使用 b(false)，再设 aq=true 停止模拟，不停止控制线程。官方 Player.n()/Z() 已负责玩家状态复位，不加旧草案中的手动布尔清理。

参考源码：HPS `LinkGameFunction.kt:36`、`ServerRoom.kt:88/93`、`LinkGameNet.kt:133`；联盟版 `DedicatedServerRuntime.java:418/3577`、`NetworkEngineReturnResetMixin.java:28`、自动托管 `SessionController.java:742/775`。具体时序以目标 jar 和真机为准。下列第 1—5 节为旧 Server 的历史草案，已被本节及[生命周期框架](生命周期架构与结束流程.md)替代。

## 1. 旧 Server 的历史实现（不能直接作为正确模板）

| # | 步骤 | 官方调用 | 证据（file:line） |
|---|---|---|---|
| 1 | 触发返回 | `NetworkEngine.d(float)`，立即返回传 `0.0f`，带延迟传秒数 | `game/OfficialGameHost.java:298-306`、`312-321` |
| 2 | 释放对局占用 | `engine.e()`（RESET_GAME） | `game/internal/DedicatedSimulationBootstrap.java:111-117` |
| 3 | 标记停止 / 清就绪位 | `engine.aq = true`（IS_STOPPED）、`network.bd = false`（NETWORK_SIMULATION_READY）、`network.aW = false`（GAME_STARTED） | 同上；`GAME_STARTED` 另有 getter `n()` |
| 4 | 清真人槽位的对局残留 | 每个非 AI 槽位：`player.p()`（IS_ELIMINATED）为真则 `player.Z()`（PLAYER_LOBBY_RESET）；再把 `I/J/H/w`（defeatedTech / wipedOut / victory / spectator）写 false | `game/internal/LobbyPlayerReset.java:20-38` |
| 5 | 重播房间状态 | `roomSettings.publish()` → `L()` 再 `Q()` | `game/OfficialGameHost.java:466-476` |
| 6 | 会话阶段流转 | `beginReturnToLobby` → `finishMatch` → `applyPostMatchAction` → `requestEnd`（先发系统消息预告）→ 轮询确认引擎真的离开对局 → `settleLobby` → `finalizeReturnToLobby` → 切 `LOBBY`，并清 `seenPlayers / knownLobbyPlayers / pendingReconnects` | `server-runtime/.../OfficialGameSession.java:384-438`、`709-740` |

签名核对（本机 `javap`，官方 1.15 桌面 jar）：

```
j/ad  : public strictfp void d(float);          // RETURN_TO_BATTLEROOM = "d"
j/l   : public abstract void e();               // RESET_GAME = "e"
j/l   : public boolean aq;                      // IS_STOPPED = "aq"
j/c   : public boolean p;                       // 玩家是否在线（见 note）
game/n: public strictfp void Z();               // PLAYER_LOBBY_RESET = "Z"
game/n: public strictfp boolean p();            // PLAYER_IS_ELIMINATED = "p"
```

## 2. 四条可迁移的设计要点（要模型，不要代码）

1. **返回是异步的**：`d(0)` 只是“请求”。必须等引擎真的离开对局（`inMatch` 变假 / `n()` 变 false / tick 停）再推进阶段；
   不能把“调用没报错”当成“已回大厅”。
2. **中间态必须存在**：老服用 `ENDING` 挡住重复触发。TServer 的 `EnginePhase` 没有中间态，
   建议**不改契约**，在适配器内部加 `returning` 标志：期间仍报 `IN_MATCH`，确认离开后才报 `LOBBY`。
3. **回大厅后要清身份与去重**：老服清 `seenPlayers / knownLobbyPlayers / pendingReconnects`；
   对应 TServer 就是 `generation += 1` + 身份重贴 + 不复用 `joinSequence`。
4. **必须重播 `L()` + `Q()`**，否则客户端停在结束画面。

## 3. TServer 落地草案（未实现）

```text
HostLifecycle.returnToLobby()
  ├─ 前置：phase == IN_MATCH，否则 INVALID_STATE
  ├─ 游戏线程 d(0.0f)            → 只表示"已请求"
  ├─ 轮询 inMatch / tick 直到离开对局（带超时，超时则拒绝且不假装成功）
  ├─ 清理：engine.e()、aq=true、bd=false、aW=false
  ├─ 槽位复位：非 AI 且 p() 为真的槽位 → Z()，再清 I/J/H/w
  ├─ 回播：L() → Q()
  └─ generation += 1、身份重贴、pendingStart 复位 → 报 LOBBY
```

## 4. 风险与未验证

- `d(float)` 的确切行为（是否立即生效、是否需要先调 `af()`/`E()`）——只能真机试；
- 步骤 2 与 3 的先后顺序照老服抄（先 `e()` 再置 `aq`），仍需实测；
- 回大厅后 AI 槽位是否保留、`Player` 对象是否复用（影响身份退役逻辑）；
- 客户端是否需要额外的命令式刷新（Options 实验显示 `L()+Q()` 已能让第二客户端看到规则，但“结束画面 → 大厅画面”是另一条路径）；
- 老服 `settleLobby` 里的 `watchdog / lastCredits / pendingReconnects` 属于其自有业务，TServer 不应照搬。

## 5. 想请 Codex 拍板的点

1. 是否同意“不改 `EnginePhase`，用适配器内部 `returning` 标志”这条路？还是给契约加 `RETURNING`？
2. 返回超时的语义：`RELEASE_FAILED` 还是新的拒绝原因？超时后是否直接销毁会话？
3. 槽位复位（`Z()` + 清四个布尔）是否要做成可选——它对“回大厅后名册正确”有用，但会写官方玩家状态；
4. 回大厅是否要顺带重放 AI 槽位（当前 AI 是我们点出来的，官方是否在返回时清理未知）。

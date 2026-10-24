# returnToLobby：老服调研与 TServer 方案（**未实现，待审查**）

> 状态：只读调研 + 方案草案。**没有改任何业务代码**，也没有在真实对局里验证过任何一步。
> 用途：给 Codex 审查后再决定是否按此实现。
>
> 2026-10-24 审视：runtime 已增加独立的结束操作状态与确认框架，见[生命周期架构与结束流程](生命周期架构与结束流程.md)。下文“不改契约、适配器内部 returning”只保留为历史候选；当前采用引擎事实与 runtime 结束操作分别表达。官方调用顺序仍未验证，不能照本草案直接判定完成。

## 1. 老服（`D:/1Code/RW/Server`）里是完整实现的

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

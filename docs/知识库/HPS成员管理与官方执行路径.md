# HPS 成员管理与官方执行路径

范围：2026-10-24 本地 RW-HPS-master - Maker 源码与官方 PC 1.15 game-lib.jar。该 HPS 工作副本含本地改动，不代表所有 HPS 版本；本次仅静态核对，未运行 HPS。

## HPS 的两条入口

| 操作 | 已确认实现 |
| --- | --- |
| 管理员移动成员 `move` | ClientCommands 223 行起：未开局、isAdmin；目标玩家及新位置从界面编号减一，调用官方 `ad.a(n, int)`，随后根据第三参数写玩家 `r` |
| 管理员改队 `team` | 256 行起：未开局、isAdmin；玩家编号与队伍显示编号分别减一，直接写官方玩家 `r` |
| 自助 `self_move/self_team` | 本地 Kotlin/Java 源码未发现注册；聊天处理器对未识别命令保留放行，实际自助执行在官方处理链，仍可能受禁言／过滤／事件影响 |
| 踢真人 `kick` | 199 行起：未开局、isAdmin；按位置查成员，设置 kickTime，发送 KICK 与 DISCONNECT。该发送方法本身未见主动关闭 socket |
| 移除 AI | AiPlayer 覆盖 kickPlayer，先调用官方玩家 `I()`，再移出 HPS 的两张成员容器，最后执行父类发送流程 |

这里的管理员检查是 HPS 自有 `PlayerHess.isAdmin`，不能直接等同于 TServer 当前房间控制者。网络对象、官方玩家对象和 HPS 成员包装对象也不能互相替代。

聊天入口 GameVersionServer.receiveChat：有效已处理命令设置 STOPPED，避免官方重复处理；未识别命令进入普通长度、禁言和过滤检查，未在该分支直接 STOPPED。不能把全仓未找到 self 命令解读成自助功能不存在。

## 官方 1.15 已核对的能力

- **执行移动**：`ad.a(n, int)` 持官方 `bC` 锁，内部调用 `c(n, int)`。该方法更新位置表；目标已被占用时将另一成员移回原位置。目标为内部观战标识 -3 时，使用 `n.H()` 寻找观战槽，失败时不移动。完成后调用 `M()` 与 `P()`。
- **发出移动请求**：`ad.a(n, int, Integer)` 是另一个重载，只拼接 `-self_move` 或 `-move` 并发聊天，不能当作服务端移动执行器。`ad.b(n, int)` 同样是发出换队文字请求。
- **自助换队**：官方解析器检查已开局、正在开局、锁队与固定队伍规则；协议 -1 表示按槽位奇偶分队，1..99 转换成内部 0..98 后写 `r`，再调用 `P()`。所以战役室写队伍字段本身并不错误，缺少门禁、参数转换和名册更新才是不完整实现。
- **观战转换**：官方自助移动协议中的目标 -2 转内部 -3，检查是否允许观战并查空位。这与 HPS move 第三个参数 -4 转队伍 `r=-3` 不是同一个参数，不能混用。
- **名册更新**：`P()` 设置 `au` 时间戳，安排后续更新；不能描述成立即广播。`Q()` 清时间戳并调用 `e(null)` 发送玩家更新。具体发送时序仍需双端验证。
- **快捷命令过滤**：官方解析器识别 `-qc` 后只让 `self_move/self_team` 继续。这是该解析路径的 `-qc` 条件，不能笼统说成“无头模式禁止所有其他命令”。房主管理请求需要宿主侧补适配。

这些结论只支持战役室操作；不能据此在对局中直接改队伍、位置或模拟状态。

## 不宜照搬的部分

- HPS move/team 的数字检查使用 `&&`，不能拒绝“只有一个参数非法”的情况；后续 `toInt()` 仍可能抛错。
- move 的位置检查允许 0，之后减一为 -1；负的观战请求又会被提前拒绝。特殊值必须按官方语义重新核对，不能扩大普通槽位范围来糊过去。
- 未见这两个管理处理器完整检查源位置、空目标、官方锁队／观战限制，或为直接改队显式安排名册更新。不能凭单处赋值认定整个管理链可靠。
- HPS 使用反射取得的官方锁 `bC`，这不等于将操作排入官方游戏线程。TServer 仍采用回调只入队、游戏线程执行的边界。
- 真人断开与 AI 移除有不同副作用，不能用同一条裸删除操作代替。

## 复核位置

HPS 文件均位于 `Server-Core/src/main/java/net/rwhps/server/` 下：

- `plugin/internal/headless/inject/command/ClientCommands.kt`：57、65、199、223、256 行。
- `plugin/internal/headless/inject/net/GameVersionServer.kt`：211、229 行。
- `plugin/internal/headless/inject/core/link/LinkGameServerData.kt`：26 行；`PrivateClassLinkPlayer.kt`：61、66、86 行。
- `game/player/PlayerHess.kt`：46、208 行；`game/player/AiPlayer.kt`：32 行。

官方证据通过 `javap -p -c` 核对 `com.corrodinggames.rts.gameFramework.j.ad` 的上述方法，及 `b(c, n, String, String)` 自助处理分支。知识条目不是功能完成记录；TServer 的接入范围见[真机交接](../消息系统-真机验收与交接.md#2026-10-24-房主与普通玩家对照)。

# 搜打撤测试 MOD 验证记录

状态：2026-10-27。静态验证（原版 INI 规范 + 官方 linter）与真实 1.15 引擎开局期验证均已完成；
剩余未验收项只剩双端 checksum 与客户端画面人眼确认。

## 1. 验证环境

| 项 | 值 |
| --- | --- |
| 游戏 | 原版 PC `D:\Rusted Warfare`（1.15 资源） |
| INI 规范与反编译参照 | `D:\Rusted Warfare\mods\研究\铁锈战争反编译研究\RW纯净反编译`（`docs/subsystems/08-actions.md`、`12-core-identity.md`，`UnitSpawner.java`、`ActionDisplayType.java`） |
| 官方 linter | 同上仓库 `tools/lint_ini.py` |
| 被测文件 | `test-mods/tserver-search-withdraw/units/swDeployPad/swDeployPad.ini`（同目录 `builder.png`、`builder_dead.png`） |
| 引擎实验台 | `.testlab/sw-lab3`（真实 1.15 引擎单进程开局；`run-actions.ps1` 会显式点名候选动作 id） |

复验命令：

```bash
python -X utf8 tools/lint_ini.py --mod "<TServer>/test-mods/tserver-search-withdraw"
```

当前结果：`keys: 202 known=176 prefix=26 unknown=0`、`copyFrom: ok`、无重复动作名、`OK`。

## 2. 已确认成立的设计

| 结论 | 依据 |
| --- | --- |
| `spawnUnits: tank*N(...)` 语法有效 | `ProduceUnits` / `UnitSpawner` 支持列表语法 `name`、`name*N`、`name(k=v,…)` |
| `offsetRandomXY` / `spawnSource` / `maxSpawnLimit` 都是合法参数 | `UnitSpawner.java` 逐个解析（L109–153、L284–330）。原版 `signalTower.ini` 也直接用 `spawnUnits` |
| `skipIfOverlapping` 必须保持默认 false | 显式写 `true` 时同批 `spawnUnits` 会互相判重，`tank*3` 只出 1 辆（已实测）；默认 false 才符合「投入 N 出 N 辆」的直觉 |
| `id: sw1` 会变成运行时 `csw1` | 官方规则：动作内部名 = `c` + `id`，`id` 禁空格/`:`/`(`、≤15 字符、单位内唯一 |
| 可见 action 用 `alsoTriggerAction` 触发 `[hiddenAction_*]` 有原版先例 | `modular_spider/common_slot.ini` 的 `[action_reclaim]` → `alsoTriggerAction: tellChangeToParent` → `[hiddenAction_tellChangeToParent]`。`alsoTriggerAction` 引用的是**动作名**（段名去掉 `action_`/`hiddenAction_` 前缀） |
| `[hiddenAction_*]` 不得写 `isVisible` | 官方强制 `isVisible=false`，再写会抛 |
| `displayType` 合法枚举含 `none` | `ActionDisplayType` = `none/rally/upgrade/queueUnit/building/action/infoOnly/infoOnlyNoBox/infoOnlyStockpile` |
| `displayType` 与「能否被服务器提交」无关 | `displayType` 只写 `CustomActionDef.aG`（UI 显示类型），可提交类型 `CustomActionDef.j`（`ActionType`）由队列策略 / `convertTo` / `guiBuildUnit` / `fireTurretXAtGround` 决定（`CustomUnitMetadataLoader` L2121–2123、L2171、L2279） |

## 3. 致命缺陷：可见动作与隐藏动作同名

**`[action_投入N]` 与 `[hiddenAction_投入N]` 逻辑同名。**

官方取段名作为动作名：`[action_x]` → `x`，`[hiddenAction_y]` → `y`。原设计两段都叫 `投入N`，
而引擎对同名动作（忽略大小写）**直接抛 `Two actions found with the same name`**，整个 MOD 加载失败——
宿主侧表现为部署单位不存在、每局都退款。

修复：可见动作段改名 `[action_swN]`（保留 `id: swN`，运行时仍是 `csw1..csw10`），
隐藏动作保持 `[hiddenAction_投入N]`，`alsoTriggerAction: 投入N` 仍精确指向隐藏动作。

## 4. 设计缺陷：替换 builder 后没有建造菜单

`overrideAndReplace` 是「用本单位整体替换该类型 id」（`unitTypeOverrides[旧类型] = 本 metadata`），
而 `[core] isBuilder` 只是「能不能建造/协助建造」的**能力标记**，不提供建造列表；建造列表来自 `canBuild_N_name`。

替换原版 `builder` 后若不给建造菜单，玩家无法建造 `extractor`，结算侧「按采矿建筑数量发金币」根本走不通。

修复：沿用官方 `mega_builder.ini` 的完整 `canBuild_1..15`（reclaim / extractor / 三系工厂 / fabricator /
repairBay / turret / antiAirTurret / laserDefence / experimentalLandFactory / antiNukeLaucher / mechFactory）。

## 5. 2026-10-27 修正：还原原版数值 + 「服务器专用动作」不可行

### 5.1 建造者外观与数值

真机反馈「建造者变成锤子图标」：旧 INI 只有 `overrideAndReplace:builder` 与极简 core，没有任何
`[graphics]`/贴图。改为以官方 `builtin_mods/mega_builders/mega_builder/mega_builder.ini` 为底，
附带 `builder.png` / `builder_dead.png`，再把数值按引擎 `units/land/BuilderUnit` 还原：

| 项 | 原版 `BuilderUnit` | 现在 INI |
| --- | --- | --- |
| 生命 | 170（`cx = cw = 170`） | `maxHp: 170` |
| 半径 | 10（`cl = 10`、`cm = 12`） | `radius: 10` / `displayRadius: 12` |
| 攻击 | 无 | `canAttack: false`，只保留 `turret_1` 建造光束 |
| 建造菜单 | `BuilderUnit.b()`：extractor / turret / antiAirTurret / landFactory / airFactory / seaFactory / laserDefence / repairBay / fabricator / experimentalLandFactory / NukeLaucher / AntiNukeLaucher | 同名同位置（`canBuild_2..13`） |

`copyFrom: builder` 不可用：原版 `builder` 是引擎代码里硬编码的内置类型（`UnitType.java` 里
`new cj("builder")`），`assets/units` 下没有 `builder.ini`，`copyFrom` 直接报 `Could not find asset:units/builder`。

### 5.2 「只有服务器能点」在 MOD 层无解（四组实测）

目标：宿主能提交、玩家点不到。逐条实测（真实 1.15 引擎，`.testlab/sw-lab3/exp/results/sw-actions.txt` 同批日志）：

| 尝试 | 结果 |
| --- | --- |
| `displayType:none` | 真机操作栏**照样显示按钮**（`displayType` 只写 UI 绘制样式） |
| 直接提交 `[hiddenAction_投入N]`（给隐藏动作加 `id: swN`） | 白名单放开后宿主能列出 `csw1..csw10`，但提交只返回 `Queued`，实际 **+0 辆** |
| `[action_swN]` + `isVisible:false` | `actionIds` 正常、提交 `Queued`，实际 **+0 辆** |
| `[action_swN]` + `isLocked:true` | `actionIds` 直接为空（连宿主都列不出来） |
| `[action_swN]`（可见，默认） | 正常：`csw3/csw1/csw5/csw10` → **+3/+1/+5/+10 辆** |

结论：可见性（`isVisible`）同时被客户端 UI 和引擎执行路径使用，`isLocked` 更早一步把动作剔出列表，
`displayType` 完全不参与显隐判断。**引擎里不存在「宿主能提交、玩家点不到」的动作**——
所以 MOD 层堵不住「玩家自己点按钮白拿坦克」。

**已解决（宿主侧，非 MOD）**：原生 P0（PR #23）新增 `gameplay.server_only_actions`，
默认继承 `gameplay.unit_actions`，在客户端指令入口按 action ID 拒收；服务器锁步提交不受影响。
部署动作因此保持可见、可排队，但玩家点击会被丢弃。本 MOD 无需再改。

其他根治方向（如后续需要）也都属于宿主能力：

1. 服务端直接生成单位（游戏线程内、可锁步复现的生成路径）；
2. 宿主拦截玩家发起的动作指令，只放行自己发出的那一条。

### 5.3 最终形态：基地 + 不可选辅助单位（2026-10-27）

既然「宿主能提交、玩家点不到」在单单位上无解，就把它拆成两个单位：

```text
swDeployPad（替换 builder，玩家正常选中/建造，不带任何部署动作）
  [hiddenAction_部署台初始化]  autoTrigger: if not self.tags(includes='t_sw_init')
      spawnUnits: swDeployHelper*1(spawnSource=self,offsetRandomXY=32,maxSpawnLimit=1)
      temporarilyAddTags: t_sw_init
swDeployHelper（isUnselectable / isUnselectableAsTarget / canNotBeGivenOrdersByPlayer，isVisible:false）
  [action_swN] id:swN  →  alsoTriggerAction: 投入N  →  [hiddenAction_投入N] spawnUnits: tank*N
```

真实引擎证据（`.testlab/sw-lab3/exp/results/sw-actions.txt`，2026-10-27）：

```text
at-first-inMatch: tick=0 pad=0            # 辅助单位比 MatchStarted 晚一两帧，插件有界重试
match: tick=9 slot0Units=3 types={commandCenter=1, swDeployPad=1, swDeployHelper=1}
deployHelper: id=209 actions=[csw1..csw10]
submit csw3  -> tanks 3  (+3)
submit csw1  -> tanks 4  (+1)
submit csw5  -> tanks 9  (+5)
submit csw10 -> tanks 19 (+10)
settlement-query: {commandCenter=1, swDeployPad=1, swDeployHelper=1, c_tank=19, extractorT1=2} mines=2
```

配套改动：
- 插件默认 `deployTypeKey=swDeployHelper`，`gameplay.unit_actions` / `gameplay.server_only_actions`
  都登记 `swDeployHelper/csw1..csw10`。
- `deploy()` 增加有界重试（10 次 × 50ms）：辅助单位由基地在开局首帧生成，可能晚于 `MatchStarted`。
- 辅助单位由 `spawnSource=self` + `offsetRandomXY=32` 生成在建造者旁边，不会压在基地位置。

仍未验证：双端 checksum、客户端画面（辅助单位是否真的完全不可见）、辅助单位在基地被摧毁后的清理。
## 6. 仍未验收

1. 双端单位数量一致、周期 checksum 无脱同步。
2. 客户端画面：建造者外观是否与原版一致、操作栏是否确实看不到「部署 N 辆」按钮
   （`displayType:none` 的 UI 行为属于客户端渲染，headless 抓不到）。
3. 结算侧 `typeKey in extractorTypes` 的计数口径与真机矿井数一致（headless 已对 2 个 `extractorT1` 验证）。

建议用隔离端口（如 `15330`）和 `.testlab/` 下独立目录跑，不要触碰正式 `5123` 服务。

## 7. 服务端配置提醒

`gameplay.unit_actions` 必须登记 `swDeployPad/csw1..csw10`，否则宿主会在提交前判定「不在白名单」并退款。
段名与 `displayType` 改动都不影响运行时 id，配置无需修改。

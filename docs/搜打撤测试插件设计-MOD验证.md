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

## 5. 2026-10-27 修正：原版外观 + 部署动作不可点

真机反馈两个缺陷，均已修完并在真实引擎复验：

1. **建造者变成锤子占位图标**。原因：旧 INI 只有 `overrideAndReplace:builder` 与极简 core，
   没有任何 `[graphics]`/贴图，引擎只能用占位图。
2. **玩家能自己点动作免费刷小坦克**。原因：`sw1..sw10` 是普通可见动作，玩家点一下就走
   `alsoTriggerAction` → `spawnUnits`，完全绕过服务器扣款。

处理过程与实测结论：

| 方案 | 结果 |
| --- | --- |
| 服务器直接提交 `hiddenAction_投入N` / `c投入N` 等候选 id | **不可行**。白名单显式点名后 `actionIds` 仍只有 `csw1..csw10`，hiddenAction 永远不进宿主可见动作列表 |
| 可见动作改 `displayType:none` | **可行**。动作不进操作栏、玩家点不到，但仍留在 `actionIds` 中，服务器提交照常生效 |
| `copyFrom: builder` 复制原版建造者 | **不可行**。原版 `builder` 是引擎代码里硬编码的内置单位类型（`UnitType.java` 里 `new cj("builder")`），`assets/units` 下没有 `builder.ini`，`copyFrom` 直接报 `Could not find asset:units/builder` |
| 以官方 `builtin_mods/mega_builders/mega_builder/mega_builder.ini` 为底 | **可行**。它就是官方「替换建造者」的范式，自带 `builder.png` / `builder_dead.png`，外观与建造菜单都是原版 |

最终结构：

```text
units/swDeployPad/
  swDeployPad.ini     # 以 mega_builder.ini 为底，overrideAndReplace: builder
  builder.png         # 拷自官方 mega_builders
  builder_dead.png
```

动作段：

- `[action_swN]`：`id:swN`、`displayType:none`、`alsoTriggerAction:投入N`
- `[hiddenAction_投入N]`：`spawnUnits:tank*N(spawnSource=self,offsetRandomXY=48)`

真实引擎证据（`.testlab/sw-lab3/exp/results/sw-actions.txt`）：

```text
at-first-inMatch: tick=0 pad=1 actions=[csw1, csw2, csw3, csw4, csw5, csw6, csw7, csw8, csw9, csw10]
submit csw3  -> tanks-after-csw3:  3  delta=3
submit csw1  -> tanks-after-csw1:  4  delta=1
submit csw5  -> tanks-after-csw5:  9  delta=5
submit csw10 -> tanks-after-csw10: 19 delta=10
settlement-query: slot0={commandCenter=1, swDeployPad=1, c_tank=19, extractorT1=2} mines=2
```

日志无 `Error while loading unit`；宿主侧 `enableAll: TServer 搜打撤测试(unitCount: 1)`。

## 6. 仍未验收

1. 双端单位数量一致、周期 checksum 无脱同步。
2. 客户端画面：建造者外观是否与原版一致、操作栏是否确实看不到「部署 N 辆」按钮
   （`displayType:none` 的 UI 行为属于客户端渲染，headless 抓不到）。
3. 结算侧 `typeKey in extractorTypes` 的计数口径与真机矿井数一致（headless 已对 2 个 `extractorT1` 验证）。

建议用隔离端口（如 `15330`）和 `.testlab/` 下独立目录跑，不要触碰正式 `5123` 服务。

## 7. 服务端配置提醒

`gameplay.unit_actions` 必须登记 `swDeployPad/csw1..csw10`，否则宿主会在提交前判定「不在白名单」并退款。
段名与 `displayType` 改动都不影响运行时 id，配置无需修改。

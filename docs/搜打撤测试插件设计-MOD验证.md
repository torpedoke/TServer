# 搜打撤测试 MOD 验证记录

状态：2026-10-26。**静态验证（原版 INI 规范 + 官方 linter）已完成，其中发现并修复了一个会导致 MOD 直接加载失败的致命缺陷；真实引擎运行验证仍未执行。**

## 1. 验证环境

| 项 | 值 |
| --- | --- |
| 游戏 | 原版 PC `D:\Rusted Warfare`（1.15 资源） |
| INI 规范与反编译参照 | `D:\Rusted Warfare\mods\研究\铁锈战争反编译研究\RW纯净反编译`（`docs/subsystems/08-actions.md`、`12-core-identity.md`，`UnitSpawner.java`、`ActionDisplayType.java`） |
| 官方 linter | 同上仓库 `tools/lint_ini.py` |
| 被测文件 | 本仓库 `test-mods/tserver-search-withdraw/units/swDeployPad.ini` |

复验命令：

```bash
python -X utf8 tools/lint_ini.py --mod "<TServer>/test-mods/tserver-search-withdraw"
```

当前结果：`keys: 99 known=98 prefix=1 unknown=0`、无重复动作名、`OK`。

## 2. 已确认成立的设计

| 结论 | 依据 |
| --- | --- |
| `spawnUnits: tank*N(...)` 语法有效 | `ProduceUnits` / `UnitSpawner` 支持列表语法 `name`、`name*N`、`name(k=v,…)` |
| `offsetRandomXY` / `skipIfOverlapping` / `spawnSource` / `maxSpawnLimit` 都是合法参数 | `UnitSpawner.java` 逐个解析（L109–153、L284–330）。原版 `signalTower.ini` 也直接用 `spawnUnits` |
| `id: sw1` 会变成运行时 `csw1` | 官方规则：动作内部名 = `c` + `id`，`id` 禁空格/`:`/`(`、≤15 字符、单位内唯一 |
| 可见 action 用 `alsoTriggerAction` 触发 `[hiddenAction_*]` 有原版先例 | `modular_spider/common_slot.ini` 的 `[action_reclaim]` → `alsoTriggerAction: tellChangeToParent` → `[hiddenAction_tellChangeToParent]`。注意 `alsoTriggerAction` 引用的是**动作名**（段名去掉 `action_`/`hiddenAction_` 前缀） |
| `[hiddenAction_*]` 不得写 `isVisible` | 官方强制 `isVisible=false`，再写会抛 |
| `displayType:infoOnly` 是合法枚举值 | `ActionDisplayType` = `none/rally/upgrade/queueUnit/building/action/infoOnly/infoOnlyNoBox/infoOnlyStockpile` |

## 3. 发现并已修复的致命缺陷

**`[action_投入N]` 与 `[hiddenAction_投入N]` 逻辑同名。**

官方取段名作为动作名：`[action_x]` → `x`，`[hiddenAction_y]` → `y`。原设计两段都叫 `投入N`，而引擎对同名动作（忽略大小写）**直接抛 `Two actions found with the same name`**，整个 MOD 会加载失败——宿主侧表现为部署单位不存在、每局都退款。

修复：可见动作段改名 `[action_swN]`（保留 `id: swN`，运行时仍是 `csw1..csw10`），隐藏动作保持 `[hiddenAction_投入N]`，`alsoTriggerAction: 投入N` 仍然精确指向隐藏动作。

## 4. 发现并已修复的设计缺陷

**`overrideAndReplace: builder` 会让玩家失去建造菜单。**

`overrideAndReplace` 是「用本单位整体替换该类型 id」（`unitTypeOverrides[旧类型] = 本 metadata`），而 `[core] isBuilder` 只是「能不能建造/协助建造」的**能力标记**，不提供建造列表；建造列表来自 `canBuild_N_name`。

因此替换原版 `builder` 后，`swDeployPad` 没有任何可建项，玩家无法建造 `extractor`，结算侧「按采矿建筑数量发金币」的链路根本走不通。

修复：给 `swDeployPad` 补 `canBuild_1_name: extractor`（linter 已验证该目标存在）。若后续还要测试其它建筑，按同样方式追加 `canBuild_2_name`…

## 5. 仍需真实引擎确认（未完成）

以下只能靠真机运行确认，静态检查与 linter 都不能代替：

1. `swDeployPad` 是否真的成为每名玩家的开局建造者（`overrideAndReplace: builder` 的实际表现）。
2. `actionIds` 里是否真实出现 `csw1..csw10`。
3. ~~`displayType:infoOnly` 是否会让宿主提交被引擎拒绝。~~ **已由源码排除**：`displayType` 只写 `CustomActionDef.aG`（UI 显示类型），可提交类型 `CustomActionDef.j`（`ActionType`）只由队列策略 / `convertTo` / `guiBuildUnit` / `fireTurretXAtGround` 决定（`CustomUnitMetadataLoader` L2121–2123、L2171、L2279），与 `displayType` 无关；`canPlayerCancel` 默认 true 即落到 `ActionType.popupQueue`。原版 `ActionType.infoOnly` 来自 Java 动作类（`UnitInfoAction`、`SelectUnitTypeAction`），不是 INI 动作。保留该键即可，仅影响 UI 表现。
4. 提交 `csw3` 后局内是否真的出现 3 辆原版 `tank`，以及 `alsoTriggerAction` 链路是否按 1:1 触发隐藏动作。
5. 双端单位数量一致、周期 checksum 无脱同步。
6. 结算侧 `typeKey=extractor` 的计数口径与真机矿井数一致。

建议用隔离端口（如 `15300`）和 `.testlab/` 下独立目录跑，参考主工作区 `.testlab/readwrite-lab/run-probe.ps1` 与 `.testlab/unit-api-lab` 的探针写法；不要触碰正式 `5123` 服务。

## 5.1 2026-10-26 真实引擎加载期结论

已用 `.testlab/sw-runtime-lab` 在真实 1.15 引擎上确认：

- `unitTypeOverrides` 中确有 `builder -> swDeployPad`；
- `swDeployPad` 的运行时动作 id 是 `csw1..csw10`，隐藏动作 `投入1..投入10` 不带 `c` 前缀、不撞名；
- `custom.l.i()` 返回元数据名，所以被覆盖单位的 `typeKey` 是 `swDeployPad`。

开局期（生成 3 辆 `tank`、checksum、矿井计数）仍缺证据；另发现原版采矿建筑的类型键可能是
`extractorT1` 而非 `extractor`。详见
[引擎运行时验证记录](搜打撤测试插件设计-引擎运行时验证-2026-10-26.md)。

## 6. 服务端配置提醒

`gameplay.unit_actions` 必须登记 `swDeployPad/csw1..csw10`，否则宿主会在提交前判定「不在白名单」并退款。段名改动不影响运行时 id，配置无需修改。

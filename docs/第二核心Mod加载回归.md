# 第二核心 Mod 加载回归

2026-10-25，供用户与 DS 在创建 PR 前复测。此提交仍不开放生产通用锁步写入。

## 自动回归

仓库根目录执行（Windows 可将 `./gradlew` 换成 `./gradlew.bat`）：

```sh
./gradlew :game-headless:test --tests '*Official115ModsTest' --offline
./gradlew test :server-launcher:installDist --offline
```

`Official115ModsTest` 不需要官方安装，覆盖：

- 与内置、普通扫描根及相似前缀目录同名时，不能把已验证摘要绑定到错误来源；实际副本内容变化也拒绝。
- 官方路径指向所选目录内的合法包装子目录时允许加载。
- 配置 alpha、beta，beta 缺失时启用目录保持空；补齐 beta 后同一 home 重试成功。
- 复制中断、复制期间源内容变化、首个／后一个目录发布失败时清理本次 staging 和已发布副本，随后能够重试。
- 回滚保留占位文件与无关目录；未知已存在内容仍失败关闭。
- 默认关闭、显式选择、重复安装复用、摘要变化，以及源／嵌套／目标 junction 拒绝。

本轮完整工作区验证结果：597 项、0 失败／错误、3 跳过。跳过项为两项可选官方环境检查和一项无符号链接权限检查；Windows junction 测试已运行。

提交前还从暂存区导出独立源码快照，排除工作区里未提交的管理面板和 WebConfiguration 修改，执行全量 `test --offline`，结果同为 597 项、0 失败／错误、3 跳过。

## 官方环境验收

已有 `.testlab` 脚本只保留在本机，不随 Git 分发；本地交接证据见[开发交接](开发交接-2026-10-24.md)。在其他机器复测时使用独立服务端数据目录和空闲端口，保留官方安装不变。

1. 默认空 `mods.enabled`：开房、添加 AI、开局推进；不得自动启用玩家安装目录里的 Mod。
2. 放入合法 `mods/alpha/` 并配置 `mods.enabled=alpha`：开房后确认官方来源为 worker 私有启用目录，实际类型已加载；关房重建可复用完整副本。
3. 将不同的测试内容放入 `mods/mega_builders/` 并显式启用，官方安装保留原内置 Mega Builders：应明确以来源冲突拒绝开房，不能声称测试内容加载成功。
4. 配置两个 Mod，缺少后一个源时开房失败；补齐后重开同一 worker，应该成功，不能因本次残留被永久阻断。若实际复制／清理遇到持续文件系统故障，应保留错误并失败关闭。
5. 普通 action 主机实验继续核对每次 seq／note／target、累计执行次数及 quick resync 后的对象替换和回执保留。

双端回执、checksum、动态 operationId 参数和数据库持久恢复仍是独立验收项；主机测试通过不代表全端一致。

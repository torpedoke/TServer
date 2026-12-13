# 默认地图插件示例（API29）

这是独立的 Kotlin/JVM 教学工程，只使用分发 SDK，不依赖宿主源码模块，也不加入根工程构建或发行包。完整职责、状态与验证说明见[开发指南](开发指南.md)。要作为自己的外部插件维护，请复制此目录到独立仓库；它不是新增内置插件。

本例在每次新建房间的首个可用大厅中选择一次自定义地图，确认前拒绝开局。成功后，房主可以换图；对局结束返厅也保留其选择。`room restart` 创建新的 ROOM 插件实例，重新初始化。它不提供地图轮换、强制锁图或配置热重载。

## 编译

需要 JDK21、Gradle 8.14.4，以及与目标宿主同一构建的 API29 SDK。SDK 文件名中的 `0.1.0` 不是 API 代次，不能只按文件名判断版本。

普通插件作者将分发的 SDK 放入本工程的 `libs/`（不要提交二进制），在本目录运行：

```sh
gradle build -PsdkJar=/absolute/path/tserver-plugin-api-0.1.0.jar
```

维护方在 TServer 根目录可复用仓库 Wrapper。两个命令是先后独立的构建；第二个工程仅取得 SDK JAR，不使用 `project(...)` 或 `includeBuild`：

```sh
./gradlew pluginSdk
./gradlew -p examples/default-map \
  -PsdkJar="$PWD/dist/plugin-api/tserver-plugin-api-0.1.0.jar" build
```

Windows 使用 `gradlew.bat` 和 SDK 的实际绝对路径。产物是本工程 `build/libs/example-default-map-0.1.0.jar`，测试报告位于 `build/reports/tests/test/index.html`。普通 JAR 不包含 SDK、Kotlin 运行库或宿主实现；依赖锁定在本工程独立生效。

## 安装与授权

1. 将地图放入实际房间数据根的 `maps/`，例如 `maps/中文/深蓝之海(小).tmx`。本例按目录内的完整相对路径匹配，不按显示名猜测；不携带地图资源。地图、外部贴图及 Mod 是否齐全需要另外验证。
2. 将示例 JAR 放入该数据根的 `plugins/`。在对应 `config/server.properties` 配置下面的显式授权与门禁；修改配置/JAR 后重启进程。

```properties
room.host_policy=first_player
room.spec.writers.settings=example-default-map
room.spec.policies.start_gates=example-default-map:map-ready
room.spec.grants.example-default-map.policy_domains=start_gates
```

已有 `start_gates` 必须保留，逗号分隔追加本例，不能覆盖别的插件门禁。`writers.settings` 只能指定一个插件；已有 owner 时需要由部署者确定归属，不能同时写两个 ID。安装 JAR、声明宿主能力或注册门禁都不代表服务器已经选中并授权。

3. 启动时通过专用环境变量将地图 ID 传给实际游戏房进程，例如 Linux：

```sh
export TSERVER_EXAMPLE_DEFAULT_MAP='中文/深蓝之海(小).tmx'
./bin/tserver
```

环境变量会被实际的 launcher → 官方引擎子 JVM 继承；不要改成只给 launcher 传 `JAVA_OPTS=-D...`，它不会自动成为子 JVM 的系统属性。本例变量作用于进程内全部示例实例；远程 worker 仍需在目标机器的进程环境设置，不能假定本机环境跨机器分发。该示例没有文件配置读取/后台 IO 的额外流程；需要多房不同地图时在外部插件自己的配置层扩展，公共 SDK 无需改变。

4. 在日志确认 `Default map initialization confirmed`。这只说明宿主事实已确认，不代表所有客户端已刷新或地图能成功开局。用真实客户端检查大厅、房主权限、下载及开局。

## Linux / tmux 开发部署

断开 SSH 后仍需保留控制台时，按 [Linux / tmux 部署示例](linux-tmux.md)在会话内部设置环境变量。该页区分启动确认、文本投递、实际回执和正常停服；会话存在不等于地图就绪，不提供自动守护承诺。

## 排障

| 现象 | 处理 |
| --- | --- |
| `API_MISMATCH` | 使用匹配宿主的 API29 SDK 重编，不要只修改描述符 |
| `SUBMISSION_NOT_ALLOWED` | 检查实际房间的 `room.spec.writers.settings`，不要给两个插件抢同一写权 |
| `MAP_UNAVAILABLE` | 检查完整相对路径、大小写、类型是否禁用及地图是否在启动前放好 |
| 开局一直被 `NOT_READY` 拒绝 | 检查示例日志、目录事实及操作回执；不删除门禁来掩盖未确认初始化 |
| `EXECUTION_UNKNOWN` / `RECEIPT_UNAVAILABLE` / `SUBMISSION_UNKNOWN` | 不自动重复提交；先诊断实际状态，必要时修正配置后重启进程/重建房间 |
| 房主换图后未恢复默认图 | 本例预期行为：初始化成功后不再覆盖房主选择 |

配置文件及 JAR 修改须重启相应进程。只想重新执行同一配置下的初始化可使用 `room restart`；它不会重读进程启动时冻结的服务器配置。

卸载时先停服，移除示例 JAR，并从写入者、门禁列表和授权中移除对应条目，再启动。不要保留一个指向缺失插件的已选择门禁。宿主与 SDK 保持不变，首人房主规则继续由宿主配置负责。

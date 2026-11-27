# 早期开发 API 演进约定

2026-11-03 用户确认：项目仍处于早期开发阶段，不为历史插件 JAR 的二进制兼容牺牲新架构。**当前以最新 SDK 为唯一开发基线，允许有计划的破坏性变更。** 本约定取代历史 API6–11 文档中的“仅兼容增量、旧 JVM 签名长期保留”要求；历史验收记录不回写成当前兼容承诺。

## 当前基线

- `PluginApiLevel.CURRENT = 29`，`MINIMUM = CURRENT`。29 是内部接口代次，不代表产品成熟度或正式版本号。
- 宿主只接受 `api-version=29` 的插件；旧版和未来版均在初始化插件入口前以 `API_MISMATCH` 拒绝，并明确提示匹配 SDK 重编译。
- 同仓内置插件统一编译、打包为当前基线。外部插件同步升级源码/依赖后重新编译，**不能只修改旧 JAR 的 api-version**。已有服务器目录中的旧内置/外部插件也要替换为重新构建的 JAR；启动时自动补齐机制不会覆盖用户现有插件。
- 发行版本号仍是 `0.1.0`，本轮不进行发布命名重整。每次取 SDK 必须同时核对开发基线和具体构建，不只看文件名。

<a id="plugin-languages"></a>

## 插件语言支持（2026-11-10）

- **Kotlin是第一支持语言**：新增官方/推荐插件、主要示例和开发文档优先使用Kotlin；SDK的设计与易用性以Kotlin消费者优先验证。
- **其他JVM语言仍受支持**：Java等语言通过同一公共SDK和JVM契约接入，不因语言不同建立另一套执行、权限或生命周期机制。Kotlin优先不是Kotlin-only，也不是限制插件入口必须由Kotlin编译。
- 外部插件仍是独立项目，SDK以compileOnly/provided依赖；不引入宿主/引擎实现，不把SDK或宿主提供的Kotlin运行库嵌入插件JAR。
- Kotlin与Java作为当前有实际回归的消费者；其它JVM语言的编译器、运行库、打包和类加载方式须满足同一宿主约束，本轮没有逐语言工具链验收。
- 语言迁移不等同于API升级：公共SDK契约未变时保持原API等级；保留语义回归和Java互操作验证，不为了写法简短削弱身份、预算、未知副作用或回执检查。

<a id="plugin-repositories"></a>

## 插件项目的仓库归属（2026-11-08）

- TServer 的源码集成以 `origin/master` 为唯一主线；当前同步结果与短期工作分支见[唯一路线的开发基线](组合式房间重构计划-2026-10-31.md#development-baseline)，历史分支不是新的开发起点。
- **内置插件例外**：继续留在本仓 `plugins/`，与宿主、公共契约、SDK 一起审查、重编和发行。当前内置集合以 [settings.gradle.kts](../settings.gradle.kts) 与 [BuiltinPlugins.defaults](../server-launcher/src/main/kotlin/tserver/launcher/bootstrap/BuiltinPlugins.kt) 为准；不把内置源码拆到外部仓库。
- **所有外部/推荐插件各自独立 Git 插件项目**：独立源码历史、版本、测试和发行；同一项目可含协作模块和多个 JAR。后续建立/补齐项目仓库前先保全现有源码，不按目录名、JAR 名或历史宿主分支猜测成果归属。
- 外部插件只依赖匹配的公共 SDK/已发布契约，不依赖 runtime/headless 或 includeBuild 宿主实现。验收同时记录插件项目提交与 dirty、宿主/SDK 提交或源码指纹、API 代次及 SDK/JAR 散列；`0.1.0` 同名不证明同一构建。
- 外部源码、插件业务数据、Mod、部署配置与宿主分别保全；独立 Git 不自动备份忽略数据。项目迁移/重编仍归既有 G1/G2，不以初始化 Git 或改 api-version 宣称完成。本轮只确认归属，不初始化、迁移、升级或部署外部插件。

## 2026-11-27 API29

自动结束策略新增 `AutomaticEndAction.RECYCLE_WORKER`，宿主只在确实具备受监督 worker 替换能力时把它放入 `AutomaticEndFacts.supportedActions`。业务策略应在结算、持久化或其他恢复数据已经安全后提出该动作；它表示结束当前对局并替换承载房间的 worker，不表示旧 JVM 已经看到新大厅恢复。

`AutomaticEndIntentBlocker.WORKER_BUSY` 表示当前进程仍在处理准入、预留、原生 IO 或房间提交，尚未形成可替换屏障。`AutomaticEndIntentFailure.UNSUPPORTED_ACTION` 表示当前房间组装不具备该能力。收到 `ACCEPTED` 只证明 launcher 已接受替换请求；新 worker 的 PID、端口和大厅就绪必须由 launcher 日志或进程状态验证。旧 API28 插件和 JAR 必须用 API29 SDK 重新编译并成套替换。

## 2026-11-19 API28

连接准入新增跨阶段稳定的 `ConnectionAdmissionFacts.attemptId` 与按策略注册的终态监听。现有 `register(name, policy)` 仍可用于只做准入判断的提供者。选用开局门禁的房间会在官方提交开局前复核门禁采样的大厅事实。接入方式见[连接准入终态](插件开发指南.md#connection-admission-outcomes)。

## 2026-11-12：API24 认证扩展边界整改（本地候选）

新增中立连接声明事实及受控连接声明、认证绑定、入口转移能力；认证与路由消费需要显式授权，组件依赖同样受检。公开转移状态 Redirected 仅表示发包，不冒称目标已接纳。原始输入账号允许为空。移出具体名字密码账号与交互，提供者使用独立项目和匹配 SDK；普通插件不能靠构造身份 DTO 获得认证权。

当前处于[整改计划](2026-11-12-认证与插件扩展边界整改计划.md)的本地实现/验证阶段，未部署，独立消费者与实际验证结果以该记录为准；旧 API21–23 JAR 不混装，不自动迁移账号与资产。

## 2026-11-10：API20

新增显式TaskFallback与ResourceCleanup.closeAll；宿主记录任务异常上下文与堆栈，不改变旧TaskDefinition对错误/超时的默认事件语义。插件0.2.3接入错误兜底、子任务创建回执、停止确认与完整清理。全部恢复/重试/失败传播策略仍属业务。六个内置插件及独立插件按API20重编；旧运行目录不得只替换新插件JAR。见[错误兜底实施与原则复审](2026-11-10-任务错误兜底与插件接入.md)。

## 2026-11-10：API19

新增纯 SDK 小型辅助：TaskDecisions 的进入阶段并安排 effect/timer、保留回投结果的 PluginTasks.reply，以及严格 IoValue 字段读取。没有新增任务运行机制、自动重试或业务终止策略。六个内置插件和独立 test-actions-probe 0.2.2 按 API19 重编；不能放入原 API18 测试服直接替换。使用和验证见[任务 SDK 轻量辅助](2026-11-10-任务SDK轻量辅助与插件接入.md)。

## 2026-11-10：API18

增加 ResourceKeys 的显式资源节名构造与 UnitView.displayName 可选只读投影；不按显示名称猜资源身份，typeKey 仍是类型键。六个内置插件及独立 test-actions-probe 按 API18 SDK 重编。能量任务仅在独立测试插件内，见[测试记录与未验范围](2026-11-10-能量检测任务与测试插件.md)。

## 2026-11-10：API17

新增房间／应用 PluginContext.tasks 与 core.tasks 能力、任务定义／预设／实例契约、父子监督、事件推进和纯 SDK 基础组合器。复用原 IO 租约、100ms 调度及执行截面，不承诺持久工作流或游戏与数据库原子性。六个内置插件同步升级；API16 及更早插件需按 API17 SDK 重编。实施与证据见[任务框架首版](2026-11-10-任务框架审查与首版实施.md)。

## 2026-11-10：API16（前序工作区成果）

新增玩家全局／指定单位局部资源读取与有界不可变快照，沿原读写核心接入。API17 保留该成果，不重复实现；历史测试证据见[资源查询记录](2026-11-10-玩家与指定单位资源查询API.md)。

## 2026-11-09：API15

底层客户端主动行动准入改用有界不可变规则表，普通行动/取消/waypoint 行动统一解码；新增 `PluginGameplay.readActionRules()`、只读快照与 DEBUG `unit rules`。同一表区分宿主允许提交与客户端封锁；规则运行中冻结，业务插件无规则写权限。仅拦主动客户端输入，不追踪 alsoTriggerAction、AI 或 Mod 自动触发，不改官方行动队列语义。内置插件与测试探针按当前 SDK 重编译，旧 API14 在初始化前拒绝。使用与边界见[行动准入规则](单位读写插件API.md#direct-client-action-rules)。本段不是完整回归或客户端联机一致性验收声明。

## 2026-11-04：API14

管理员能力补足：公共大厅设置/规则/事前策略增加 revealedMap、roomLocked、unitCap；AutomationSnapshot 和房间诊断增加相关联的启动尝试事实。Java消费者按新构造器迁移，内置插件同包重编译。旧API13拒绝初始化，不增加旧JVM构造桥。设计、实际状态和验收见[管理救急与公共能力补足](2026-11-04-管理救急与公共能力补足.md)。

## 2026-11-04：API13（前轮记录）

新增变化驱动观察与显式安全唤醒，公开不可变编队模式/纯规划器；同仓插件和 SDK 消费者同步升级。内置固定分队插件改用协调计划及变化订阅，支持四预设和严格自定义人数。实现及验证见[本轮说明](2026-11-04-编队模式与事件驱动.md)。

以下 API12 内容是 2026-11-03 的历史迁移及验证记录，不是 API13 的测试数量。

## API12 做了什么

1. `AutomationSnapshot(scope, players, controller, syncPending)` 使用普通四字段 data class。同步数参加 equality/hashCode/copy/component4；负数构造与 copy 都拒绝。
2. 删除 `AutomationSnapshot` 的旧两/三字段 JVM 构造器、copy 桥和非主构造事实存储；不再为旧默认参数掩码保留分叉。
3. 删除 `RoomViewSnapshot` 仅为旧版本保留的六参数 JVM 构造桥；当前七字段构造器仍保留 Kotlin 合理默认值。
4. 快照复制件保留所有数据，但**仍不具备原始回调快照的操作权限**；原始身份、scope/generation、执行期同步数和最终 StartAdmissionGuard 校验不变。
5. 冻结旧插件的成功兼容测试改为“当前 SDK 独立 Java 编译 → 真正插件加载器/宿主 → 功能断言”。历史 JAR 只用于验证旧基线在加载前被拒绝，不改描述符伪装升级。
6. 内置插件、运行探针、发行验包和文档统一当前基线。

## 以后怎么改

- 优先让公共模型、命名、能力边界和执行语义清楚；直接迁移全部已知调用者。不要为了兼容增加 legacyCopy、平行构造器、重复状态或双执行流程。
- 有意改变 JVM/源码/语义契约时，在同一个改动中更新基线、内置插件、示例、测试和说明；不要静默复用旧 API 代次造成运行期 NoSuchMethodError。
- `checkKotlinAbi` **保留**：它检测未审查的接口漂移，不代表永远禁止破坏性变更。先审查 API 差异，再用 `updateKotlinAbi` 记录有意改变，最后检查和回归。
- 正向验收覆盖当前 SDK 的真实独立消费者，而非重新编译旧夹具却声称旧二进制兼容。
- 版本协商、Unsupported/能力探测、策略授权、事实时效和运行状态门控不是同一问题：后几项继续保留，因为不同后端/房间确实有不同能力与状态。
- 网络游戏协议、TXJS Direct v1/v2、Mod 内容、配置/数据库/存档迁移不是本轮删除对象。是否破坏这些外部契约需另行明确范围，不能因“不兼容旧插件 API”一并删除。
- 不为了清理旧名称而一次性重写无关子系统。仍在使用的过渡接口按相应功能任务迁移，避免把本轮扩大成整仓重构。

## API12 历史验证

以下为 API12 实施轮的本地验证，不是 2026-11-08 Git 基线同步的测试结果：

- 全量 `test checkKotlinAbi pluginSdk :server-launcher:installDist distZip` 通过，JUnit **1816 项，0 失败/错误，1 项既有 Windows symlink 条件跳过**。
- Launcher 携带官方 fixture 单独强制重跑：Direct 普通连接与显式测试 Mod 两个隔离真实引擎测试均通过；本轮不声称实战重 Mod 或 PC/Android 安装验收。
- Python 发行/基线/探针取值 **28/28**，最终判定 **5/5**；支持 `MINIMUM=CURRENT`，旧候选清单不被重新标为当前代次。
- 当前 SDK 独立 Java 编译的四组策略/准入/大厅 writer/执行回执消费者仍通过原宿主功能断言；两个 Java 官方探针只用分发 SDK 编译成功。
- 发行 ZIP 六个内置插件全部声明当前 API12；本地 installDist 按既有规则保留的旧外部插件未被删除或伪装升级，它们需要另行源码重编译。
- ABI 差异已审查：本轮有意删除 snapshot/RoomView 旧桥并改为新数据契约，不把更新 dump 说成向后兼容。
- 新版本全量首轮发现管理插件测试仍硬编码 API8，已改为校验 CURRENT 并重跑通过；未改变功能断言。
- 实现后独立只读复核未发现阻塞项：加载前基线拒绝、快照操作权限、当前插件等级及探针 metadata 对齐均保持。

证据位于 `.testlab/api12-current-baseline-20261103/`，不随发行包打包。

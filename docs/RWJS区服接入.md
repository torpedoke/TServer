# RWJS 测试区服接入

这份说明适用于使用官方 1.15 引擎的独立 TServer 房间。普通房间可继续使用原有启动方式。提供 RWJS 整包下载只需要配置内容；接入开放平台的节点再安装身份插件。

## 三个接口及责任

| 接口 | 提供者与消费者 | 作用和失败处理 |
| --- | --- | --- |
| 准备清单与游戏端口 Direct v4 | 制包工具输出 schema 1 的 `prepared.json`。宿主验证原包与实际加载的模组，通过游戏 TCP 端口提供清单、下载、预约与就绪回执。 | 有必需内容的房间仅接受该修订的入房流程。更新包后重新准备并启动。 |
| 区服心跳 | Maker 插件使用区服密钥向平台发心跳。扩展服通过 `directGamePort` 从本机游戏端口取得已就绪的版本摘要。 | 平台将节点报告与已发布版本核对。诊断时分别看本地清单是否 ready、节点是否续约以及平台是否认可该版本。 |
| 房间 UAS 核验 | 客户端通过当前游戏连接与插件交换挑战和证明。插件向平台兑换结果并维护房间成员信息，兼容客户端按核验结果解析外观。 | 核验失败时不能据此分配已核验身份。TS 的本地账号、准入提供者与资产结算继续使用各自的授权流程。 |

Direct 协议由 Maker 的 TServer PR #55 引入。平台 URL、区服密钥、UAS 请求和玩家外观目录由可选插件或制包工具管理。插件使用现有 API 27。客户端负责整包安装、退出后的内容恢复和房间美术渲染。

## 准备发行包

从 Maker 的 Linux 测试包取出 `rwjs-tserver-test/tserver/plugins/rwjs-uas-identity.jar`。使用本仓库构建普通发行版和可选附加包。

```sh
./gradlew :server-launcher:distZip :server-launcher:rwjsAddonZip -PrwjsIdentityJar=/path/to/rwjs-uas-identity.jar
```

两个 ZIP 位于 `server-launcher/build/distributions/`。将 `tserver.zip` 解压后，在含 `bin/` 的 TServer 目录解压 `tserver-rwjs-addon.zip`。使用外置 `TSERVER_HOME` 时，将附加包的 `plugins/` 放入该实例的 `TSERVER_HOME`。每个区服使用自己的节点配置。

本次核对的插件 JAR SHA-256 为 `034244bcbbbb4ebdb6667469b1999928283e2a86035516d7606b376ea1c7b7ff`。构建输入由打包者选择，报告问题时记录实际制品摘要。

## 沿用 Maker 的 Linux 启动命令

开放平台节点可直接使用 Maker 随包的启动器。它会按节点的 `gameAppId` 读取平台目录，检查 `serverId` 属于该游戏，并比对该游戏当前要求的整包。准备一个新目录，按下列顺序组装，各区服使用独立目录。

1. 从 Maker 压缩包的 `rwjs-tserver-test/` 下取出 `java/`、`start.py`、`start.sh` 和 `server.properties.example`，保留原执行权限。
2. 在新目录中解压本仓生成的 `tserver.zip`，再到 `tserver/` 内解压 `tserver-rwjs-addon.zip`。回到与 `start.py` 同级的新目录，运行 `install -Dm644 tserver/tools/expansion-tools/game_expansion.py tools/game_expansion.py`，让该启动器使用本版的缓存校验和恢复逻辑。
3. 从区服卡片取得 `zone.properties`，在新目录运行下面的命令。普通节点省略 `--expansion`。先加 `--check` 可只准备并校验，正式启动时去掉该参数。

```sh
./start.sh --engine-dir /srv/engine/official115 --node-config /srv/private/zone.properties --port 5123 --expansion /srv/packages/game.zip
```

## 使用独立 TS 安装目录

已有启动编排的服主可以直接配置 TS。下面的通用整包脚本按 ZIP 的网游 ID 校验发布信息；节点与网游的归属由外部编排核对。需要启动前核对两者时使用上面的 Maker 启动器。

1. 从测试开放平台的目标网游、目标区服取得接入配置，按 UTF-8 保存到 `plugins/rwjs-uas-identity/uas-identity.properties`。其中包括 `openPlatformUrl`、`gameAppId`、`serverId` 和 `serverSecret`。只有区服进程需要读取该文件。
2. 扩展服在该文件配置 `directGamePort`，取值为 TS 本机实际监听的游戏 TCP 端口。将 `config/server.properties` 的 `server.port` 与之对齐，并启用 `mods.sync.enabled=true`。游戏端口支持 Direct v4；是否提供旧 HTTP 同步由 `mods.sync.http.enabled` 控制。
3. 依赖平台插件的区服将 `rwjs-uas-identity` 加入 `plugins.required`，保留已有必需插件。为区服配置官方引擎目录 `TSERVER_GAME_DIR`。无扩展包的节点直接用 `bin/tserver` 启动。
4. 扩展服在平台发布目标版本，将同次制包生成的 ZIP 放到区服，用 Python 3.11+ 的准备工具启动。下面假定独立实例及启动器均在 `/srv/tserver`。在平台配置选用目标网游的扩展包和节点凭据。

```sh
sh /srv/tserver/tools/expansion-tools/start-with-expansion.sh /srv/tserver /srv/packages/game.zip https://topenapi.xn--rhqr8xvr4ahqsgka.com
```

Windows 使用同目录的 `start-with-expansion.ps1`，显式传入 `-Archive`、`-ServerHome` 和 `-PlatformUrl`。这两个启动脚本均从实例目录的 `bin/` 启动。如果程序与实例分开安装，可显式指定两条路径。例如：

```sh
export TSERVER_HOME=/srv/zones/one
export TSERVER_GAME_DIR=/srv/engine/official115
prepared=$(python3 /opt/tserver/tools/expansion-tools/game_expansion.py prepare --archive /srv/packages/game.zip --home "$TSERVER_HOME" --platform-url https://topenapi.xn--rhqr8xvr4ahqsgka.com) || exit 1
export TSERVER_PREPARED_CONTENT="$prepared"
exec /opt/tserver/bin/tserver
```

仅使用 Direct 整包的独立房间可省略准备命令的 `--platform-url` 做离线校验。

## 扩展包预下载地址

网游发布扩展包后，可以单独启动 `serve_expansion.py`，在开放平台的网游卡片填写该进程的公网 TCP 地址。玩法主页使用此端口预下载整包，实际进房沿用已有区服配置和节点凭据。启动命令见随包的 `tools/expansion-tools/README.md`。

## 验收

先在游戏端口核对 ready 清单和实际发布 ZIP 的 SHA-256，再检查节点心跳及平台上的可加入状态。本版插件即使遇到 Direct 尚在准备、房间作用域已变化或读取出错，也可能继续上报 `available=true` 和房间人数，同时省略 `loaded_expansion_sha256`。扩展区服应以已发布摘要匹配作为内容就绪条件。

源码仓库提供两个独立探针，均使用真实插件、官方引擎和本地回环平台。构建 `:server-launcher:installDist` 后运行。下例中的路径由操作者指定。

```sh
python tools/expansion-tools/zone_heartbeat_smoke.py --installation server-launcher/build/install/tserver --engine /srv/engine/official115 --java /opt/jdk21/bin/java --identity-jar /path/to/rwjs-uas-identity.jar
python tools/expansion-tools/uas_identity_smoke.py --installation server-launcher/build/install/tserver --engine /srv/engine/official115 --java /opt/jdk21/bin/java --identity-jar /path/to/rwjs-uas-identity.jar
```

第一个探针核对普通节点、扩展节点和不可用的 Direct 清单；第二个探针通过原生连接观察身份核验、房间名单和离线清理。正式联调还应在兼容客户端确认具体账号的金框或徽章，并从平台确认区服可加入。

源码仓库中的 `docs/TXJS-Direct内容同步协议v4.md` 描述帧布局、旧协议兼容和恢复语义；`tools/expansion-tools/README.md` 说明如何生成发布 JSON 和 ZIP。

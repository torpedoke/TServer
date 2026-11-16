# TXJS Direct 模组同步协议 v1（已实现）

新增 [Direct v2 真实槽位预约](TXJS-Direct模组同步协议v2.md)：当前新客户端与新服务端优先使用 v2，支持同步期间占位、续租、真实注册兑换及开局门控。本文 v1 保留兼容，v1 本身不承诺槽位。

更新：2026-11-02。TServer 与 TXJS 采用 `TXJSMD1\n` 二进制协议，在房间的游戏 TCP 端口使用独立短连接完成入房前同步。旧的分离 HTTP/relaymod 接口继续保留。

## 选择与兼容边界

`外部接口-RWJS模组同步协议v1.md` 的同端口 HTTP 是设计草案，没有实现。当前客户端已经有 Direct 二进制传输、流式缓存和统一加入链，因此采用现有 Direct 协议：无需列表 `mod_sync` 声明，无需额外开放 HTTP 端口，手动 IP、列表直连、收藏和邀请均可使用。中继短码仍由客户端按原流程解析并判断是否可直连。

只复用 TCP 端口号，不复用游戏连接，不增加原版游戏包。普通客户端的字节无损交还官方连接；UDP 全部保留原路径。已识别 Direct 的错误终止本次加入；仅未识别协议的服务器允许客户端回落旧 relaymod 流程。

## 配置

```properties
mods.sync.enabled=true
# 只使用游戏端口 Direct 时可关闭旧 HTTP；不影响 Direct
mods.sync.http.enabled=false
```

默认 `mods.sync.enabled=true`、`mods.sync.http.enabled=true`。HTTP 开启时仍使用原有游戏端口 +2 配置，并提供 `/servers`、旧清单、下载和 Presence。集群 room worker 自动关闭独立 HTTP，保留各自游戏 TCP 端口上的 Direct，避免 worker HTTP 端口冲突。关闭总开关后两种同步均不启用。

仅 `mods.enabled` 中真正加载成功且通过导出校验的私有 Mod 副本进入清单。名称用于展示及模组身份匹配，文件寻址只用 SHA-256，客户端路径不能影响服务端文件路径。服务端默认单 Mod 128 MiB、总计 256 MiB；现有配置最高允许单项 512 MiB、总计 1 GiB，最多 64 个 Mod。客户端另有本地硬上限。

## 帧格式

所有整数为有符号大端：`int32`、`int64`。字符串为 `int32 UTF-8字节数` 紧跟 UTF-8 字节，不是 Java `writeUTF`；字符串最多 64 KiB。SHA-256 为 32 个原始字节。

每个请求新建连接，先发送 ASCII 八字节 `TXJSMD1\n`（十六进制 `54 58 4a 53 4d 44 31 0a`），再发送：

```text
int32 payload_length
int32 kind
byte[payload_length] payload
```

响应不再带前缀，仅发送同构帧，随后关闭连接。`payload_length` 不含前面的长度和类型字段。一条连接仅一个请求和一个响应。

| kind | 类型 | payload |
|---:|---|---|
| 1 | GET_MANIFEST | 空；长度必须为 0 |
| 2 | MANIFEST | 见下 |
| 3 | GET_FILE | `sha256[32] + int64 offset`；长度必须为 40 |
| 4 | ERROR | 一个字符串错误码 |
| 5 | FILE | `int64 total_size + int64 offset + sha256[32] + 剩余文件字节` |

MANIFEST payload 按顺序为：

```text
int32 protocol_version = 1
string game_version = "176"
string scope
string status = "ready"
byte lobby = 当前预入房同步状态（0 或 1）
int64 host_units_checksum
int32 mod_count
重复 mod_count 次：
    string name
    int64 archive_size
    byte[32] sha256
```

`scope` 使用适配器唯一会话 ID 和局次 generation，关房重开或局次改变会使旧上下文失效。清单最大 1 MiB；服务端仅在制品打包完成且已有官方 checksum 时返回 ready。checksum 是官方引擎已刷新至包 110 握手缓存的有符号整数，以 int64 传输。

FILE 的帧长度严格等于 `48 + total_size - offset`。合法 offset 为 `0..total_size`（等于总大小时返回空文件体），支持本次同步内断点续传。客户端必须核对文件大小和完整 SHA-256，通过后才发布至内容寻址缓存。文件只从请求采样时当前 ready 大厅的清单查询；不提供任意哈希缓存的全局下载。非大厅仅可读取清单，GET_FILE 仍返回 NOT_LOBBY；清单不授予游戏准入。lobby 为 false 还可能处于开局、返回或重建过渡，并不证明对局已稳定运行。scope 换代需要重新准备制品和 checksum，期间可能返回 PREPARING，不回退旧清单。并发换代或清理可能使已采样的文件读取失败，客户端须校验并重试；服务端不为每次读取重新计算哈希。

错误码为 `NO_ROOM`、`NOT_LOBBY`、`PREPARING`、`NOT_FOUND`、`BUSY`、`BAD_REQUEST`、`INTERNAL_ERROR`。完整前缀及帧头已识别后，请求/下载队列满会发送 `ERROR(BUSY)`，写入总计最多 1 秒后关闭，不在接收线程发送。客户端按既有有限重试处理文件传输失败。

## 入口和生命周期

官方 `ao.run()` 唯一的 `ServerSocket.accept()` 被内存 ASM 窄接点替换，不改游戏 JAR。TCP 接收、前缀分类、清单控制和下载分别运行在独立线程；分类池 4 线程/32 队列，控制池 2 线程/16 队列，下载池 4 线程/8 队列，等待交给官方的游戏连接队列上限 32。控制池与大文件下载隔离，避免文件占满下载线程后清单探测超时。

分类按字节匹配并支持 TCP 分片：任一字节不匹配就把全部已读字节回放给官方；完整前缀才进入 Direct。空连接 1 秒无字节则交给官方，以保留等待服务器首包的客户端握手；前缀和帧头需在约 2 秒总预算内到达，不完整的 Direct 请求关闭。原版游戏帧以长度整数开头，正常首帧不会命中此文本前缀。

Direct 请求读取超时为 5 秒；输出 60 秒无进展（每 15 秒检查）或单连接累计 30 分钟时主动关闭 socket，也能打断阻塞写。正常慢速下载按实际输出进展续期，失败可按 offset 重试。慢速客户端不占用游戏网络或模拟线程。关房关闭官方监听和入口待处理连接；全服务退出时先回收入口，再由原有 ModSyncService 关闭工作池并清理私有制品。

客户端依次获取清单、复用本地匹配文件、下载缺项、第二次复核清单、普通重载、核对实时 checksum、刷新握手缓存、第三次复核清单和大厅状态，最后连接原版游戏。整个过程尚无游戏连接，也不创建 Presence。原版版本、密码、槽位和 checksum 检查始终保留。

重载前不提前改写原有启用集合。已完成普通重载后，若最终清单复核/开局状态/连接失败，本次加入停止，刚应用的集合保留；不会自动执行第二次重载假装恢复原集合。加载失败和 OOM 继续服从现有 `GameStartSafety` 安全门控，不绕过损坏注册表保护。

此 v1 不预留槽位、不把下载者计入房间人数，也不因 Direct 下载者阻止房主开局。房主可在下载期间开局，此时文件请求返回 `NOT_LOBBY`，清单请求在 ready 时返回 `lobby=false`；现有客户端会停止加入。最终采样和游戏连接之间仍由官方握手处理竞争。占位/开局门控需要后续有令牌的租约协议，不能用昵称或 IP 冒充身份。

## 回归

```powershell
.\gradlew.bat :game-headless:test --tests '*GamePortModSyncIngressTest' :server-launcher:test --tests '*DirectModSyncProtocolTest' --tests '*DirectModSyncEngineTest' --tests '*ModSyncServiceTest' --tests '*ServerConfigurationTest'
```

测试覆盖逐字节前缀、普通字节回放、慢探测不阻塞游戏连接、等待服务端首包、入口关闭取消、真实官方类补丁验证、客户端 v1 字段布局、完整/offset/EOF 下载、非法帧、缺失文件和非大厅/准备中错误。编译和 loopback 测试不能替代桌面及 Android 真机的加载/入房联机验收。

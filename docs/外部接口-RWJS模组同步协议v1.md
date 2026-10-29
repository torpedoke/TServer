# 外部接口：RWJS 模组同步协议 v1（同游戏端口 HTTP）

| 项目 | 内容 |
|---|---|
| 协议名称 | `rwjs-mod-sync` |
| 协议版本 | `1` |
| 传输方式 | `game-port-http` |
| 文档状态 | 外部接口草案 |
| 更新日期 | 2026-10-29 |

本文档定义 RWJS 客户端与游戏服务器之间的模组同步接口。文中的“必须”和“不得”是实现本协议的强制要求；“应”和“建议”表示推荐实现方式。

当前状态：

- 本文是待实现的外部协议草案，不代表 TServer 或 RWJS 已支持这些字段和流程。
- TServer 现有的分离 HTTP 端口和 TXJS relaymod 兼容方案继续有效，见 [Mod 同步与 TXJS 协议兼容](Mod同步与TXJS协议兼容.md)。
- 本协议的目标是让模组数据由目标游戏服务器直接提供，并复用房间已有的游戏 TCP 端口，避免额外同步端口和中继文件流量。

## 1. 协议定位

本协议用于：

- 服务端在房间列表中声明模组同步能力；
- RWJS 在连接游戏前获取、下载并校验房间要求的模组；
- RWJS 在同步和连接前查询房间是否仍可加入、当前槽位及是否已经开始游戏；
- 模组文件直接由目标游戏服务器提供，中继器不承载模组数据；
- 公网服务器只依赖已经开放的游戏 TCP 端口提供同步能力。

首版固定值：

| 项目 | 值 |
|---|---|
| 协议名 | `rwjs-mod-sync` |
| 协议版本 | `1` |
| 传输方式 | `game-port-http` |
| 地址 | 当前房间的游戏主机和游戏 TCP 端口 |
| HTTP | HTTP/1.1，不使用 HTTPS |
| 房间状态 | `GET /api/v1/rooms/{room_key}/status` |
| 清单 | `GET /api/v1/rooms/{room_key}` |
| 文件 | `GET /api/v1/files/{sha256}` |
| 校验 | 文件字节数加 SHA-256 |
| HTTP 连接 | 每次请求使用独立短 TCP 连接 |
| 下载阶段 | 游戏 TCP 连接建立前完成 |
| Presence | 不属于 v1 |
| 断点续传 | 不属于 v1 |

本协议不绑定特定中继器或 TServer。任何服务端只要实现相同的房间声明、同端口 TCP 分流、清单和文件接口，就能与符合本协议的 RWJS 客户端互操作。

## 2. 核心约束

`game-port-http` 不是原版游戏服务器天然具备的能力。服务端必须在游戏 TCP 端口的入口实现协议分流：

1. 游戏端口必须支持 TCP。
2. 服务端能够修改或包住游戏端口入口。
3. 能够区分模组同步 HTTP 请求和原版游戏协议。
4. 分流时预读的字节不得丢失。
5. 文件下载不得阻塞游戏协议和锁步处理线程。

如果原版游戏要求服务器在 `accept` 后立即发送首包，入口必须缓存并恢复原交互时序；否则不得声称兼容本协议。

同端口 HTTP 只复用 TCP 端口号。清单和文件不会写入已经建立的游戏连接，每次 HTTP 请求都建立新的短连接。

## 3. 房间列表声明

房间目录服务的 `/servers` 条目增加可选对象 `mod_sync`：

```json
{
  "server_id": "rwjs-phone-20261028",
  "roomtype": "模组同步",
  "mod_sync": {
    "protocol": "rwjs-mod-sync",
    "version": 1,
    "transport": "game-port-http",
    "room_key": "sid:rwjs-phone-20261028",
    "required": true,
    "capabilities": [
      "room-status"
    ]
  }
}
```

游戏主机和端口继续使用房间条目既有字段，本协议不重复定义。

| 字段 | 类型 | 要求 |
|---|---|---|
| `protocol` | string | 必须为 `rwjs-mod-sync` |
| `version` | number | v1 必须为 `1` |
| `transport` | string | v1 必须为 `game-port-http` |
| `room_key` | string | 当前房间实例的同步标识 |
| `required` | boolean | 为真时，同步失败必须阻止连接游戏 |
| `capabilities` | string[] | 可选能力列表；v1 定义 `room-status` |

`room_key` 长度为 1～128 个字符，只允许：

```text
A-Z a-z 0-9 . _ : -
```

对应正则表达式：

```regex
^[A-Za-z0-9._:-]{1,128}$
```

同一房间实例存续期间，`room_key` 对应的清单必须保持不变。模组集合发生变化时，应结束旧房间实例并使用新的 `room_key`。

没有 `mod_sync` 字段时，客户端不得发送同步请求，直接按普通服务器处理。原有 `required_mod` 可以继续用于展示和旧客户端兼容，下载内容以本协议清单为准。

`capabilities` 中的未知值必须被客户端忽略。声明 `room-status` 后，服务端必须实现本文定义的状态接口；未声明时，客户端不得轮询该接口，只能使用房间列表中的非实时显示数据。

## 4. 游戏端口内部分流

所有模组同步请求发送到：

```text
game_host:game_port
```

服务端入口按新连接的首批字节分流：

```text
新 TCP 连接
    |
    +- 开头匹配 GET /api/v1/
    |       -> 受限的模组同步 HTTP 处理器
    |
    +- 其他数据
            -> 完整交给原版游戏协议
```

分流必须满足：

- 方法名和路径大小写必须精确匹配；
- 已经读取的字节必须无损交还给对应协议；
- 分类完成后不得切换协议；
- HTTP 侧只开放本文件定义的 GET 接口；
- 不得复用管理面路由，也不得暴露管理 token 或状态接口；
- 必须限制首包等待时间、请求行长度和请求头大小；
- 分类失败应按原版游戏协议保守处理，不能把任意连接转发给文件系统。

建议首包分类超时为 3～5 秒，HTTP 请求头上限为 16 KiB。HTTP 服务应使用独立工作线程，不得占用游戏网络、锁步或插件编排线程。

同端口 HTTP 处理器在 v1 中只允许以下接口：

- `GET /api/v1/rooms/{room_key}/status`
- `GET /api/v1/rooms/{room_key}`
- `GET /api/v1/files/{sha256}`

## 5. 获取清单

### 5.1 请求

```http
GET /api/v1/rooms/sid%3Arwjs-phone-20261028 HTTP/1.1
Host: 203.0.113.10:5123
Accept: application/json
Connection: close
```

抽象路径：

```text
GET /api/v1/rooms/{room_key}
```

`room_key` 必须作为单个 URL 路径段使用 UTF-8 百分号编码。IPv6 主机在 `Host` 头中必须使用 `[address]:port` 形式。

客户端不得：

- 改用其他端口；
- 向已经建立的游戏连接写入 HTTP 数据；
- 一次连接流水线发送多个 HTTP 请求；
- 跟随跨源重定向。

### 5.2 成功响应

清单仅在服务端已经生成完当前房间的静态文件后返回：

```http
HTTP/1.1 200 OK
Content-Type: application/json; charset=utf-8
Cache-Control: no-store
Connection: close
```

```json
{
  "protocol": "rwjs-mod-sync",
  "version": 1,
  "status": "ready",
  "server_id": "rwjs-phone-20261028",
  "room_key": "sid:rwjs-phone-20261028",
  "game_version": 176,
  "host_units_checksum": 123456789,
  "mods": [
    {
      "name": "TServer Hidden Helper Mod",
      "size": 1440,
      "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    }
  ]
}
```

| 字段 | 要求 |
|---|---|
| `protocol` | 必须为 `rwjs-mod-sync` |
| `version` | 必须为 `1` |
| `status` | 本响应必须为 `ready` |
| `server_id` | 必须与房间条目一致 |
| `room_key` | 必须与请求一致 |
| `game_version` | 清单对应的游戏版本 |
| `host_units_checksum` | 可选；存在时必须为整数，供客户端核对单位表 |
| `mods` | 本房间要求的完整模组数组 |
| `mods[].name` | 非空名称，同一清单内不得重复 |
| `mods[].size` | 模组归档的准确字节数，必须为非负整数 |
| `mods[].sha256` | 64 位小写十六进制 SHA-256 |

`mods` 可以为空数组。v1 不定义可选模组、依赖关系或自定义加载顺序，这些继续沿用 RWJS 现有规则。

清单正在生成时，服务端应返回 `503`，并可带 `Retry-After`。不得用 `200 status=preparing` 代替错误响应，避免客户端误把未完成清单加入缓存。

### 5.3 客户端校验

只有以下条件全部满足，客户端才能使用该清单：

1. HTTP 状态为 `200`；
2. `Content-Type` 为 JSON；
3. 响应体是合法 JSON，且不超过 1 MiB；
4. 协议名和版本正确；
5. `status` 为 `ready`；
6. `server_id`、`room_key` 与房间条目一致；
7. `game_version` 与客户端兼容；
8. 模组数组结构完整且名称唯一；
9. 所有大小和 SHA-256 格式合法；
10. 模组数量、单文件大小和累计大小未超过本地硬上限。

建议客户端默认限制：

| 项目 | 默认值 |
|---|---:|
| 清单大小 | 1 MiB |
| 模组数量 | 256 |
| 单模组大小 | 128 MiB |
| 总模组大小 | 256 MiB |

服务端响应不得修改这些本地硬上限。

## 6. 查询房间状态

声明 `room-status` 能力后，客户端可以在等待、下载以及最终连接游戏之前查询房间是否仍然可加入。

### 6.1 请求

```http
GET /api/v1/rooms/sid%3Arwjs-phone-20261028/status HTTP/1.1
Host: 203.0.113.10:5123
Accept: application/json
Connection: close
```

抽象路径：

```text
GET /api/v1/rooms/{room_key}/status
```

该接口只返回聚合状态，不得返回玩家名称、账号、IP、Mod 文件或其他敏感信息。

### 6.2 成功响应

```http
HTTP/1.1 200 OK
Content-Type: application/json; charset=utf-8
Cache-Control: no-cache
ETag: "room-revision-17"
Connection: close
```

```json
{
  "protocol": "rwjs-mod-sync",
  "version": 1,
  "server_id": "rwjs-phone-20261028",
  "room_key": "sid:rwjs-phone-20261028",
  "game_version": 176,
  "room": {
    "phase": "lobby",
    "joinable": true,
    "join_block_reason": "none",
    "occupied_slots": 8,
    "slot_limit": 10,
    "password_required": false
  },
  "revision": 17,
  "retry_after_ms": 3000
}
```

| 字段 | 要求 |
|---|---|
| `protocol` | 必须为 `rwjs-mod-sync` |
| `version` | 必须为 `1` |
| `server_id` | 必须与房间条目一致 |
| `room_key` | 必须与请求一致 |
| `game_version` | 当前房间游戏版本 |
| `room.phase` | `lobby`、`starting`、`playing`、`closing` 或 `closed` |
| `room.joinable` | 服务端计算的最终可加入判断 |
| `room.join_block_reason` | `none`、`full`、`started`、`locked`、`closed` 或 `unavailable` |
| `room.occupied_slots` | 当前占用的非观战玩家槽位，包含 AI 和已保留槽位 |
| `room.slot_limit` | 该房间可加入的非观战玩家槽位上限 |
| `room.password_required` | 加入时是否需要密码；不代表当前不可加入 |
| `revision` | 房间状态变化时递增的整数；同一 revision 的聚合语义必须稳定 |
| `retry_after_ms` | 建议再次轮询的间隔 |

`occupied_slots` 和 `slot_limit` 用于展示类似 `8/10` 的占用量，但不能替代 `joinable`。AI、保留槽位、锁房、密码和对局阶段都可能使客户端自行判断的结果与实际不一致，客户端必须以服务端的 `joinable` 为最终依据。

服务端应支持 `If-None-Match`。状态未变化时可以返回 `304 Not Modified`，不返回响应体。

### 6.3 客户端校验

客户端只有满足以下条件时才能使用状态响应：

1. HTTP 状态为 `200`；
2. `Content-Type` 为 JSON，响应体不超过 64 KiB；
3. `protocol`、`version`、`server_id`、`room_key` 和 `game_version` 与当前房间上下文一致；
4. `room.phase` 和 `room.join_block_reason` 是已定义枚举值；
5. `occupied_slots`、`slot_limit` 和 `revision` 是非负整数，且 `occupied_slots <= slot_limit`；
6. `retry_after_ms` 若存在，必须在非负整数范围内。

状态字段无效时不得据此自动等待或连接。客户端应把该响应视为协议错误，并按 `required` 策略处理。

### 6.4 客户端轮询策略

客户端应在以下时间查询状态：

1. 选中房间后、开始大文件下载前；
2. 下载一批文件后、开始下一批文件前；
3. 所有 Mod 已应用后、建立游戏连接前。

建议策略：

- `room.joinable=true` 时可以继续下载并最终连接；接近满员时，客户端可以展示当前占用并允许用户选择“立即进入”或“继续等待”，由客户端实现决定是否提供阈值；
- `room.phase=lobby` 且 `join_block_reason=full` 时，显示 `slot_limit/slot_limit` 或当前占用，让用户选择继续等待或取消；
- `room.phase=starting` 或 `playing` 时，显示“游戏已开始”，默认暂停自动连接，由用户选择等待下一局或取消；
- `room.phase=closing` 或 `closed` 时，立即停止等待和加入；
- `retry_after_ms` 建议限制在 1～10 秒；服务端未提供时默认每 3～5 秒查询一次；
- 网络错误或 `5xx` 使用指数退避，建议为 5、10、20、30 秒封顶；
- 用户点击取消后立即停止轮询、取消尚未开始的下载并中止本次加入。

等待期间已经完成并校验成功的文件应保留在内容寻址缓存中。v1 不支持单个文件断点续传；因此进入等待时不应无必要中断正在传输的当前文件，只需在写入下一批文件前暂停。房间重新出现空位时，从尚未完成校验的文件继续。

最终状态检查与游戏连接之间仍可能发生竞争。服务端和游戏协议必须继续执行真实的满员、锁房、阶段、密码和版本检查；客户端也必须正确处理正常的连接拒绝。

## 7. 下载文件

### 7.1 请求

```http
GET /api/v1/files/0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef HTTP/1.1
Host: 203.0.113.10:5123
Accept: application/octet-stream
Connection: close
```

抽象路径：

```text
GET /api/v1/files/{sha256}
```

客户端只能请求本次已通过校验的清单中出现的 SHA-256。该接口不得被用于读取任意路径。

### 7.2 成功响应

```http
HTTP/1.1 200 OK
Content-Type: application/octet-stream
Content-Length: 1440
Connection: close
```

v1 要求返回准确的 `Content-Length`，不使用 `Transfer-Encoding: chunked`。响应体必须与现有 `.rwmod` 归档的实际字节完全一致。

### 7.3 客户端处理

客户端必须：

1. 下载到隔离的临时文件；
2. 检查 HTTP 大小、实际接收字节数和清单 `size` 三者一致；
3. 对实际内容重新计算 SHA-256；
4. 校验结果与清单完全一致；
5. 通过后才原子转换为正式缓存文件；
6. 失败时删除或隔离临时文件。

本地已经存在相同 SHA-256 且通过校验的文件时，可以跳过下载。整批模组必须全部下载、校验并启用成功后才能连接游戏；不得只启用其中一部分。

## 8. 连接前同步流程

v1 在建立游戏 TCP 连接前完成模组同步：

```text
读取 /servers 房间条目
        |
        +- 没有 mod_sync
        |       -> 直接执行普通游戏连接
        |
        +- 存在 mod_sync
                |
                +- 校验 room_key、协议和版本
                +- 查询 room-status，等待可加入或由用户取消
                +- 从 game_host:game_port 获取清单
                +- 下载缺失文件并逐个校验
                +- 整批启用 Mod 并完成本地重载
                +- 可选核对 host_units_checksum
                +- 再次查询 room-status
                +- 建立游戏 TCP 连接
```

这个顺序用于保持 v1 最小：

- 不需要 Presence；
- 不需要服务器临时放行错误的单位校验和；
- 不需要识别“尚未完成同步的连接”；
- 不需要扩大开局门控的协议面。

如果任一必需步骤失败，`required=true` 的房间不得继续连接。`required=false` 的普通连接策略由客户端现有设置决定，但任何未通过校验的文件都不得加载。

## 9. 单次加入上下文

从列表加入时，RWJS 必须为本次加入保存：

| 字段 | 来源 |
|---|---|
| `server_id` | 房间条目 |
| `game_host` | 房间游戏地址 |
| `game_port` | 房间游戏端口 |
| `room_key` | `mod_sync.room_key` |
| `required` | `mod_sync.required` |
| `capabilities` | `mod_sync.capabilities` |
| `manifest` | 本次通过校验的清单快照 |

本次加入期间不得：

- 读取全局 `modSyncApiUrls` 替代房间地址；
- 混用其他房间的清单；
- 用旧响应替代本次清单；
- 同步到房间声明的游戏地址之外的来源。

每次重新进房都必须重新获取清单。房间实例变化或 `room_key` 变化时，旧清单立即失效。

## 10. 错误与回退

| 情况 | 客户端处理 |
|---|---|
| 房间条目没有 `mod_sync` | 普通连接，不发送同步请求 |
| `mod_sync` 字段无效 | 按协议错误处理，不启用同步 |
| `200` 且清单有效 | 进入下载和连接前同步 |
| `200` 且房间状态有效 | 按 `joinable`、`phase` 和用户选择决定等待或继续 |
| `304` | 使用最近一次通过校验的状态，并按本地轮询策略再次查询 |
| `400` | 请求或 `room_key` 无效，停止 |
| `401/403` | 提示授权失败，不自动绕过 |
| `404` | 房间或文件不存在；清单阶段可刷新房间列表一次 |
| `410` | 房间实例失效，重新获取列表 |
| `426` | 协议版本不兼容，提示升级 |
| `429` | 按 `Retry-After` 或本地退避策略有限重试 |
| `503` | 清单尚未完成或暂时不可用，有限重试 |
| 其他 `5xx`、超时、连接失败 | 有限重试后判定同步失败 |
| JSON 或字段无效 | 按协议错误处理，不启用同步 |
| 文件大小或 SHA-256 不一致 | 本批同步失败，不启用任何新文件 |

当 `required=true` 时，任何同步失败都必须阻止游戏连接。客户端不得静默省略 `mod_sync` 后按原版服务器进入。

v1 不要求统一错误 JSON；客户端按 HTTP 状态码和响应头处理。服务端可以返回纯文本或 JSON 诊断信息，但客户端不得依赖其内容。

## 11. 部署与兼容

管理员只需要保证游戏 TCP 地址和端口可访问，并将该端口前的入口配置为支持协议分流。UDP 游戏端口保持不变。

如果游戏服务器只开放 UDP，则不能使用本协议。相同数字端口但缺少 TCP 监听也不能工作。

直接输入 IP 且没有房间条目时，v1 无法获得 `room_key`，客户端应按普通服务器处理。任意直连 IP 的自动发现留给后续版本。

首版不包含：

- 独立同步端口；
- 游戏端口加固定偏移；
- HTTPS 或服务端身份认证；
- NAT 检测和穿透；
- `/.well-known` 或 `/health` 预探测；
- 多候选同步地址；
- Presence；
- 断点续传；
- 下载限速协商；
- 在已经建立的游戏连接内传输模组。

## 12. 安全边界

v1 使用明文 HTTP，不提供保密性、服务器身份认证或防中间人能力。SHA-256 只能确认文件与本次清单一致；能够同时篡改清单和文件的中间人可以替换二者。

服务端应实施以下限制：

- 只暴露状态、清单和内容寻址文件三个只读 GET 接口；
- 拒绝目录穿越、任意路径和未登记 SHA-256；
- 限制请求头、清单大小和请求频率；
- 为文件发送设置独立并发上限；
- 游戏协议与 HTTP 分流共享端口时，防止慢连接占满入口；
- 不在 HTTP 响应中暴露管理 token、玩家身份或其他房间信息。

## 13. 互操作验收门槛

服务端至少需要通过：

1. 房间列表包含合法 `mod_sync`；
2. 同端口可同时完成原版 TCP 游戏连接和 HTTP 清单请求；
3. 预读字节在游戏分流中不丢失、不重复、不重排；
4. HTTP 请求头、首包超时和并发均受限；
5. 清单 ready 前返回 `503`，ready 后内容稳定；
6. 文件 `Content-Length`、大小和 SHA-256 正确；
7. 房间状态正确区分 `lobby`、满员、开始中、游戏中、关闭和不可用；
8. 房间状态不泄露玩家身份，并支持并发轮询预算；
9. 未登记哈希和路径穿越请求被拒绝；
10. 大文件下载期间游戏连接、聊天和锁步不受阻塞；
11. 公网 NAT 场景只需映射游戏 TCP 端口；
12. `required=true` 时，清单、下载或校验失败均不会进入游戏。

客户端至少需要通过：

1. 无 `mod_sync` 时不发起探测；
2. 协议或版本不认识时拒绝同步；
3. 跨源重定向、超限响应和重复模组名被拒绝；
4. 缺模时在任何文件启用前完成整批下载与校验；
5. 校验失败时保留原 Mod 集合，不加载半套模组；
6. 同步成功后按清单启用 Mod 再连接游戏；
7. 在下载前、下载批次之间和连接前查询房间状态；
8. 满员或游戏开始时允许用户等待下一局或取消；
9. 取消后停止轮询和后续下载，不建立游戏连接；
10. 网络中断、服务端超时和非法响应有明确错误提示；
11. 每次重新进房都重新获取清单和房间状态。

## 14. 版本演进

v1 的兼容判断以 `protocol + version + transport` 作为整体能力标识。任何改变字段语义、连接顺序或错误处理的行为都必须提升 `version`。

以下能力适合后续版本独立扩展：

- Presence 和进房后下载；
- 断点续传；
- 下载并发和限速协商；
- HTTPS 与服务端签名；
- 可选模组和依赖关系；
- 任意直连 IP 的能力发现；
- 在现有游戏连接内复用的二进制通道。

后续版本不得改变 v1 已定义字段的含义，也不得让旧客户端把未知版本当作普通房间静默进入。

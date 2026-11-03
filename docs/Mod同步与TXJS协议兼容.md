# Mod 同步与 TXJS 协议兼容

Direct 新版见 [v2 真实槽位预约](TXJS-Direct模组同步协议v2.md)，使用独立 `TXJSMD2\n` 前缀。旧 v1/HTTP 兼容方案没有 v2 的同步占位保证。

2026-11-02：TServer 已增加 [TXJS Direct 模组同步协议 v1](TXJS-Direct模组同步协议v1.md)，在游戏 TCP 端口用独立二进制短连接完成入房前同步。当前 TXJS 客户端优先使用 Direct，手动 IP 也能发现；本文下面仍描述旧客户端的分离 HTTP 兼容方式。`mods.sync.http.enabled=false` 可只保留 Direct，同时关闭本文的 `/servers`、诊断及其余 HTTP 接口。

TServer 现在直接提供 TXJS 已有的 **relaymod HTTP 协议**，不需要修改 TXJS 客户端源码。
服务默认开启；客户端只需把现有的房间列表地址和 Mod 同步地址指向 TServer。

> 同端口 HTTP 设计另见 [外部接口：RWJS 模组同步协议 v1](外部接口-RWJS模组同步协议v1.md)。
> 该文件目前是草案，尚未在 TServer 或 RWJS 中实现；本文描述的分离 HTTP 端口方案仍是当前实现。

## 配置

`config/server.properties`：

```properties
# 默认开启；无启用的 Mod 时也保留列表/诊断端点
mods.sync.enabled=true
mods.sync.bind=0.0.0.0

# 局域网/公网测试必须填客户端能访问到的地址；留空时自动挑选本机非回环 IPv4
mods.sync.advertise_host=192.168.1.2

# HTTP 默认是游戏端口 +2（+1 保留给管理面）
# mods.sync.port=5125

# 固定 server_id，跨重启保持 sid: 不变；留空则每进程生成 UUID
# mods.sync.server_id=

mods.sync.room_name=TServer
mods.sync.public_list=true
```

示例：游戏端口 `15330` → Mod 同步/列表 HTTP `15332`。

## 原版 TXJS 测试配置

在 **未修改** 的 TXJS 中，把这两个已有配置项都改成 TServer 的地址：

```text
roomListApiUrls=http://192.168.1.2:15332
modSyncApiUrls=http://192.168.1.2:15332
```

然后从多人房间列表进入 TServer 房间。客户端会按列表里的 `server_id` 推导
`sid:<server_id>`，再用现有 `ModSyncController.preJoinSync` 查询清单、登记 Presence，
进房后下载并保连接加载 Mod。

> 直接把 `IP:端口` 输入直连框不会触发旧版 TXJS 的模组发现；这是客户端现有
> `ModSyncKeys.forAddress` 的行为，不是 TServer 能单独改变的。必须走列表（或它支持的短码）。

## TServer 实现的协议面

| 方法 | 路径 | 用途 |
|---|---|---|
| GET | `/api/v1/rooms/{key}` | `status / game_version / mods / host_units_checksum` 清单 |
| GET/HEAD | `/api/v1/files/{sha256}` | 内容寻址 ZIP，支持 `Range` |
| PUT | `/api/v1/rooms/{key}/peers/{peer_id}` | `joining / waiting_host / downloading / applying / synced` Presence |
| GET | `/api/v1/rooms/{key}/peers` | 房主 `X-Secret` 全量；加入者 `X-Peer-Secret` 脱敏 |
| DELETE | `/api/v1/rooms/{key}/peers/{peer_id}` | 释放 Presence |
| DELETE | `/api/v1/rooms/{key}/peers` | 房主清空 |
| GET | `/servers` | 最小 RWList 列表，暴露本房间 `server_id` |
| GET | `/servers/room-types`、`/health` | 列表页所需元数据 |
| GET | `/tserver/modsync/status` | 无 secret 的调试状态（房间 key、Mod、Presence） |

没有 `X-TServer-Mod-Sync` 能力头、自定义租约或客户端专用协议；请求头只使用
TXJS 原有的 `X-Secret` / `X-Peer-Secret`。

## 握手与开局

1. TServer 在开房前加载 `mods.enabled` 中的 Mod，并用官方实时
   `com.corrodinggames.rts.game.units.am.bM()` 重算单位表 checksum，写回官方
   `NetworkEngine.z()` 使用的缓存字段。
2. 客户端本地 Mod 不完全一致时，先登记非 `synced` Presence，再发起包 110。
3. TServer 只对“同名 + 同 IP + 非 synced”的 Presence 暂时放行包 110 校验和；
   无 Presence、已 synced、IP 缺失或不符一律保留原版踢人行为。同名同 IP 的多个
   非 synced Presence 无法区分时也拒绝临时放行；一个 Presence 只绑定一条游戏连接。
4. 客户端进房后下载、重载，上传 `synced`；TServer 的开局门控在任何非 synced
   Presence 或已临时放行但尚未同步的游戏连接存在时拒绝开局。Presence 过期或删除
   不会解除该连接的门控，直到相同 Presence 凭原 secret 报告 `synced` 或游戏连接关闭。
5. 这不会关闭完整性检查、不会忽略版本/密码/槽位检查，也不会修改锁步包。

## 测试辅助

- 只传输 `mods.enabled` 中实际加载成功的私有 Mod 副本；未启用或加载失败的 Mod 不会出现在清单。
- 启动日志会打印 HTTP 地址、`room=` 和 `/servers` 地址。
- `GET /tserver/modsync/status` 可直接查看当前阶段、Mod 清单摘要和 Presence 进度。
- 测试时先确认 `mods.sync.advertise_host` 是 DS 能访问的局域网 IP；自动探测可能选到
  VPN/虚拟网卡。
- Presence 45 秒未更新后会清理；已经临时放行的连接仍阻止开局，直到同步完成或断开。
  状态页的 `pending_connections` 可查看这些等待中的连接。
- 清单打包失败后本房间保持 `error` 并停止重复重试。修复 Mod 或配置后需关房重开
  （配置变化需重启），再观察清单状态。

Presence 是协议进度，不是账号认证；同名且同出口 IP 的客户端仍可能伪造进度。
不要把该 HTTP 端口直接暴露在不受信任的公网环境。

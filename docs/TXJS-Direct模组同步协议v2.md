# TXJS Direct 模组同步协议 v2：真实槽位预约

2026-11-02。v2 在 [Direct v1](TXJS-Direct模组同步协议v1.md) 的同游戏 TCP 端口传输上增加预约、续租、释放和真实注册兑换；普通游戏协议、密码、版本、checksum 和锁步包保持原样。

## 版本与帧

每次独立短连接发送八字节 `TXJSMD2\n`（`54 58 4a 53 4d 44 32 0a`），随后仍为大端 `int32 payload_length + int32 kind + payload`；响应没有 magic，完成后关闭连接。完整识别 v2 后的合法错误是权威错误，不能静默改为无预约加入。

kind 1～5 与 v1 相同，v2 MANIFEST 的首字段 `protocol_version=2`。仅不识别 v2 的服务器才可明确回落 v1；v1 不提供预约保障。游戏端口接收器同时保留两个版本，不把 v2 当成 v1。

| kind | 类型 | payload |
|---:|---|---|
| 6 | RESERVE | scope 字符串 + 32 字节随机 token |
| 7 | LEASE | 见下 |
| 8 | RENEW | scope 字符串 + 同一 token[32] |
| 9 | RELEASE | scope 字符串 + 同一 token[32] |
| 10 | RELEASED | 空，payload_length=0 |

字符串仍为 `int32 UTF-8字节数 + 字节`；scope 必须为合法 UTF-8、无控制字符、非空、最多 512 字节。租约请求长度必须恰为 `4 + scope字节数 + 32`，范围 37～548。token 由客户端用安全随机源生成 256 bit，同时充当幂等键和 bearer secret；不是昵称、IP、UUID 字段或账号凭据，不得记录日志。原始 token 只存在连接私有上下文中。

LEASE payload：

```text
string scope
int64 ttlMillis
int64 renewAfterMillis
string state              // reserved / claimed / admitted
int32 occupied
int32 limit
int32 reserved
```

`occupied` 为账本真实已占用加所有尚未完成注册的容量，含 AI、普通握手、handoff 和同步预约；`reserved` 为尚未完成真实注册的同步预约数。两者不能相加，reserved 已包含于 occupied。租约剩余少于 1 秒时返回 `LEASE_EXPIRED`；建议续租间隔是 `min(30000, ttlMillis/3)`。正常 TTL 为 90 秒，最多存活 60 分钟；重复 RESERVE 返回同一份剩余时间，不延长 TTL；只有合法 RENEW 续期。

新增错误码 `ROOM_FULL`、`LEASE_EXPIRED`、`LEASE_INVALID`，沿用 ERROR kind=4 的字符串格式。队列繁忙仍返回 `BUSY`。RELEASE 对已释放、已过期或未知 token 返回相同空 ACK，避免响应丢失后重试造成歧义，也不泄露租约是否存在。scope 不匹配的请求不能修改其他实例的租约。

## 原版握手兑换

客户端先获取 v2 清单，再 RESERVE，成功后才开始模组下载。续租覆盖下载、普通重载和游戏连接建立，不能在本地 TCP connect 成功时停止：此时真实服务端注册尚未完成。

连接原版游戏时，客户端在原版 preregistration query 字段发送：

```text
txjsmd2_<token的64位小写十六进制>
```

服务端从官方 connection.o 读取 query。`txjsmd2_` 前缀交给同步租约账本，其他非空 query 继续按旧 handoff token 处理，空 query 为普通直连。没有新游戏包，也不占用原版指纹/UUID 字段。

真实 beforeRegistration 回调先将预约从 reserved 原子变为 claimed，同连接重复握手幂等，其他连接不能重放同 token。官方版本、checksum、密码、锁房和槽位检查继续执行；只有真实 playerRegistered 回调到达后账本才变成 admitted。客户端应续租或查询直到收到 admitted，再结束等待并显示成功。

admitted 后释放租约不释放游戏连接的实际容量；只有真实断开回调释放。若玩家刚注册即被房主开局，旧 scope 的合法 token 仍可查询 admitted，避免局次 generation 变化使成功确认丢失。

## 唯一容量与开局门控

开局日志里的 `occupied` 是已占用席位数（含 AI），`pending` 是待处理的准入总数。`layer=admission` 的拒绝原因和计数来自同一次检查。`blocker=sync_reserved` 表示有预约尚未被游戏连接认领，`sync_registering` 表示已认领并等待正式注册，`connection_closing` 表示旧连接尚待确认关闭。已经完成注册的连接不再计入它自己的同步预约。多种情况并存时可通过日志里的分类计数核对。对已认领的席位，取消或超时会撤销注册资格，实际关闭确认才释放席位。

`RoomAdmissionLedger` 是唯一容量权威。单服在真实房间创建时建立账本，通过 `StandaloneAdmissionController` 发布后端确认的普通槽位容量；集群 worker 使用原有同一账本，先按配置扩容，再回读实际容量，不允许配置高于引擎已确认容量时继续开放准入。两个模式都保留 API11 deferred registration 和动态容量发布，不在 ModSync 的每轮循环替换账本。同步 RESERVE、普通 claimDirect、handoff reserve/claim、AI 增加在同一锁下竞争最后一个槽位。

独立模式可在 `config/server.properties` 设置 `server.capacity=4`（范围 1–100，修改后重启）。实际准入上限为 `min(server.capacity, 后端确认的普通槽位容量)`；未设置时继续跟随后端容量。后端容量未知、非法或采样失效时仍拒绝新准入，不以配置值冒充后端事实。官方引擎的最小物理数组为 10，因此小于 10 的配置不缩小引擎数组，`settings list` 的物理 `capacity` 和客户端槽位显示也可能仍为 10；直连、同步预约、handoff 和 AI 添加共用的账本按较小逻辑上限执行。后端缩容不踢已接纳连接，回退本修复会失去独立模式的小容量限制。此配置不是自动开局人数；自动开局人数和倒计时仍由插件配置。

AI 增加在真实游戏线程执行，原子预占容量后调用官方添加方法，成功立即记入 existingOccupancy；采样发布使用 occupancy revision，不能用之前的 AI 数覆盖刚发生的添加。真人观战连接在账本中仍保守计为一个普通容量，因此回参战不会新增可抢占的空位；这可能使只含观战者的房间更早显示满员，但不会超卖预约。

兼容房间列表 `/servers` 的 `max_players` 显示账本逻辑上限，`current_players` 显示已占用席位，包含 AI 和已接纳的观战连接，未完成预约单独记账。容量尚未确认或已失鲜时，列表仍保留发现入口，并返回人数和上限为 0、`available` 为 `"0"`，客户端可以在下一轮刷新后重新读到容量。

存在未注册同步预约时，统一 `StartAdmissionGuard.tryBeginStart` 拒绝开局并保留预约；不会像旧短 handoff 那样把同步预约取消后开局，也不在拒绝时遗留 starting 门控。ModSync 不重复 beginStart/endStart。自动开局快照单独携带 syncPending，等待同步期间取消倒计时，归零后重新完整倒计时；同步占位不伪造成已经连接的 AutomationPlayer。API12 中 controller 与 syncPending 都是标准快照字段，复制和相等比较包含全部事实；复制件仍不获得原观察回调权限。旧插件须使用当前 SDK 重编译，不保留旧 JVM 签名桥。

取消或 TTL 到期会立即释放尚未认领的预约。若 token 已交给在途官方握手，取消/到期会使后续 registered 失败；该连接的临时容量一直保留到实际 closed，防止旧握手和新预约同时抢同一真实引擎槽位。客户端取消必须同步中止本次游戏连接。

scope 换代取消旧的未注册预约。所有令牌都绑定 scope；不可把旧响应用于新房间。租约仅提供目标服务器容量保障，不代表身份认证。

单服和 worker 都在实际对局返回大厅后解除开局门控，重新发布准入事实；仍停留大厅的开局准备阶段不会解除门控。宿主周期维护超过十分钟的无连接终态记录，保留有界幂等窗口并避免累计达到记录上限后长期拒绝新预约。

## 验证与边界

```powershell
.\gradlew.bat :server-runtime:test --tests '*SyncAdmissionLedgerTest' --tests '*RoomAdmissionLedgerTest' --tests '*LedgerRegistrationAdmissionTest' :server-launcher:test --tests '*DirectModSync*Test' :game-headless:test --tests '*GamePortModSyncIngressTest' :plugin-auto-start:test
```

已有回归覆盖最后槽位四方竞争、创建重试不续期、显式续租、最大寿命、取消/过期/换代、同 token 并发兑换、真实注册确认、AI 采样竞争、开局门控、返厅恢复、幂等记录回收和自动开局恢复。

`DirectModSyncEngineTest` 在隔离 JVM 和独立临时运行目录内启动真实 Official115Adapter，通过游戏 TCP 端口发送 Direct 请求及原版 160→161→110 注册包；填充真实 AI 后验证最后一个槽位的预约、普通玩家不能抢位、AI 添加被拒、token 持有者成为 admitted、真实断开释放容量，且原版日志保留脱敏 query。2026-11-02 已通过该测试和双方实际客户端/服务端类的跨仓回环；不等于 Android 真机或完整对局验收。

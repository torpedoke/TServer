# 房间诊断 CLI 与管理 API

诊断读取的是 owner 线程已经发布的不可变快照。HTTP、控制台和控制协议的读取均不会采样引擎、执行插件、访问房间锁或等待 room 线程。数据的采集时间和顺序由 `sampledAt`、`sequence` 表示；读取不会重新计算剩余期限。

## 本机控制台

```text
room diagnostics
room help diagnostics
tserver:room diagnostics
```

命令只向本机控制台开放，使用现有 `tserver.host.control` 权限策略。玩家和插件命令来源不可调用。Main 通过应用层 `publishedView.roomDiagnostics()` 提供缓存，而不是直接访问宿主的采集方法。命令先输出本地范围说明，再输出诊断 JSON。

## 管理 Web API

```text
GET /admin/api/v1/room/diagnostics
GET /plugins/tserver-admin/api/v1/room/diagnostics
```

第二条为兼容路径；前缀遵循 admin-panel 的 `web-path=admin`。使用现有 Web 管理鉴权。主体必须具有 `server.read`，宿主也须向插件授予相同能力；请求、授权或插件租约一旦失效，已持有的访问对象也拒绝继续读取。诊断不要求写入权限，也不提交应用操作。

响应顶层字段：

| 字段 | 含义 |
| --- | --- |
| availability | 当前可读范围的 AVAILABLE 或 UNSUPPORTED |
| scope | LOCAL_ONLY；不代表集群完整诊断 |
| remoteAvailability | UNSUPPORTED；跨服务器聚合属于后续 F2 |
| isolatedWorkerAvailability | UNSUPPORTED；部署 supervisor 尚不聚合独立官方 worker 的诊断 |
| rooms | 当前范围内已经发布的房间诊断快照，包括保留的关闭终态 |

房间数据包括实例 RoomRef、状态、采集顺序、配置 desired/applied/digest，以及插件授权、策略注册与选择、最近决策、保护、意图操作、准入计数、呈现槽位等元数据。可空字段显式为 JSON `null`，例如未应用的 `appliedRevision` 或没有被选中的 `provider`。策略错误使用稳定代码；API14新增 startAttempt，包含有界的原始加载错误摘要和重建要求，不返回异常对象/堆栈。

这一路由不返回 token、问题或回答正文、玩家标识，也不借用 status/units 路由进行二次采样。现有前端页面暂未增加诊断卡片；可直接调用该 API。

## 部署控制协议

复用现有鉴权控制端点 `POST /v1/rooms`，发送版本化请求，例如：

```json
{
  "version": 1,
  "requestId": "diagnostics-read-1",
  "op": "room-diagnostics",
  "spec": "entry-0"
}
```

`spec` 可省略，省略时在管理wire聚合本地 PROTOCOL 与独立官方 worker 的已发布诊断。鉴权使用既有管理员控制凭据；coordinator 回调凭据没有该诊断操作权限。读取直接使用应用缓存，不进入 owner 命令队列。成功响应沿用 `version/status/value` 信封，`value` 与 Web API 的诊断 JSON 字段一致。

API14起，指定独立官方 worker 可查询其有新鲜度证明的诊断，也可用固定 `target`（RoomRef）查询；不存在的 spec 返回 NOT_FOUND，旧实例返回 STALE_ROOM。缺失/过期不报AVAILABLE，不跨supervisor自动寻址。管理wire与上面的Web插件typed API范围不同，后者尚未聚合独立worker。完整命令与回执见[后台房间管理员CLI](2026-11-04-后台房间管理员CLI.md)。

## 可用性、终态与重建

以下本地限制特指Web插件typed API；部署管理wire已增加独立worker聚合，并用PARTIAL/UNAVAILABLE明确标记不足。

- 单进程宿主只读取当前 `ApplicationHostedRoom` 的缓存；实现未提供诊断时返回 UNSUPPORTED。
- 部署中没有配置 PROTOCOL 能力时，整个诊断报告为 UNSUPPORTED；支持 PROTOCOL 但尚无已发布实例时，AVAILABLE 与空列表是有效结果。
- PROTOCOL 与独立官方 worker 混合部署时，AVAILABLE 只覆盖本地 PROTOCOL，独立 worker 和远端仍通过上述元数据明确标记为 UNSUPPORTED。
- ENTRY 成功关闭后保留该实例最后的 CLOSED 或 FAILED 快照；清理尚未确认时继续发布待清理状态。终态保留到 slot 被移除或新实例替换，不提供持久化历史。
- 重建使用新的 RoomRef。旧快照保留原实例标识，不能显示成新实例的数据；没有新发布时不编造新实例诊断。

诊断本身不执行配置 reload、恢复、关房或重建操作。

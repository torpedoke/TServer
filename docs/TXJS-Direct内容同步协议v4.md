# TXJS Direct v4：不可变内容工件与准入回执

本轮修改前已同步 origin/master，基线5b8cb9d；公共SDK仍为27。业务准备工具解释ZIP/版本/美术/网游，宿主只接受中立prepared输入、真实加载事实、不可变工件和准入回执。沿用既有唯一准入账本和v3独立会话恢复，不新增容量系统或游戏包号。

## 可选准备输入

`server.properties` 新增 `content.prepared_spec`，也可通过 `TSERVER_PREPARED_CONTENT` 覆盖，默认空，普通房行为不变。相对路径以TSERVER_HOME解析；spec内路径以spec父目录解析，不能逃逸或经过链接。JSON schema1：

```json
{"schema":1,"contentRevision":"完整工件SHA256","modsRoot":"mods","enabledMods":["example"],"mods":[{"id":"example","treeSha256":"实际展开树摘要"}],"artifact":{"path":"content.zip","name":"展示名","mediaType":"提供者定义的媒体类型","version":"1.0.0","size":123,"sha256":"完整工件SHA256"}}
```

启动先核对工件的大小、SHA-256 与全部 Mod 源树，再用准备清单指定的 Mod 集合解析插件依赖、引擎设置、默认返厅策略和诊断。引擎加载后，后台逐房核验实际 `modExports` 的来源和树摘要。第一次发布前，后台把原整包复制到本进程的私有缓存，同时复核字节数和 SHA-256。两项核验均通过后才公布 `ready` 并接受内容预约。

完整下载和断点续传都读取这份快照。在同一进程内重新开房时，服务复用快照，并重新校验该房实际加载的 Mod。服务关闭时释放私有副本。更换已发布的版本需要准备新包并重启。

树摘要包含根目录，按相对POSIX路径UTF8无符号字节排序。每项写类型byte(目录0/文件1)、int32BE路径长度、路径UTF8；文件再写int64BE大小及文件原始内容。该可移植摘要不改变官方适配器原有内部摘要。

首版只支持独立直连房；Entry/Worker/Deployment不能使用本准备入口。独立的非网游、不透明工件消费者也可使用相同spec，宿主不识别AppID、UAS、ZIP清单或美术包schema。

## Wire

Magic `TXJSMD4\n`，大端帧和字符串沿用v1/v2；v1–v3字节格式保持不变。

- MANIFEST为完整v3字段，protocol_version=4；末尾追加string contentRevision。空字符串表示普通Mod模式，无后续。非空时再写string artifactName、string mediaType、string version、int64 size、32byte SHA256。required内容清单的旧mods数组为空，客户端必须走内容来源流程，不能当原版空Mod房。
- 工件仍用GET_FILE(kind3)按SHA256+int64 offset请求，响应FILE(kind5)不变。整包最多1GiB，旧独立Mod仍512MiB；只允许读当前ready登记工件，不能传入路径。
- v4 RESERVE(kind6)为string scope+32byte token+string contentRevision；普通模式传空revision。RENEW/RELEASE/LEASE布局沿用v2。
- CONTENT_READY(kind13)为string scope+32byte token+string revision，成功回原LEASE(kind7)。仅更新本轮预约，不创造席位，重复回执在注册前幂等。客户端必须完成校验、实际内容加载及官方checksum复核后发送。
- v4原版preregistration query为 `txjsmd4_<64hex token>`。required房在enqueue、注册兑换及最终admit检查同一当前revision、协议代次、ready和真实连接，空query、旧query及handoff不能绕过。
- required房的v1/v2/v3请求返回UPGRADE_REQUIRED，旧HTTP `/api/` 返回409 upgrade_required，不下发可单独同步的Mods或接受Presence证明；required房关闭旧的同名/IP checksum豁免。

## 恢复与确认

ISSUE_RESUME(kind11)/RESUME_GRANT(kind12)布局不变，恢复记录从真实admitted预约复制contentRevision。v4清单能力bit0=恢复，bit1=本轮恢复结果查询；v3保持原bit0。

每次恢复生成16byte随机nonce，query为 `txjsmd4r_<64hex secret>_<32hex nonce>`。CHECK_RESUME(kind14)为string当前scope+32byte secret+16byte nonce，成功回原LEASE。只有同nonce的实际原生连接已完成注册才回admitted；pending回claimed，旧在线连接、其他nonce、未知/失效凭据不能冒充成功。该查询不分配席位、不延长恢复资格。原参赛者、冻结槽位、房间/进程/内容修订约束沿用v3；新包/新房/进程使旧凭据失效。

新query前缀已加入原生query日志脱敏。CONTENT_READY是协作客户端的流程回执，不证明恶意改版客户端真的显示了美术；内容一致性仍受原版校验保护。

## 独立扩展包下载端口

独立扩展包工具公布 v4 capability bit2（数值 4）、`lobby=false`、`phase=unavailable`、`hostUnitsChecksum=-1`。`scope` 由扩展包 SHA-256 标识，`serverInstance` 标识本次进程。清单和文件帧沿用 v4。端口仅接受 `GET_MANIFEST` 和当前工件的 `GET_FILE`，关闭无 v4 前缀的连接，拒绝预约、内容就绪和恢复请求。下载由独立流程处理，游戏端口的下载仍跟随大厅状态。

客户端从开放平台的网游详情获取 `expansion_sync_endpoint` 与生效的 `expansion_binding`，对照版本、大小和摘要后下载。进房时以区服清单和实际加载的单位 checksum 为准。

## 验证与边界

独立资源消费者、无准备器、损坏工件和源替换测试位于PreparedContentTest；required准入、取消/换代、nonce恢复位于RequiredContentAdmissionTest；实际Socket帧、offset、v3拒绝及CHECK格式位于DirectModSyncV4ProtocolTest。SDK未改变，原插件无需修改或更改API标签。

独立[扩展包工具](../tools/expansion-tools/README.md)使用 Python 3.11+ 标准库，包含开发指南、制包与准备命令，以及 ZIP 校验测试。使用 `socket_smoke.py` 可以在本地通过官方 1.15 引擎验证真实 Socket 流程，运行时需要显式提供宿主、引擎和 JDK 路径。图形客户端的验收另见实施与验收记录。

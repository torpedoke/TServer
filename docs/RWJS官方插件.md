# RWJS 官方房间插件（API 28）

随 TServer 的标准发行安装目录交付，无需单独选择 ZIP。新房间初始化会补齐缺失的官方 JAR；沿用原插件 ID，因此已有同 ID 的 JAR、现有凭据和显式开关不会被覆盖。升级旧 JAR 需由运维按实例受控替换，不要同时放两份。身份与列表是两个独立开关。

| 用途 | 官方 JAR | 配置开关使用的插件 ID | 插件数据目录内的配置 |
| --- | --- | --- | --- |
| 节点心跳与客户端身份证明 | tserver-rwjs-identity.jar | the-extraction-identity | uas-identity.properties |
| 房间列表心跳 | tserver-rwjs-listing.jar | the-extraction-listing | room-listing.properties |

使用房间已有的插件配置。默认插件集合下，两者均随房间加载；没有各自的有效凭据则不向平台发请求。在 server.properties 中只关闭列表的例子：

```properties
plugins.disabled=the-extraction-listing
```

同时关闭可把两个 ID 以逗号分隔加入现有 disabled 清单；不要覆盖已有条目。恢复时只移除目标 ID。若房间显式限制 plugins.enabled，还需把要启用的 ID 列入该清单；同一项不要同时设为 required 和 disabled。按房间现有配置生效流程重载或重启，不承诺编辑文件即时生效。

区服配置使用 openPlatformUrl/serverId/serverSecret/gameAppId；可选 directGamePort 仅指向同房回环游戏端口。房间列表配置使用 openPlatformUrl/roomId/appKey/appSecret。每房独立配置，放入各自插件 dataDirectory（默认 plugins/插件ID），不进入发行包。列表失败不取消身份租约；停用 identity 会影响依赖它的搜打撤身份功能。为兼容已有游戏，身份查询服务维持原服务 ID、协议与调用授权，官方发行不等于开放访问玩家身份。

身份证明兑换时校验平台短期凭证的有效期。兑换成功后，认证绑定随当前房间实例内的连接保持，查询仍要求节点心跳租约有效。断线、换房间实例、客户端清除或重新证明会撤销旧绑定。兑换超时后也安排平台吊销，迟到回执不能恢复旧连接的认证。

复验：两个 plugin-rwjs 模块的 test、server-launcher 的 BuiltinPluginsTest，以及 tools/expansion-tools/rwjs_official_plugins_smoke.py（--installation、--engine、--java）。后者从全新临时房间目录启动真实引擎，不预装插件 JAR，以两个独立回环平台检验开关。

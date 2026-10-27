# 人满自动开（官方插件）

发行包附带 `plugins/tserver-auto-start.jar`，插件 ID 为 `tserver-auto-start`。
首次启用会生成 UTF-8 配置 `plugins/tserver-auto-start/auto-start.properties`：

```properties
enabled=false
players=10
countdownSeconds=10
```

修改配置后重开房间生效。将 `enabled` 改为 `true` 可让每个新房间自动启用。
`players` 是服主指定的开局人数（2–1000），应按实际可用参战槽位设置；当前接口没有
提供官方槽位容量，因此不会根据地图、最大槽位或在线连接总数猜测“人满”。
`countdownSeconds` 为 0–3600，0 表示达标即请求开局。

只统计在线、明确标记为非 AI、非观战的远程真人参战者。AI、观战、离线缓存和状态未知的
玩家均不计入。人数达到或超过阈值后开始倒计时，提示起始秒数及 5、3、2、1 秒。
人数不足立即取消；达标期间参战名单变化会重新计时，给新加入者完整准备时间。
手动开局、会话/实例/代次变化和返厅均清除旧倒计时，返厅后的达标名单重新计时。

房主或控制台在大厅使用（游戏内加服务器配置的命令前缀，例如 `.autostart on`）：

| 命令 | 效果 |
| --- | --- |
| `autostart` / `autostart status` | 查看启停、人数及倒计时状态 |
| `autostart on` | 当前房间启用或恢复自动开局 |
| `autostart off` | 当前房间关闭，并取消正在进行的倒计时 |
| `autostart cancel` | 取消本轮；参战名单变化、人数跌破阈值或 `on` 后可重新计时 |

命令仅影响当前房间，不改写持久配置。若要完全停用插件，在 `config/server.properties`
的 `plugins.disabled` 中加入 `tserver-auto-start`。

策略独立于搜打撤、账号、登录与结算。玩家无需先注册或登录才能计入人数。
插件通过 `PluginContext.roomAutomation` 订阅宿主会话循环，没有自己的线程、定时器或 sleep。
宿主只提供不可变观察值和受限的开局入口：仅观察回调内可提交，执行前重新校验真实名册、
阶段、代次、实例、插件租约和线程。每个作用域最多接受一次开局；提交成功仍须等待实际阶段确认。
拒绝或执行异常后本名单暂停，不会自动循环重发，房主检查后用 `autostart on` 恢复。

验证：`./gradlew :plugin-auto-start:test :server-runtime:test :server-launcher:test :server-launcher:distZip --offline`

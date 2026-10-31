将插件 jar 放在本目录，重启后加载；插件数据位于 plugins/<id>/。
插件分两类：内置插件随发行包附带并默认启用；推荐插件不一定随包附带，需要自行放入本目录。
内置：tserver-room-commands、tserver-room-messages、tserver-unit-commands、tserver-admin、tserver-auto-start。
内置人满自动开：tserver-auto-start.jar；默认关闭。配置 plugins/tserver-auto-start/auto-start.properties 的 enabled、players、countdownSeconds；房主在大厅用 autostart on/off/cancel/status 管理当前房间。
描述文件 lifecycle 缺省为 room；application 插件常驻应用，关房不会停用。
插件可声明 requires-mods=<mod-id,...>；声明的 Mod 必须全部出现在 mods.enabled 中，否则插件保持停用。
内置 tserver-admin.jar 提供管理面板。HTTP 默认关闭，配置 config/web.properties 后重启生效。
启用 HTTP 必须配置管理员 token（或环境变量 TSERVER_WEB_TOKEN），面板路径为 /admin/index.html。
禁用插件使用 config/server.properties 的 plugins.disabled，多个 ID 以逗号分隔。
内置 tserver-unit-commands.jar 提供 units、unit show、unit action；默认仅控制台在对局内可用。
受控调试房间可配置 debug.allow_room_controller=true 并重启，显式开放给当前在线真人房主。
写入还要求 config/server.properties 的 gameplay.unit_actions 显式登记 Mod 类型/action，重启生效。

将插件 jar 放在本目录，重启后加载；插件数据位于 plugins/<id>/。
描述文件 lifecycle 缺省为 room；application 插件常驻应用，关房不会停用。
内置 tserver-admin.jar 提供管理面板。HTTP 默认关闭，配置 config/web.properties 后重启生效。
启用 HTTP 必须配置管理员 token（或环境变量 TSERVER_WEB_TOKEN），面板路径为 /plugins/tserver-admin/ui/index.html。
禁用插件使用 config/server.properties 的 plugins.disabled，多个 ID 以逗号分隔。

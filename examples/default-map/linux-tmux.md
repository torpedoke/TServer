# Linux / tmux 部署示例

本页演示[默认地图插件](README.md)的手动开发部署，不增加宿主 API 或进程守护功能。先按 README 编译、安装 JAR，并在实际数据根配置 settings writer、`map-ready` 开局 gate 和策略域授权。配置/JAR 更新需要重启进程；修改前备份文件。

## 新建终端会话并传入配置

把下面两个绝对路径换成实际的发行目录和数据根。地图 ID 是数据根 `maps/` 内的完整相对路径；这里不提供地图素材。环境变量必须在新会话执行的命令内部设置，不能依赖 SSH 调用者的临时 `export` 或一个已经启动的 tmux 服务的旧环境。

```sh
tmux new-session -d -s tserver-example /bin/bash -c '
  export TSERVER_HOME="/absolute/path/to/server-home"
  export TSERVER_EXAMPLE_DEFAULT_MAP="中文/深蓝之海(小).tmx"
  cd "/absolute/path/to/tserver" || exit 1
  exec ./bin/tserver
'
tmux attach -t tserver-example
```

需要指定 JDK 时，在上述命令体内额外设置实际 `JAVA_HOME`。命令直接指定 `/bin/bash`，路径与地图参数加引号；若参数本身含单引号，请修改命令的引用或使用自己的启动文件，不将不可信输入拼进 shell 文本。`tmux new-session` 失败时先处理重名会话/路径错误，不自动重复创建。

进入控制台后，按 `Ctrl+B`、松开、再按 `D` 可离开会话，进程继续运行。终端断线不会主动关闭会话；服务器重启或进程崩溃后需人工检查并启动，tmux 不负责自动恢复。

## 确认启动结果

会话存在、端口打开、命令文本出现在终端，分别不能证明地图初始化完成或命令执行成功。对照本次启动的日志和回执检查：

1. 有 `Default map initialization confirmed`，没有之后的初始化阻断日志。不要使用上次启动遗留的确认行判断本次成功。
2. 控制台输入 `settings list 3`，检查 `map=custom:<完整地图ID>`；还可用 `map list custom` 查看目录。
3. 输入 `room diagnostics`，确认 `example-default-map` 为活动插件、settings writer 指向它，`example-default-map:map-ready` 同时为 registered / selected / authorized / active。
4. 通过真实客户端验证地图显示、资源下载、第一个玩家取得房主以及实际开局。服务端 `CONFIRMED` 不代表客户端 ACK 或多人一致性。

首次初始化被拒绝或结果未知时，gate 应继续拒绝开局。修复原因后按正常停服流程重启；不要为了让服务看起来可用而删除 gate，也不要在脚本里循环重发选图命令。

## 发送命令与正常停服

交互控制台直接输入命令即可；非交互发送可用：

```sh
tmux send-keys -t tserver-example -l -- 'room diagnostics' &&
  tmux send-keys -t tserver-example Enter
```

`-l` 将文本按字面输入；只有成功发送后才报告“文本已送入”，执行结果仍以控制台回执为准。会话缺失时保留非零退出码。

停服时在控制台输入 `shutdown`，或用同样方式发送该文本。等待正常退出后，核对 launcher 与引擎子 JVM 已结束、该实例的监听已释放，再新建会话。**tmux 会话消失不等于所有子进程都已退出**；不要在固定等待几秒后无条件拉起下一份实例，也不要用全局 `pkill java` 清理其它服务。停止超时应记录进程状态并停止自动操作，查明原因后再处理。

本项目不随例子提供通用的 tmux 进程监督器。自行封装 `start/stop/restart/status` 时，应追踪该实例进程身份与后代、区分会话存活和初始化状态、传播发送失败，并仅在停服确认成功后重启。开发机上的专用运维脚本和日志不放进插件 JAR。

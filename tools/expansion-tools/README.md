# 网游扩展包工具

Python 3.11+，仅标准库。业务格式及使用边界见[开发指南](开发指南.md)。工具与 TServer 的公共 SDK 无依赖，宿主仅消费中立 prepared spec。

## 图形打包

Windows 双击 `启动打包工具.bat`。也可以在工具目录运行 `python expansion_gui.py`，需要 Python 3.11+ 和 Tkinter。

1. 在开放平台的网游卡片复制网游 ID。将它粘贴到工具，再填写名称和扩展包版本。App Key 和 Secret 仅供服务端调用。
2. 选择必需的美术包文件或美术包目录。可以追加多个模组，支持 `.rwmod`、`.zip` 和模组目录。模组 ID 可修改。
3. 选择输出 ZIP，点击「开始打包」。打包在后台执行，完成后可以打开输出目录、复制发布 JSON 内容或复制 SHA-256。

## 导入与发布

在网游卡片导入 ZIP 同目录的 `.publish.json`，平台登记该网游的内嵌美术包版本。首次上架经管理员审核后，可核对公开绑定并启动区服。扩展包内容变更时使用新的版本号。

已上架的网游导入新版时，当前版本继续生效。将新版 ZIP 准备到区服，在网游卡片发布新版后，再用下方启动命令核对绑定并启动 TServer。确认区服加载新版后即可恢复加入。

## 命令行

```powershell
python game_expansion.py build --game-app-id 11111111-1111-1111-1111-111111111111 --name 示例网游 --version 1.0.0 --mod example=D:/example-mod --theme D:/example-theme.rwtheme --output D:/packages/example-1.0.0.zip
python game_expansion.py prepare --archive D:/packages/example-1.0.0.zip --home D:/test-server --platform-url https://平台根地址
powershell -NoProfile -File start-with-expansion.ps1 -Archive D:/packages/example-1.0.0.zip -ServerHome D:/test-server -PlatformUrl https://平台根地址
python -m unittest -v
```

在 Linux 上从本工具目录启动已安装的 TServer：

```sh
sh start-with-expansion.sh /path/to/tserver /path/to/example-1.0.0.zip https://platform.example.com
```

将示例 UUID 换成网游卡片复制的网游 ID。`--game-app-id` 对应清单里的 `game_app_id`。`build` 同时产生 `.publish.json`，包含美术发布目录和网游 `expansion_binding`。

`prepare` 安全解压、校验全部模组及美术摘要，在 `cache/prepared-content/<ZIP SHA>/` 原子发布内容及 `prepared.json`，标准输出仅为 spec 路径。启动脚本使用 `--platform-url` 核对网游当前公开的扩展包绑定。直接调用 `prepare` 时，离线制包和隔离测试可省略该选项。

启动入口传 `TSERVER_PREPARED_CONTENT` 给宿主；也可手动设置 `server.properties` 的 `content.prepared_spec` 为 spec 路径。相对路径基于 TSERVER_HOME，spec 内路径基于 spec 父目录。修改ZIP不改变运行快照，新版本须停服重准备并启动。失败不会启动普通模组房间。

## 扩展包预下载

发布扩展包后，用 Python 3.11+ 启动独立下载服务。Windows 和 Linux 使用同一命令。

```sh
python serve_expansion.py --archive /path/to/game.zip --home /srv/rwjs-sync --platform-url https://platform.example.com --bind 0.0.0.0 --port 5125
```

在开放平台网游卡片的「扩展包」区域填写「扩展同步服务器」，格式为可从公网访问的 `IP:端口`，IPv6 使用 `[IPv6]:端口`。该端口用于 Direct v4 扩展包下载与断点续传。实际游戏区服继续使用各自的游戏端口。

启动时根据官方平台公开生效的扩展包绑定核验 ZIP，并为本次进程冻结一份下载快照。发布新版后，用同次制包生成的新 ZIP 重启此下载服务，并按原流程更新区服。

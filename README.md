# TServer

TServer 是面向《铁锈战争》1.15 的可扩展服务器框架。官方引擎负责模拟和锁步，TServer 提供房间、准入、插件 API 与进程监督。

## 本地运行与插件开发

从 [GitHub Releases](https://github.com/torpedoke/TServer/releases) 下载服务端 ZIP。安装 JDK 21，把自行准备的官方 PC 1.15 `game-lib.jar`、`assets/` 和 `libs/` 放入解压后的 `tserver/engine/official115/`，或用 `TSERVER_GAME_DIR` 指向对应目录。Windows 运行 `tserver/bin/tserver.bat`，Linux 运行 `tserver/bin/tserver`。

插件开发使用同一发行版的 SDK JAR 作为 `compileOnly` 依赖。源码构建、插件示例和架构说明见[构建约定](docs/构建约定.md)、[插件开发指南](docs/插件开发指南.md)和[文档导航](docs/README.md)。

## 开源授权与闭源使用

TServer 项目代码采用 [Apache License 2.0](LICENSE)，允许个人使用、商业使用、私有修改及在闭源产品中集成。分发 TServer 或其衍生版本时须随附许可证、保留适用的版权和归属声明，并醒目标明修改过的文件。若上游附有 `NOTICE`，还须按许可证第 4 节保留其中适用的声明。Apache-2.0 允许衍生版本保持闭源，具体条款以许可证正文为准。

官方游戏引擎和素材由原权利人授权。第三方依赖适用各自的许可。公开服务端包需要用户自行提供官方引擎资源。

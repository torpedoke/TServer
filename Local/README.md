# 本机第二核心 L4 辅助操作

跨轮次复用的测试知识、排错经验和证据判断方法见 [第二核心读写测试知识](../docs/知识库/第二核心读写测试知识.md)。本目录的流程文件只保留为首轮实验记录，不作为后续测试的唯一固定流程。

PowerShell 7 执行，脚本和文档按 UTF-8 保存。此目录使用本机 `.testlab/l4-client-lab` 实验资产，不是可独立分发的服务端。

## 已确认的目录与地址

- Mod 源：`D:\1Code\RW\TServer\.testlab\l4-client-lab\mod\tserver-l4-probe`
- RWJS：`D:\RWJS\mods\units\tserver-l4-probe`
- 原版：`D:\Rusted Warfare\mods\units\tserver-l4-probe`
- 两个本机客户端都连接 **`127.0.0.1:5123`**。2026-10-26按用户要求将实验服默认端口从15300切回5123。
- 下文15300和旧5123连接失败的描述属于切换前历史记录，以当前启动日志和监听进程为准。

## 命令

在项目根目录执行：

```powershell
pwsh -NoProfile -File .\Local\l4.ps1 status
pwsh -NoProfile -File .\Local\l4.ps1 deploy
pwsh -NoProfile -File .\Local\l4.ps1 start
```

`status` 检查监听端口、两端全部 Mod 文件摘要和原版最近连接地址。`deploy` 先把两端旧 Mod 备份到 `.testlab/l4-client-lab/clients/backups/<时间>/`，再更新文件并校验。更新后在两个客户端重新加载 Mod，必要时重启客户端。

`start` 前台启动隔离实验宿主，默认5123；端口已监听时拒绝重复启动。宿主控制台输入 `status` 查看玩家，输入 `quit` 正常关服。两名真人到齐后再开局；建造者或指挥中心可免费建造 `TSERVER_L4_ACK`。服务端注入路径：`sample` 查看 ID，`select <unitId>` 选中全新单位，再逐项执行 `action1` 至 `action4`；每步核对双端 ACK 和 checksum。客户端手点动作与宿主注入需分轮，避免重复累计。

## 2026-10-26 连接失败定位

原版 `lastrun.log` 在 09:56:01 记录连接 `192.168.1.2:5123`。客户端 `tserverProbe` 校验值 `1550831748` 对应新增建造入口后的 Mod；该远端返回 `669406858`，对应旧版。源文件、两端部署文件及 15300 实验服的运行副本摘要一致，因此本次问题是连接到了旧版服务端。

文件 SHA-256、官方单位配置 checksum、对局逐帧 checksum 是不同的检查。单机 smoke 和文件一致不代表真实双端已验收。双端菜单、开局、回执与连接校验仍需在正确端口继续确认。

## 正常包第一轮进度

首轮记录见 [L4测试流程.md](L4测试流程.md)。2026-10-26 已在两名真实玩家在线时执行四个action：seq=4、op1..4各1；quick resync对象替换后数据保留。两端周期checksum成功计数均从10增至41，脱同步计数0。用户随后确认 RWJS 与原版均显示 TSERVER_L4_ACK 一个、T4_ACK1..4各一个，正常包固定四动作的双端可见回执通过。建造入口、真实重连、负对照与第二轮仍待补。原始证据与结果在 `.testlab/l4-client-lab/reports/buildable-live-20261026/`，不能写作L4全部通过。

"""Generate three isolated manual-test homes and launch scripts; never overwrite an existing home."""
import argparse
import json
import pathlib
import secrets
import shlex
import shutil


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--home", type=pathlib.Path, required=True)
    parser.add_argument("--engine", type=pathlib.Path, required=True)
    parser.add_argument("--public-host", default="127.0.0.1")
    parser.add_argument("--admin-web", action="store_true", help="enable the cluster-aware admin panel on A and B")
    args = parser.parse_args()
    root = pathlib.Path(__file__).resolve().parents[1]
    engine = args.engine.resolve()
    assert (engine / "game-lib.jar").is_file(), "Engine must contain game-lib.jar"
    distribution = root / "server-launcher/build/install/tserver"
    assert (distribution / "bin/tserver.bat").is_file(), "Run :server-launcher:installDist first"
    admin_panel_jar = root / "plugins/admin-panel/build/libs/plugin-admin-panel-0.1.0.jar"
    if args.admin_web:
        assert admin_panel_jar.is_file(), "Run :plugin-admin-panel:jar first"
    home = args.home.resolve()
    home.mkdir(parents=True, exist_ok=False)
    names = ["COORDINATOR_ADMIN_TOKEN", "CLUSTER_A_TOKEN", "CLUSTER_B_TOKEN", "SERVER_A_ADMIN_TOKEN",
             "SERVER_B_ADMIN_TOKEN", "WEB_A_TOKEN", "WEB_B_TOKEN"]
    credentials = {name: secrets.token_hex(32) for name in names}
    for name, sample in [("coordinator", "cluster-coordinator.json"), ("a", "cluster-server-a.json"), ("b", "cluster-server-b.json")]:
        target = home / name
        target.mkdir()
        config = json.loads((root / "docs/examples" / sample).read_text(encoding="utf-8"))
        if name != "coordinator":
            config["publicHost"] = args.public_host
        config_path = target / "deployment.json"
        config_path.write_text(json.dumps(config, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        if args.admin_web and name in {"a", "b"}:
            plugins = target / "plugins"
            plugins.mkdir()
            shutil.copy2(admin_panel_jar, plugins / "tserver-admin.jar")
            web = target / "config"
            web.mkdir()
            port = {"a": 5124, "b": 5125}[name]
            (web / "web.properties").write_text(
                "# Generated for the isolated cluster test home.\n"
                "web.enabled=true\n"
                "web.bind=127.0.0.1\n"
                f"web.port={port}\n"
                f"web.token={credentials[f'WEB_{name.upper()}_TOKEN']}\n"
                "web.plugin_grants.tserver-admin=server.read,room.manage\n",
                encoding="utf-8",
            )
        variable = "TSERVER_COORDINATOR" if name == "coordinator" else "TSERVER_DEPLOYMENT"
        allowed = ["COORDINATOR_ADMIN_TOKEN", "CLUSTER_A_TOKEN", "CLUSTER_B_TOKEN"] if name == "coordinator" else [f"SERVER_{name.upper()}_ADMIN_TOKEN", f"CLUSTER_{name.upper()}_TOKEN"]
        environment = {key: credentials[key] for key in allowed}
        environment.update(TSERVER_HOME=str(target), TSERVER_GAME_DIR=str(engine), **{variable: str(config_path)})
        cmd = ["@echo off", "chcp 65001 >nul", "set TSERVER_COORDINATOR=", "set TSERVER_DEPLOYMENT=",
               'set "JAVA_OPTS=-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8"']
        cmd.extend(f'set "{key}={value}"' for key, value in environment.items())
        cmd.append(f'call "{distribution / "bin/tserver.bat"}"')
        (home / f"start-{name}.cmd").write_text("\r\n".join(cmd) + "\r\n", encoding="utf-8", newline="")
        shell = ["#!/usr/bin/env bash", "set -euo pipefail", "unset TSERVER_COORDINATOR TSERVER_DEPLOYMENT",
                 "export JAVA_OPTS='-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8'"]
        shell.extend(f"export {key}={shlex.quote(value)}" for key, value in environment.items())
        shell.append("exec " + shlex.quote(str(distribution / "bin/tserver")))
        (home / f"start-{name}.sh").write_text("\n".join(shell) + "\n", encoding="utf-8")
    web_note = ("管理面板：A http://127.0.0.1:5124/admin/index.html，"
                "B http://127.0.0.1:5125/admin/index.html。令牌见 control-private.json。\n"
                if args.admin_web else "")
    (home / "README.txt").write_text("分别运行 start-coordinator、start-b、start-a。游戏客户端连接 5123 或 5140。\n"
        + web_note +
        "启动脚本和 control-private.json 包含本次生成的控制凭据；不要提交到仓库。保持三个数据目录不变以测试重启恢复。\n",
        encoding="utf-8")
    private = {
        "coordinator": {"url": "http://127.0.0.1:18090", "token": credentials["COORDINATOR_ADMIN_TOKEN"]},
        "a": {"url": "http://127.0.0.1:18080", "token": credentials["SERVER_A_ADMIN_TOKEN"]},
        "b": {"url": "http://127.0.0.1:18081", "token": credentials["SERVER_B_ADMIN_TOKEN"]},
    }
    if args.admin_web:
        private["web"] = {
            "a": {"url": "http://127.0.0.1:5124", "token": credentials["WEB_A_TOKEN"]},
            "b": {"url": "http://127.0.0.1:5125", "token": credentials["WEB_B_TOKEN"]},
        }
    (home / "control-private.json").write_text(json.dumps(private, indent=2) + "\n", encoding="utf-8")
    print("Prepared:", home)
    print("Start coordinator, then b, then a. Client ports: entry 5123, lobby 5140.")


if __name__ == "__main__":
    main()

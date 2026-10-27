#!/usr/bin/env python3
"""PC 1.15 大厅 AI 验收：独立实例，真实 115 名册、界面 -qc -kick 与 removeai。

复用 kick_cli_probe 的握手；不操作已有服务，不代表图形客户端验收。
"""
import argparse
import base64
import gzip
import json
import os
from pathlib import Path
import re
import socket
import struct
import subprocess
import sys
import tempfile
import time
import uuid

sys.dont_write_bytecode = True
import kick_cli_probe as kick


def roster(data):
    """官方 ad.e(c) + n.b(as)，PC 1.15/176，限未开局的完整名册。"""
    fields = kick.Fields(data)
    fields.integer()  # recipient slot
    kick.require(fields.take(1) == b'\0', '只支持大厅完整名册')
    count = fields.integer()
    kick.require(fields.text() == 'teams', '缺少 teams 块')
    block = kick.Fields(gzip.decompress(fields.take(fields.integer())))
    result = []
    for index in range(count):
        if block.take(1) == b'\0':
            continue
        kind = block.integer()
        block.take(1 + 4 + 4)  # slot byte, credits, team
        name = block.text() if block.take(1) != b'\0' else None
        block.take(1 + 4 + 8 + 1 + 4 + 4 + 1 + 2 + 2 + 4)
        if block.take(1) != b'\0':
            block.text()  # optional P
        block.take(4)  # Q
        for _ in range(4):  # nullable z/A/B/C
            if block.take(1) != b'\0':
                block.take(4)
        block.take(4)  # D
        result.append({'slot': index + 1, 'ai': kind == 1, 'name': name})
    kick.require(block.pos == len(block.data), 'teams 块存在未解析字节')
    return result


class AiPeer(kick.Peer):
    def record(self, **event):
        if event.get('type') == 115:
            event['roster'] = roster(base64.b64decode(event['payload_base64']))
        super().record(**event)

    def read(self):
        try:
            while not self.stopping:
                size, kind = struct.unpack('>ii', self.read_exact(8))
                kick.require(0 <= size <= 4 * 1024 * 1024, '非法帧长度')
                data = self.read_exact(size)
                event = dict(direction='receive', type=kind, length=size)
                if kind in (150, 111, 141):
                    event['text'] = kick.Fields(data).text()
                if kind in (115, 150, 111, 161):
                    event['payload_base64'] = base64.b64encode(data).decode('ascii')
                self.record(**event)
                if kind == 108:
                    self.send(109, data[:8] + b'\x01\x3c')
                kick.require(kind != 151, '不支持额外 challenge')
        except Exception as error:
            super().record(terminal='local_cleanup' if self.stopping else type(error).__name__, detail=str(error))

    def ai_count(self, count, start=0):
        return self.wait(lambda e: 'roster' in e and sum(p['ai'] for p in e['roster']) == count,
                         start=start)['roster']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--installation', type=Path, required=True)
    parser.add_argument('--engine-dir', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    args = parser.parse_args()
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, 'reconfigure'):
            stream.reconfigure(encoding='utf-8')
    parent = Path(__file__).resolve().parents[1] / '.testlab/ai-probe'
    parent.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix='run-', dir=parent))
    installation, engine = args.installation.resolve(), args.engine_dir.resolve()
    while True:
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = sock.getsockname()[1]
        if port not in {5123, 5124, 5211, 5212} and kick.port_free(port):
            break
    home = root / 'home'
    (home / 'config').mkdir(parents=True)
    (home / 'plugins').mkdir()
    (home / 'config/server.properties').write_text(
        f'server.port={port}\nroom.host_policy=first_player\nroom.auto_open=true\n', encoding='utf-8')
    # 本次只验收宿主内建命令，不加载自动开局等插件。
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith('TSERVER_')
           and k.upper() not in {'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS'}}
    temp = root / 'tmp'
    temp.mkdir()
    env.update(TSERVER_HOME=str(home), TSERVER_GAME_DIR=str(engine),
               TSERVER_PUBLIC_INFO_QUERY='false', TEMP=str(temp), TMP=str(temp))
    report = dict(scope='独立官方 1.15 引擎 + TCP 协议；非图形 UI', port=port, passed=False, clients={}, checks={})
    process, console, peers = None, None, []

    def connect(name, checksum):
        events = report['clients'].setdefault(name, [])
        peer = AiPeer(port, name, events)
        peers.append(peer)
        peer.register(checksum, uuid.uuid4().hex)
        return peer

    def members():
        mark = console.send('players')
        console.wait('[命令] 在线玩家 1/', mark)
        barrier = console.send('status')
        console.wait('[命令] 阶段：战役室', barrier)
        return '\n'.join(console.lines[mark:])

    try:
        command = [str(args.java.resolve()), '-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8',
                   '-Dstderr.encoding=UTF-8', '-cp', str(installation / 'lib/*'), 'tserver.launcher.MainKt']
        process = subprocess.Popen(command, cwd=root, env=env, stdin=subprocess.PIPE,
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                   text=True, encoding='utf-8', errors='replace', bufsize=1)
        report['ownedPid'] = process.pid
        console = kick.Console(process, root / 'server.log')
        console.wait('[房间] 新房已开放', timeout=120)
        mark = len(console.lines)
        calibration = connect('AiCal', -1)
        line = console.wait('game.getAllUnitsChecksum():', mark)
        checksum = int(re.search(r'game\.getAllUnitsChecksum\(\):\s*(-?\d+)', line).group(1))
        calibration.close()
        host, guest = connect('AiHost', checksum), connect('AiGuest', checksum)
        host.joined()
        guest.joined()
        host.alive()
        host.send(140, kick.utf('-qc -addai') + b'\0')
        first = host.ai_count(1)
        guest.ai_count(1)
        # 官方 ap() 先发 115，再由宿主采样登记稳定身份；等宿主列表包含 AI 后再点击。
        kick.require('[AI]' in members(), '宿主尚未登记新增 AI')
        ai_slot = next(p['slot'] for p in first if p['ai'])
        mark, guest_mark = len(host.events), len(guest.events)
        host.send(140, kick.utf(f'-qc -kick {ai_slot}') + b'\0')
        host.ai_count(0, mark)
        guest.ai_count(0, guest_mark)
        report['checks']['native_qc_kick_removes_ai'] = True
        mark = len(host.events)
        host.send(140, kick.utf('-qc -addai') + b'\0')
        host.ai_count(1, mark)
        text = members()
        ai_number = int(re.search(r'#(\d+)[^\n]*\[AI\]', text).group(1))
        report['playersBeforeRemoval'] = text
        # 普通玩家不能移除；同一连接的后续聊天作为处理完成屏障。
        guest.send(140, kick.utf(f'.removeai {ai_number}') + b'\0')
        guest.alive()
        kick.require('[AI]' in members(), '普通玩家误删了 AI')
        report['checks']['guest_denied'] = True
        mark, guest_mark = len(host.events), len(guest.events)
        start = console.send(f'removeai {ai_number}')
        console.wait('已提交移除 AI 请求', start)
        host.ai_count(0, mark)
        guest.ai_count(0, guest_mark)
        kick.require('[AI]' not in members(), '控制台名册仍有 AI')
        report['checks']['console_removeai_and_115_broadcast'] = True
        host.alive()
        guest.alive()
        report['checks']['human_connections_survive_without_150_or_111'] = True
        report['passed'] = True
    except Exception as error:
        report['error'] = repr(error)
    finally:
        if process is not None and process.poll() is None:
            try:
                console.send('shutdown')
                process.wait(timeout=45)
            except Exception:
                report['forcedOwnedTree'] = True
                subprocess.run(['taskkill', '/PID', str(process.pid), '/T', '/F'], capture_output=True, timeout=10)
                process.wait(timeout=10)
        for peer in peers:
            peer.close()
        if console:
            console.thread.join(timeout=2)
        report['exitCode'] = process.returncode if process else None
        report['portReleased'] = kick.port_free(port)
        report['passed'] = report['passed'] and report['exitCode'] == 0 and report['portReleased'] and not report.get('forcedOwnedTree')
        (root / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding='utf-8')
        print(json.dumps({k: v for k, v in report.items() if k != 'clients'}, ensure_ascii=False, indent=2))
        print(f'report={root / "report.json"}')
    return 0 if report['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())

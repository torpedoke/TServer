#!/usr/bin/env python3
"""Official 1.15 SERVER_INFO role regression probe; starts only an isolated owned launcher.

Uses real packet 106 fields G/H, not roster text, as authority evidence.
No graphical client or sustained lockstep/checksum claim is made.
"""
import argparse
import base64
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import uuid

sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location('kick_probe', Path(__file__).with_name('kick_cli_probe.py'))
kick = importlib.util.module_from_spec(spec)
spec.loader.exec_module(kick)


def roles(payload):
    """PC 1.15 ad.c(connection) / packet 106 reader prefix, verified against current JAR."""
    fields = kick.Fields(payload)
    magic = fields.text()
    game_version = fields.integer()
    fields.integer()  # map type enum ordinal
    fields.text()  # map path
    fields.integer()  # credits
    fields.integer()  # fog
    fields.take(1)  # revealed map
    fields.integer()  # AI difficulty
    protocol = fields.take(1)[0]
    kick.require(magic == 'com.corrodinggames.rts' and game_version == 176 and protocol == 8,
                 f'unsupported SERVER_INFO: {magic}/{game_version}/{protocol}')
    return {'G': bool(fields.take(1)[0]), 'H': bool(fields.take(1)[0])}


class RolePeer(kick.Peer):
    def read(self):
        try:
            while not self.stopping:
                size, kind = struct.unpack('>ii', self.read_exact(8))
                kick.require(0 <= size <= 4 * 1024 * 1024, 'invalid frame size')
                data = self.read_exact(size)
                event = {'direction': 'receive', 'type': kind, 'length': size}
                if kind in (150, 111, 141):
                    event['text'] = kick.Fields(data).text()
                if kind in (150, 111, 161):
                    event['payload_base64'] = base64.b64encode(data).decode('ascii')
                if kind == 106:
                    event['roles'] = roles(data)
                    event['payload_base64'] = base64.b64encode(data).decode('ascii')
                self.record(**event)
                if kind == 108:
                    self.send(109, data[:8] + b'\x01\x3c')
                kick.require(kind != 151, 'unsupported extra challenge')
        except Exception as error:
            self.record(terminal='local_cleanup' if self.stopping else type(error).__name__, detail=str(error))

    def await_role(self, expected, timeout=10):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            frames = [e['roles'] for e in self.events if 'roles' in e]
            if frames and frames[-1] == expected:
                return frames[-1]
            time.sleep(.05)
        raise RuntimeError(f'{self.name} expected {expected}; observed roles={frames}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--installation', type=Path, required=True)
    parser.add_argument('--engine-dir', type=Path, required=True)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--policy', choices=('none', 'first_player'), default='first_player')
    parser.add_argument('--start-via', choices=('console', 'controller'), default='console')
    parser.add_argument('--baseline', action='store_true', help='expect the pre-fix all-H=false bug; skip console start')
    args = parser.parse_args()
    if args.start_via == 'controller' and args.policy == 'none':
        parser.error('controller start requires first_player policy')
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, 'reconfigure'):
            stream.reconfigure(encoding='utf-8')
    workspace = Path(__file__).resolve().parents[1]
    parent = workspace / '.testlab/controller-probe'
    parent.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix='run-', dir=parent))
    installation, engine, java = args.installation.resolve(), args.engine_dir.resolve(), args.java.resolve()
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
        f'server.port={port}\nroom.host_policy={args.policy}\nroom.auto_open=true\n', encoding='utf-8')
    for jar in (installation / 'plugins').glob('*.jar'):
        shutil.copy2(jar, home / 'plugins' / jar.name)
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith('TSERVER_')
           and k.upper() not in {'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS'}}
    temp = root / 'tmp'
    temp.mkdir()
    env.update(TSERVER_HOME=str(home), TSERVER_GAME_DIR=str(engine),
               TSERVER_PUBLIC_INFO_QUERY='false', TEMP=str(temp), TMP=str(temp))
    command = [str(java), '-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8',
               '-cp', str(installation / 'lib/*'), 'tserver.launcher.MainKt']
    report = {'scope': 'real launcher + protocol 106 G/H; not graphical UI',
              'policy': args.policy, 'startVia': args.start_via, 'baseline': args.baseline, 'port': port,
              'installation': str(installation), 'checks': {}, 'clients': {}, 'passed': False}
    process = None
    console = None
    peers = []

    def connect(name, checksum):
        events = report['clients'].setdefault(name, [])
        peer = RolePeer(port, name, events)
        peers.append(peer)
        peer.register(checksum, uuid.uuid4().hex)
        return peer

    try:
        process = subprocess.Popen(command, cwd=root, env=env, stdin=subprocess.PIPE,
                                   stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                   text=True, encoding='utf-8', errors='replace', bufsize=1)
        report['ownedPid'] = process.pid
        console = kick.Console(process, root / 'server.log')
        console.wait('[房间] 新房已开放', timeout=120)
        mark = len(console.lines)
        calibration = connect('RoleCal', -1)
        line = console.wait('game.getAllUnitsChecksum():', mark)
        checksum = int(re.search(r'game\.getAllUnitsChecksum\(\):\s*(-?\d+)', line).group(1))
        calibration.close()
        report['unitsChecksum'] = checksum
        a = connect('RoleA', checksum)
        a.joined()
        a_expected = {'G': False, 'H': args.policy == 'first_player' and not args.baseline}
        a.await_role(a_expected)
        b = connect('RoleB', checksum)
        b.joined()
        b.await_role({'G': False, 'H': False})
        time.sleep(.5)
        a.await_role(a_expected)
        report['checks']['first_controller_role'] = {'passed': True, 'received': a_expected}
        report['checks']['ordinary_player_role'] = {'passed': True, 'received': {'G': False, 'H': False}}
        if not args.baseline:
            a.close()
            b_expected = {'G': False, 'H': args.policy == 'first_player'}
            b.await_role(b_expected)
            report['checks']['succession_role'] = {'passed': True, 'received': b_expected}
            c = connect('RoleC', checksum)
            c.joined()
            c.await_role({'G': False, 'H': False})
            b.await_role(b_expected)
            if args.start_via == 'controller':
                mark = len(console.lines)
                c.send(140, kick.utf('-qc -start') + b'\x00')
                # Official qc admission may silently drop an unauthorized command before our callback.
                # A later chat echo on the same TCP stream is a processing barrier for that request.
                c.alive()
                mark = console.send('status')
                denial = console.wait('[命令]', mark)
                kick.require('阶段：战役室' in denial, f'ordinary client unexpectedly started match: {denial}')
                report['checks']['ordinary_start_denied'] = {
                    'passed': True, 'statusAfterSameStreamBarrier': denial, 'receivedH': False}
                mark = len(console.lines)
                b.send(140, kick.utf('-qc -start') + b'\x00')
                accepted = console.wait('请求开局：成功', mark)
                report['checks']['controller_start_accepted'] = {'passed': True, 'reply': accepted}
            else:
                mark = console.send('start')
                console.wait('[命令]', mark)
            deadline = time.monotonic() + 30
            status = ''
            statuses = []
            tick = None
            while time.monotonic() < deadline:
                mark = console.send('status')
                status = console.wait('[命令]', mark)
                statuses.append(status)
                # start advances generation; input already captured in the previous scope is rejected.
                if '房间或对局已改变' in status or '会话或对局代次已过期' in status:
                    time.sleep(.2)
                    continue
                kick.require('[命令] 阶段：' in status, f'unexpected status reply: {status}')
                tick = re.search(r'tick：(\d+)', status)
                if '对局中' in status and tick and int(tick.group(1)) > 0:
                    break
                time.sleep(.2)
            kick.require('对局中' in status and tick and int(tick.group(1)) > 0,
                         f'console start did not enter advancing match: {status}')
            report['checks'][args.start_via + '_start_advances'] = {
                'passed': True, 'status': status, 'observations': statuses}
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

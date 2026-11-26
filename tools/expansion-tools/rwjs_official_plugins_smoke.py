"""Run the API 28 identity JAR in an isolated official115 room against a loopback fake platform."""
import argparse
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import secrets
import threading
import time

VARIANTS = {'identity': ('identity',), 'listing': ('listing',), 'combined': ('identity', 'listing')}
CONFIG_NAMES = {'identity': 'uas-identity.properties', 'listing': 'room-listing.properties'}
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile


@contextmanager
def listing_platform(allowed):
    # A separate origin and secret catch accidental reuse of the identity transport.
    key, secret = secrets.token_hex(12), secrets.token_hex(24)
    events = []
    policy = {"allow": allowed}
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            valid = (self.path == '/api/v1/rooms/test-room/heartbeat'
                     and self.headers.get('Authorization') == 'Bearer ' + secret
                     and self.headers.get('X-App-Key') == key and 'X-Identity-Secret' not in self.headers
                     and self.headers.get('Content-Length') == '2' and self.rfile.read(2) == b'{}')
            status = 200 if valid and policy['allow'] else 403
            events.append((valid, status))
            if status != 200:
                self.send_error(403)
                return
            reply = b'{"code":"ok","data":{"heartbeat_interval_seconds":1}}'
            self.send_response(200); self.send_header('Content-Length', str(len(reply))); self.end_headers()
            self.wfile.write(reply)

    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield f'http://127.0.0.1:{server.server_port}', key, secret, events, policy
        finally:
            server.shutdown(); thread.join()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for name in ('installation', 'engine', 'java'):
        p.add_argument('--' + name, type=Path, required=True)
    args = p.parse_args()
    from zone_heartbeat_smoke import Platform, prepare_expansion, wire, APP, ZONE

    engine = args.engine.resolve()
    scenarios = [('none', False), ('identity', True), ('listing', False), ('combined', True)]
    for variant, expanded in scenarios:
        modules = VARIANTS.get(variant, ())
        platform = Platform()
        with (tempfile.TemporaryDirectory(prefix='extraction-direct-') as tmp, platform.serve() as url,
              listing_platform('listing' in modules) as (list_url, key, secret, events, policy)):
            home = Path(tmp) / 'home'
            runtime = Path(tmp) / 'runtime'
            plugins = home / 'plugins'
            plugins.mkdir(parents=True)
            shutil.copytree(engine / 'assets', runtime / 'assets', ignore=shutil.ignore_patterns('builtin_mods_enabled'))
            (runtime / 'assets/builtin_mods_enabled').mkdir()
            with socket.socket() as sock:
                sock.bind(('127.0.0.1', 0))
                port = sock.getsockname()[1]
            config = home / 'config'
            config.mkdir()
            (config / 'server.properties').write_text(
                f'server.port={port}\nroom.auto_open=true\nmods.sync.enabled=true\n'
                 'mods.sync.http.enabled=false\nplugins.disabled=' + ','.join('the-extraction-' + m for m in VARIANTS['combined'] if m not in modules) + '\n' + ('plugins.required=' + ','.join('the-extraction-' + m for m in modules) + '\n' if modules else ''), 'utf-8')
            (config / 'web.properties').write_text('web.enabled=false\n', 'utf-8')
            # Seed both data directories even when a JAR is absent: unwanted auto-loading would make requests.
            configurations = {'identity': f'openPlatformUrl={url}\nserverId={ZONE}\nserverSecret={platform.secret}\ngameAppId={APP}\ndirectGamePort={port}\n',
                              'listing': f'openPlatformUrl={list_url}\nroomId=test-room\nappKey={key}\nappSecret={secret}\n'}
            for mod, text in configurations.items():
                data = plugins / ('the-extraction-' + mod)
                data.mkdir()
                (data / CONFIG_NAMES[mod]).write_text(text, 'utf-8')
            env = {k: v for k, v in os.environ.items() if not k.upper().startswith('TSERVER_')}
            env.update(TSERVER_HOME=str(home), TSERVER_GAME_DIR=str(engine), TSERVER_ENGINE_WORKER='1')
            expected = {'available': True, 'current_players': 0}
            if expanded:
                env['TSERVER_PREPARED_CONTENT'], expected['loaded_expansion_sha256'] = prepare_expansion(home)
            cmd = [str(args.java.resolve()), '-Dfile.encoding=UTF-8', '-cp', str(args.installation.resolve() / 'lib/*'), 'tserver.launcher.MainKt']
            with (Path(tmp) / 'process.log').open('wb') as log, subprocess.Popen(cmd, env=env, cwd=runtime, stdin=subprocess.PIPE,
                    stdout=log, stderr=subprocess.STDOUT, creationflags=wire.FLAGS) as proc:
                try:
                    def observe():
                        if proc.poll() is not None:
                            raise RuntimeError(f'Isolated host exited with status {proc.returncode}')
                        return wire.manifest(port)
                    manifest = wire.wait(observe, lambda m: m['status'] == 'ready' and m['phase'] == 'lobby')
                    assert manifest['revision'] == expected.get('loaded_expansion_sha256', '')
                    if 'listing' in modules:
                        wire.wait(lambda: events.count((True, 200)) >= 2, timeout=30)
                    if variant == 'combined':
                        wire.wait(lambda: platform.heartbeats[-2:] == [expected, expected], timeout=30)
                        policy['allow'] = False
                        wire.wait(lambda: (True, 403) in events, timeout=30)
                    if 'identity' in modules:
                        start = len(platform.heartbeats)
                        wire.wait(lambda: platform.heartbeats[start:][-2:] == [expected, expected], timeout=30)
                    if not modules:
                        time.sleep(4)  # cover several 1 s ticks after lobby readiness
                    for m in VARIANTS['combined']:
                        assert (plugins / f'tserver-rwjs-{m}.jar').is_file(), 'official plugin was not provisioned'
                    assert proc.poll() is None
                    assert bool(platform.heartbeats) == ('identity' in modules)
                    assert all(valid for valid, _ in events) and bool(events) == ('listing' in modules)
                    assert all('loaded_expansion_sha256' not in h or
                               h['loaded_expansion_sha256'] == expected.get('loaded_expansion_sha256') for h in platform.heartbeats)
                    print('PASS', variant, 'lobby ready; node posts:', len(platform.heartbeats),
                          'listing posts:', len(events), '(listing HTTP 403)' if variant == 'combined' else '', flush=True)
                finally:
                    try:
                        proc.communicate(b'shutdown\n', timeout=15)
                    except subprocess.TimeoutExpired:
                        proc.kill(); proc.communicate()


if __name__ == '__main__':
    main()

#!/usr/bin/env python3
"""Probe an explicitly running LOCAL authenticated deployment; creates one disposable test account.
Does not start/stop services or join a real match. Never prints passwords/tickets.
"""
import argparse, json, re, secrets, socket, struct, time
from pathlib import Path

def utf(text):
    value = text.encode('utf-8')
    return struct.pack('>H', len(value)) + value

def integer(value): return struct.pack('>i', value)
def send(s, kind, body): s.sendall(integer(len(body)) + integer(kind) + body)
def readn(s, size):
    result = b''
    while len(result) < size:
        chunk = s.recv(size - len(result))
        if not chunk: raise RuntimeError('connection closed before expected packet')
        result += chunk
    return result

def receive(s):
    size, kind = struct.unpack('>ii', readn(s, 8))
    if not 0 <= size <= 1048576: raise RuntimeError('invalid packet size')
    return kind, readn(s, size)

def readutf(data, offset):
    size = struct.unpack_from('>H', data, offset)[0]
    return data[offset+2:offset+2+size].decode('utf-8'), offset+2+size

def open_client(port):
    s = socket.create_connection(('127.0.0.1', port), timeout=8)
    s.settimeout(10)
    send(s, 160, utf('com.corrodinggames.rts') + integer(4) + integer(176) + integer(2) + b'\0' + utf('EntrySmoke') + utf('en') + utf(''))
    kind, body = receive(s)
    if kind != 161: s.close(); raise RuntimeError('expected preregistration')
    _, off = readutf(body, 0)
    _, off = readutf(body, off+12)
    namespace, _ = readutf(body, off)
    return s, namespace

def login(port, name, password, fingerprint, new):
    s, namespace = open_client(port)
    try:
        send(s, 110, utf('com.corrodinggames.rts')+integer(5)+integer(176)+integer(176)+utf(name)+b'\0'+utf('PC')+utf(fingerprint)+integer(123)+utf('challenge-one')+utf('challenge-two'))
        questions = 0
        started = time.monotonic()
        while time.monotonic()-started < 25:
            kind, body = receive(s)
            if kind == 117:
                questions += 1
                value = password if new or questions > 1 else 'wrong-password'
                send(s, 118, b'\1'+body[1:5]+utf(value))
            elif kind == 108: send(s, 109, body[:8]+b'\1\x3c')
            elif kind == 178:
                address, _ = readutf(body, 10)
                if questions != 2: raise RuntimeError('authentication questions missing or unexpected')
                if not re.fullmatch(r'127\.0\.0\.1:5124/[A-Za-z0-9_-]{43}', address): raise RuntimeError('invalid opaque redirect')
                return namespace
            elif kind in (111,150): raise RuntimeError('unexpected disconnect/rejection')
        raise RuntimeError('login timed out')
    finally: s.close()

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--root', type=Path, required=True)
    args=p.parse_args()
    expected=(args.root/'data/test-auth-namespace.txt').read_text(encoding='utf-8')
    game, game_ns=open_client(5124); game.close()
    entry, entry_ns=open_client(5123); entry.close()
    if game_ns != expected or entry_ns != expected: raise RuntimeError('Entry/game namespace mismatch')
    name='EntryProbe'+secrets.token_hex(4)
    password=secrets.token_hex(6)
    fingerprint=secrets.token_hex(16)
    login(5123,name,password,fingerprint,True)
    # First unredeemed one-shot grant must expire; never issue duplicate live-account grants.
    time.sleep(31)
    login(5123,name,password,fingerprint,False)
    print(json.dumps(dict(namespace_match=True, registration_confirmation=True, wrong_password_rechallenged=True,
        correct_password_redirect=True, real_game_registration_tested=False), ensure_ascii=False))

if __name__=='__main__': main()

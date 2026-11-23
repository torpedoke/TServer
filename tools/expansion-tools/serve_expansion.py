#!/usr/bin/env python3
"""Serve one approved RWJS expansion over Direct v4 without running a game server."""

import argparse
import hashlib
import ipaddress
import os
from pathlib import Path
import signal
import socket
import socketserver
import struct
import sys
import tempfile
import threading
import time
import tomllib
import uuid
import zipfile

from game_expansion import prepare_archive, require


MAGIC = b"TXJSMD4\n"
GET_MANIFEST, MANIFEST, GET_FILE, ERROR, FILE = range(1, 6)
SYNC_ONLY = 1 << 2
GAME_VERSION = "176"
HEADER = struct.Struct("!II")
RANGE = struct.Struct("!32sq")
FILE_HEADER = struct.Struct("!qq32s")
CHUNK_BYTES = 64 * 1024
REQUEST_SECONDS = 5
IDLE_TRANSFER_SECONDS = 60
MAX_TRANSFER_SECONDS = 30 * 60


def string(value):
    encoded = value.encode("utf-8")
    return struct.pack("!I", len(encoded)) + encoded


def frame(kind, payload):
    return HEADER.pack(len(payload), kind) + payload


def error(client, code):
    client.sendall(frame(ERROR, string(code)))


def snapshot(source, destination, artifact):
    digest = hashlib.sha256()
    remaining = artifact["size"]
    with source.open("rb") as stream, destination.open("xb") as copy:
        while remaining:
            data = stream.read(min(remaining, CHUNK_BYTES))
            require(data, "Prepared archive ended while making the download snapshot")
            copy.write(data)
            digest.update(data)
            remaining -= len(data)
        require(not stream.read(1) and digest.hexdigest() == artifact["sha256"],
                "Prepared archive changed while making the download snapshot")


class ExpansionServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = os.name != "nt"
    request_queue_size = 24

    def __init__(self, address, archive, artifact):
        host, _ = address
        ip = ipaddress.ip_address(host)
        self.address_family = socket.AF_INET6 if ip.version == 6 else socket.AF_INET
        self.archive = archive
        self.size = artifact["size"]
        self.digest = bytes.fromhex(artifact["sha256"])
        self.manifest = frame(MANIFEST, b"".join((
            struct.pack("!I", 4),
            string(GAME_VERSION),
            string("expansion:" + artifact["sha256"]),
            string("ready"),
            struct.pack("!?qI", False, -1, 0),
            string(uuid.uuid4().hex),
            string("unavailable"),
            struct.pack("!I", SYNC_ONLY),
            string(artifact["sha256"]),
            string(artifact["name"]),
            string(artifact["mediaType"]),
            string(artifact["version"]),
            struct.pack("!q", self.size),
            self.digest,
        )))
        self.transfers = threading.BoundedSemaphore(8)
        self.slots = threading.BoundedSemaphore(12)
        self.connections = set()
        self.connections_lock = threading.Lock()
        super().__init__(address, ExpansionRequest)

    def server_bind(self):
        if os.name == "nt":
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()

    def process_request(self, request, client_address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        with self.connections_lock:
            self.connections.add(request)
        try:
            super().process_request(request, client_address)
        except BaseException:
            self.release_connection(request)
            raise

    def process_request_thread(self, request, client_address):
        try:
            super().process_request_thread(request, client_address)
        finally:
            self.release_connection(request)

    def release_connection(self, request):
        with self.connections_lock:
            self.connections.remove(request)
        self.slots.release()

    def server_close(self):
        with self.connections_lock:
            for client in self.connections:
                try:
                    client.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
        super().server_close()


class ExpansionRequest(socketserver.BaseRequestHandler):
    def receive(self, size, deadline):
        data = bytearray()
        while len(data) < size:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError("Direct request expired")
            self.request.settimeout(remaining)
            part = self.request.recv(size - len(data))
            if not part:
                raise EOFError("Incomplete Direct request")
            data.extend(part)
        return data

    def handle(self):
        try:
            deadline = time.monotonic() + REQUEST_SECONDS
            if self.receive(len(MAGIC), deadline) != MAGIC:
                return
            length, kind = HEADER.unpack(self.receive(HEADER.size, deadline))
            if kind == GET_MANIFEST and length == 0:
                self.request.sendall(self.server.manifest)
            elif kind == GET_FILE and length == RANGE.size:
                digest, offset = RANGE.unpack(self.receive(length, deadline))
                self.transfer(digest, offset)
            else:
                error(self.request, "BAD_REQUEST")
        except (EOFError, OSError):
            # Disconnects and expired sockets end this connection.
            pass

    def transfer(self, digest, offset):
        server = self.server
        if digest != server.digest:
            error(self.request, "NOT_FOUND")
            return
        if not 0 <= offset <= server.size:
            error(self.request, "BAD_REQUEST")
            return
        if not server.transfers.acquire(blocking=False):
            error(self.request, "BUSY")
            return
        try:
            with server.archive.open("rb") as stream:
                remaining = server.size - offset
                stream.seek(offset)
                self.request.settimeout(IDLE_TRANSFER_SECONDS)
                deadline = time.monotonic() + MAX_TRANSFER_SECONDS
                self.request.sendall(HEADER.pack(FILE_HEADER.size + remaining, FILE))
                self.request.sendall(FILE_HEADER.pack(server.size, offset, digest))
                while remaining:
                    timeout = min(IDLE_TRANSFER_SECONDS, deadline - time.monotonic())
                    if timeout <= 0:
                        return
                    data = stream.read(min(remaining, CHUNK_BYTES))
                    if not data:
                        return
                    self.request.settimeout(timeout)
                    self.request.sendall(data)
                    remaining -= len(data)
        finally:
            server.transfers.release()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", required=True)
    parser.add_argument("--home", required=True)
    parser.add_argument("--platform-url", required=True)
    parser.add_argument("--bind", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=5125)
    args = parser.parse_args()

    def stop(_signum, _frame):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, stop)
    try:
        ipaddress.ip_address(args.bind)
        require(0 <= args.port <= 65535, "Port must be between 0 and 65535")
        require(bool(args.platform_url), "Platform base URL is required")
        spec, artifact = prepare_archive(args.archive, args.home, args.platform_url)
        with tempfile.TemporaryDirectory(prefix=".direct-sync-", dir=spec.parent) as temp:
            frozen_archive = Path(temp) / "content.zip"
            snapshot(spec.parent / artifact["path"], frozen_archive, artifact)
            with ExpansionServer((args.bind, args.port), frozen_archive, artifact) as server:
                host, port = server.server_address[:2]
                print(f"Direct v4 expansion listening on {host} port {port} ({artifact['sha256']})", flush=True)
                server.serve_forever()
    except KeyboardInterrupt:
        return 0
    except (ValueError, OSError, KeyError, TypeError, zipfile.BadZipFile, tomllib.TOMLDecodeError) as failure:
        print("Expansion server failed: " + str(failure), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

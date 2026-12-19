#!/usr/bin/env python3
"""remote-cheat daemon: scans and edits game process memory for TCP clients. See PROTOCOL.md."""

import argparse
import hmac
import json
import logging
import os
import secrets
import socketserver
import struct
from array import array
from pathlib import Path

VERSION = 1
MAX_LINE = 1 << 20
CHUNK = 1 << 22  # multiple of 8: aligned values never straddle chunks
PAGE = 4096  # aligned values never straddle pages either
TYPES = {"i8": "b", "u8": "B", "i16": "h", "u16": "H", "i32": "i", "u32": "I",
         "i64": "q", "u64": "Q", "f32": "f", "f64": "d"}

log = logging.getLogger("remote-cheat")


class Error(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


# ---------- params ----------

def param(params: dict, name: str, kind, default=...):
    if name not in params:
        if default is ...:
            raise Error("bad_request", f"missing param '{name}'")
        return default
    v = params[name]
    if isinstance(v, bool) or not isinstance(v, kind):
        raise Error("bad_request", f"param '{name}' has wrong type")
    return v


def parse_address(params: dict) -> int:
    v = param(params, "address", (str, int))
    try:
        addr = int(v, 16) if isinstance(v, str) else v
    except ValueError:
        raise Error("bad_request", "address must be a hex string") from None
    if not 0 <= addr < 1 << 64:
        raise Error("bad_request", "address out of range")
    return addr


def parse_type(params: dict) -> str:
    t = param(params, "type", str)
    if t not in TYPES:
        raise Error("bad_request", f"type must be one of {', '.join(TYPES)}")
    return t


def pack(t: str, value) -> bytes:
    ok = isinstance(value, (int, float)) if t[0] == "f" else isinstance(value, int)
    if isinstance(value, bool) or not ok:
        raise Error("bad_request", f"value is not a valid {t}")
    try:
        return struct.pack("=" + TYPES[t], value)
    except (struct.error, OverflowError):
        raise Error("bad_request", f"value out of range for {t}") from None


def unpack(t: str, data: bytes):
    return struct.unpack("=" + TYPES[t], data)[0]


# ---------- processes ----------

def read_text(path: Path) -> str:
    try:
        return path.read_bytes().replace(b"\0", b" ").decode(errors="replace").strip()
    except OSError:
        return ""


def list_processes(filt: str) -> list[dict]:
    out = []
    for d in Path("/proc").iterdir():
        if not d.name.isdigit():
            continue
        name, cmdline = read_text(d / "comm"), read_text(d / "cmdline")[:200]
        if name and (filt.lower() in name.lower() or filt.lower() in cmdline.lower()):
            out.append({"pid": int(d.name), "name": name, "cmdline": cmdline})
    return sorted(out, key=lambda p: p["pid"])


class Target:
    """An attached process, accessed through /proc/<pid>/mem (needs ptrace-level permission)."""

    def __init__(self, pid: int):
        self.pid = pid
        self.name = read_text(Path(f"/proc/{pid}/comm"))
        try:
            self.fd = os.open(f"/proc/{pid}/mem", os.O_RDWR)
        except FileNotFoundError:
            raise Error("no_such_process", f"no process {pid}") from None
        except PermissionError:
            raise Error("permission_denied",
                        f"cannot open memory of {pid}: run the daemon as root or as the game's user "
                        "with kernel.yama.ptrace_scope=0") from None

    def close(self):
        os.close(self.fd)

    def regions(self) -> list[tuple[int, int, str, str]]:
        try:
            lines = Path(f"/proc/{self.pid}/maps").read_text().splitlines()
        except OSError:
            raise Error("no_such_process", f"process {self.pid} is gone") from None
        out = []
        for line in lines:
            f = line.split(maxsplit=5)
            path = f[5] if len(f) > 5 else ""
            if f[1].startswith("rw") and path not in ("[vvar]", "[vvar_vclock]", "[vsyscall]"):
                start, end = (int(x, 16) for x in f[0].split("-"))
                out.append((start, end, f[1], path))
        return out

    def read(self, addr: int, size: int) -> bytes:
        try:
            data = os.pread(self.fd, size, addr)
        except OSError as e:
            raise Error("io_error", f"read {hex(addr)}: {e.strerror}") from None
        if len(data) != size:
            raise Error("io_error", f"read {hex(addr)}: unmapped or process gone")
        return data

    def write(self, addr: int, data: bytes):
        try:
            n = os.pwrite(self.fd, data, addr)
        except OSError as e:
            raise Error("io_error", f"write {hex(addr)}: {e.strerror}") from None
        if n != len(data):
            raise Error("io_error", f"write {hex(addr)}: short write")

    def scan(self, needle: bytes) -> array:
        found, align = array("Q"), len(needle)
        for start, end, _, _ in self.regions():
            for base in range(start, end, CHUNK):
                try:
                    data = os.pread(self.fd, min(CHUNK, end - base), base)
                except OSError:
                    break  # region vanished or unreadable: skip it
                # ponytail: python find loop, slow on very common values (0, 1); numpy/C if it matters
                i = data.find(needle)
                while i != -1:
                    if i % align == 0:
                        found.append(base + i)
                    i = data.find(needle, i + 1)
        return found

    def filter(self, addrs: array, needle: bytes) -> array:
        kept, page_addr, page = array("Q"), -1, b""
        for a in addrs:  # sorted, so each page is read once
            p = a & ~(PAGE - 1)
            if p != page_addr:
                page_addr = p
                try:
                    page = os.pread(self.fd, PAGE, p)
                except OSError:
                    page = b""
            if page[a - p:a - p + len(needle)] == needle:
                kept.append(a)
        return kept


# ---------- session ----------

class Session:
    def __init__(self, token: str):
        self.token = token
        self.authed = False
        self.target: Target | None = None
        self.scan_type: str | None = None
        self.results = array("Q")

    def close(self):
        if self.target:
            self.target.close()
        self.target = None
        self.scan_type = None
        self.results = array("Q")

    def attached(self) -> Target:
        if not self.target:
            raise Error("not_attached", "attach to a process first")
        return self.target

    def handle(self, method: str, p: dict) -> dict:
        if method == "hello":
            if not hmac.compare_digest(str(p.get("token", "")).encode(), self.token.encode()):
                raise Error("unauthorized", "bad token")
            if p.get("version") != VERSION:
                raise Error("bad_request", f"unsupported version, server speaks {VERSION}")
            self.authed = True
            return {"server": "remote-cheat", "version": VERSION}
        if not self.authed:
            raise Error("unauthorized", "send hello first")

        if method == "ping":
            return {}
        if method == "processes":
            return {"processes": list_processes(param(p, "filter", str, ""))}
        if method == "attach":
            target = Target(param(p, "pid", int))
            self.close()
            self.target = target
            return {"pid": target.pid, "name": target.name}
        if method == "detach":
            self.close()
            return {}
        if method == "regions":
            return {"regions": [{"start": hex(s), "end": hex(e), "perms": perms, "path": path}
                                for s, e, perms, path in self.attached().regions()]}
        if method == "scan":
            t = parse_type(p)
            needle = pack(t, param(p, "value", (int, float)))
            self.results = self.attached().scan(needle)
            self.scan_type = t
            return {"count": len(self.results)}
        if method == "next_scan":
            if not self.scan_type:
                raise Error("no_scan", "run scan first")
            needle = pack(self.scan_type, param(p, "value", (int, float)))
            self.results = self.attached().filter(self.results, needle)
            return {"count": len(self.results)}
        if method == "results":
            if not self.scan_type:
                raise Error("no_scan", "run scan first")
            offset = max(0, param(p, "offset", int, 0))
            limit = min(max(0, param(p, "limit", int, 100)), 1000)
            t, size, target = self.scan_type, struct.calcsize(TYPES[self.scan_type]), self.attached()
            rows = []
            for a in self.results[offset:offset + limit]:
                try:
                    value = unpack(t, target.read(a, size))
                except Error:
                    value = None
                rows.append({"address": hex(a), "value": value})
            return {"count": len(self.results), "type": t, "results": rows}
        if method == "read":
            size = param(p, "size", int)
            if not 0 < size <= 65536:
                raise Error("bad_request", "size must be 1..65536")
            return {"hex": self.attached().read(parse_address(p), size).hex()}
        if method == "write":
            addr, t = parse_address(p), parse_type(p)
            self.attached().write(addr, pack(t, param(p, "value", (int, float))))
            return {}
        raise Error("unknown_method", f"unknown method '{method}'")


# ---------- transport ----------

class Handler(socketserver.StreamRequestHandler):
    server: "Server"

    def send(self, msg: dict):
        self.wfile.write(json.dumps(msg, separators=(",", ":")).encode() + b"\n")

    def handle(self):
        peer = "%s:%d" % self.client_address[:2]
        log.info("connect %s", peer)
        session = Session(self.server.token)
        try:
            while line := self.rfile.readline(MAX_LINE + 1):
                if len(line) > MAX_LINE:
                    self.send({"id": None, "error": {"code": "bad_request", "message": "line too long"}})
                    break
                if not line.strip():
                    continue
                rid, close = None, False
                try:
                    try:
                        req = json.loads(line)
                    except (ValueError, UnicodeDecodeError):
                        raise Error("bad_request", "invalid JSON") from None
                    if not isinstance(req, dict):
                        raise Error("bad_request", "request must be an object")
                    rid = req.get("id")
                    method, params = req.get("method"), req.get("params", {})
                    if not isinstance(method, str) or not isinstance(params, dict):
                        raise Error("bad_request", "need string 'method' and object 'params'")
                    self.send({"id": rid, "result": session.handle(method, params)})
                except Error as e:
                    close = e.code == "unauthorized"
                    self.send({"id": rid, "error": {"code": e.code, "message": str(e)}})
                except Exception:
                    log.exception("internal error from %s", peer)
                    self.send({"id": rid, "error": {"code": "internal", "message": "internal error"}})
                if close:
                    break
        except (ConnectionError, OSError):
            pass
        finally:
            session.close()
            log.info("disconnect %s", peer)


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, addr, token: str):
        super().__init__(addr, Handler)
        self.token = token


def main():
    ap = argparse.ArgumentParser(description="remote-cheat daemon")
    ap.add_argument("--host", default="127.0.0.1", help="bind address (0.0.0.0 to allow your phone)")
    ap.add_argument("--port", type=int, default=7777)
    ap.add_argument("--token", default=os.environ.get("REMOTE_CHEAT_TOKEN"),
                    help="shared secret (default: $REMOTE_CHEAT_TOKEN or a random one)")
    args = ap.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    token = args.token or secrets.token_urlsafe(12)
    with Server((args.host, args.port), token) as srv:
        log.info("listening on %s:%d  token: %s", args.host, args.port, token)
        try:
            srv.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()

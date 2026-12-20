#!/usr/bin/env python3
"""remote-cheat daemon: scans and edits game process memory for TCP clients. See PROTOCOL.md."""

import argparse
import hmac
import json
import logging
import math
import os
import secrets
import socketserver
import struct
import threading
from array import array
from itertools import islice
from pathlib import Path

VERSION = 1
MAX_LINE = 1 << 20
CHUNK = 1 << 22  # multiple of 8: aligned values never straddle chunks
PAGE = 4096  # aligned values never straddle pages either
FREEZE_EVERY = 0.05  # seconds between rewrites of frozen values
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


def num(v):
    """JSON has no NaN/inf: send those as null."""
    return None if isinstance(v, float) and not math.isfinite(v) else v


def mem_available() -> int:
    for line in Path("/proc/meminfo").read_text().splitlines():
        if line.startswith("MemAvailable:"):
            return int(line.split()[1]) * 1024
    return 0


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

    def pread(self, addr: int, size: int) -> bytes | None:
        """Like read, but None instead of an error: for scans, where regions may vanish."""
        try:
            data = os.pread(self.fd, size, addr)
        except OSError:
            return None
        return data if len(data) == size else None


# ---------- scans ----------

CMPS = {
    "changed": lambda old, new: new != old,
    "unchanged": lambda old, new: new == old,
    "increased": lambda old, new: new > old,
    "decreased": lambda old, new: new < old,
}


def build_match(t: str, p: dict, first: bool):
    """Turn scan params into (cmp, needle, pred).

    cmp: a CMPS key, "unknown" (first scan with no value) or None (value/range).
    needle: packed bytes for an exact value (fast path), else None.
    pred(old, new) -> bool: keep this candidate?
    """
    if "cmp" in p:
        c = param(p, "cmp", str)
        if first or c not in CMPS:
            raise Error("bad_request", f"cmp must be one of {', '.join(CMPS)}, after a scan")
        return c, None, CMPS[c]
    if "min" in p or "max" in p:
        lo, hi = param(p, "min", (int, float)), param(p, "max", (int, float))
    elif "value" in p:
        v, tol = param(p, "value", (int, float)), param(p, "tolerance", (int, float), 0)
        if tol < 0:
            raise Error("bad_request", "tolerance must be >= 0")
        if not tol:
            needle = pack(t, v)
            v = unpack(t, needle)  # f32 rounding: compare with what memory would hold
            return None, needle, lambda old, new: new == v
        lo, hi = v - tol, v + tol
    elif first:
        return "unknown", None, None
    else:
        raise Error("bad_request", "give value, min and max, or cmp")
    if lo > hi:
        raise Error("bad_request", "min must be <= max")
    return None, None, lambda old, new: lo <= new <= hi


class Results:
    """Scan candidates, each with the value it had at the last scan.

    blocks: (address, bytes) spans where every aligned value is a candidate. An unknown-value
            scan is a snapshot of all writable memory, kept this way instead of one entry per address.
    addrs/vals: single candidates.
    """

    def __init__(self, t: str):
        self.t, self.code, self.size = t, TYPES[t], struct.calcsize(TYPES[t])
        self.blocks: list[tuple[int, bytes]] = []
        self.addrs, self.vals = array("Q"), array(self.code)

    def __len__(self):
        return len(self.addrs) + sum(len(d) for _, d in self.blocks) // self.size

    def items(self, skip: int = 0):
        """(address, previous value) pairs, from the skip-th candidate on."""
        yield from zip(islice(self.addrs, skip, None), islice(self.vals, skip, None))
        skip = max(0, skip - len(self.addrs))
        for base, data in self.blocks:
            n = len(data) // self.size
            if skip >= n:  # whole block before the page asked for
                skip -= n
                continue
            for i, v in enumerate(memoryview(data).cast(self.code)[skip:], skip):
                yield base + i * self.size, v
            skip = 0

    def match(self, base: int, old: bytes, new: bytes, needle, pred):
        """Keep the aligned values of new that pass; old holds the previous values at the same addresses."""
        if needle is not None:  # exact value: bytes.find beats unpacking every value
            v, i = unpack(self.t, needle), new.find(needle)
            while i != -1:
                if i % self.size == 0:
                    self.addrs.append(base + i)
                    self.vals.append(v)
                i = new.find(needle, i + 1)
            return
        # ponytail: one python call per value (~10M/s), slow on big snapshots; numpy/C if it matters
        for i, (o, n) in enumerate(zip(memoryview(old).cast(self.code), memoryview(new).cast(self.code))):
            if pred(o, n):
                self.addrs.append(base + i * self.size)
                self.vals.append(n)


def first_scan(target: Target, t: str, p: dict) -> Results:
    cmp, needle, pred = build_match(t, p, first=True)
    res, regions = Results(t), target.regions()
    if cmp == "unknown":
        total = sum(end - start for start, end, _, _ in regions)
        if total > mem_available() // 2:
            raise Error("too_large", f"snapshot of {total >> 20} MiB is over half the free RAM: "
                                     "search a value or a range instead")
    for start, end, _, _ in regions:
        for base in range(start, end, CHUNK):
            data = target.pread(base, min(CHUNK, end - base))
            if data is None:
                break  # region vanished or unreadable: skip it
            if cmp == "unknown":
                res.blocks.append((base, data))
            else:
                res.match(base, data, data, needle, pred)
    return res


def next_scan(target: Target, prev: Results, p: dict) -> Results:
    cmp, needle, pred = build_match(prev.t, p, first=False)
    res = Results(prev.t)
    for base, old in prev.blocks:
        new = target.pread(base, len(old))
        if new is None:
            continue
        if cmp is None:
            res.match(base, new, new, needle, pred)
        elif new == old:  # nothing in this block moved
            if cmp == "unchanged":
                res.blocks.append((base, new))
        else:  # compare page by page: untouched pages stay blocks, the rest is checked value by value
            for off in range(0, len(new), PAGE):
                o, n = old[off:off + PAGE], new[off:off + PAGE]
                if o != n:
                    res.match(base + off, o, n, None, pred)
                elif cmp == "unchanged":
                    res.blocks.append((base + off, n))
    page_addr, page = -1, b""
    for a, old in zip(prev.addrs, prev.vals):  # mostly sorted, so each page is read about once
        p_addr = a & ~(PAGE - 1)
        if p_addr != page_addr:
            page_addr, page = p_addr, target.pread(p_addr, PAGE) or b""
        raw = page[a - p_addr:a - p_addr + prev.size]
        if len(raw) == prev.size and pred(old, new := unpack(prev.t, raw)):
            res.addrs.append(a)
            res.vals.append(new)
    return res


# ---------- session ----------

class Session:
    def __init__(self, token: str):
        self.token = token
        self.authed = False
        self.target: Target | None = None
        self.results: Results | None = None
        self.frozen: dict[int, tuple[str, bytes]] = {}  # address -> (type, bytes to keep writing)
        self.lock = threading.Lock()  # guards target and frozen against the freezer thread
        self.stopped = threading.Event()
        self.freezer: threading.Thread | None = None

    def detach(self):
        with self.lock:
            if self.target:
                self.target.close()
            self.target = None
            self.frozen.clear()
        self.results = None

    def close(self):
        self.stopped.set()
        self.detach()

    def freeze_loop(self):
        while not self.stopped.wait(FREEZE_EVERY):
            with self.lock:
                for addr, (_, data) in list(self.frozen.items()):
                    try:
                        self.target.write(addr, data)
                    except Error as e:  # unmapped now, or process gone: stop freezing it
                        log.info("unfreeze %s: %s", hex(addr), e)
                        del self.frozen[addr]

    def attached(self) -> Target:
        if not self.target:
            raise Error("not_attached", "attach to a process first")
        return self.target

    def scanned(self) -> Results:
        if not self.results:
            raise Error("no_scan", "run scan first")
        return self.results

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
            self.detach()
            self.target = target
            return {"pid": target.pid, "name": target.name}
        if method == "detach":
            self.detach()
            return {}
        if method == "regions":
            return {"regions": [{"start": hex(s), "end": hex(e), "perms": perms, "path": path}
                                for s, e, perms, path in self.attached().regions()]}
        if method == "scan":
            self.results = first_scan(self.attached(), parse_type(p), p)
            return {"count": len(self.results)}
        if method == "next_scan":
            prev = self.scanned()
            self.results = next_scan(self.attached(), prev, p)
            return {"count": len(self.results)}
        if method == "results":
            res, target = self.scanned(), self.attached()
            offset = max(0, param(p, "offset", int, 0))
            limit = min(max(0, param(p, "limit", int, 100)), 1000)
            rows = []
            for a, prev in islice(res.items(offset), limit):
                try:
                    value = unpack(res.t, target.read(a, res.size))
                except Error:
                    value = None
                rows.append({"address": hex(a), "value": num(value), "previous": num(prev),
                             "frozen": a in self.frozen})
            return {"count": len(res), "type": res.t, "results": rows}
        if method == "read":
            size = param(p, "size", int)
            if not 0 < size <= 65536:
                raise Error("bad_request", "size must be 1..65536")
            return {"hex": self.attached().read(parse_address(p), size).hex()}
        if method == "write":
            addr, t = parse_address(p), parse_type(p)
            self.attached().write(addr, pack(t, param(p, "value", (int, float))))
            return {}
        if method == "freeze":
            addr, t = parse_address(p), parse_type(p)
            data = pack(t, param(p, "value", (int, float)))
            self.attached().write(addr, data)  # fail now, not silently in the loop
            with self.lock:
                self.frozen[addr] = (t, data)
            if not self.freezer:
                self.freezer = threading.Thread(target=self.freeze_loop, daemon=True)
                self.freezer.start()
            return {}
        if method == "unfreeze":
            with self.lock:
                self.frozen.pop(parse_address(p), None)
            return {}
        if method == "frozen":
            with self.lock:
                items = sorted(self.frozen.items())
            return {"frozen": [{"address": hex(a), "type": t, "value": num(unpack(t, d))} for a, (t, d) in items]}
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

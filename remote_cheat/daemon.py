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
import sys
import threading
import time
from array import array
from itertools import islice
from pathlib import Path

VERSION = 1
MAX_LINE = 1 << 20
CHUNK = 1 << 18  # bound work between progress and memory checks
UNDO_LIMIT = 128 << 20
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
    if isinstance(v, bool) or not isinstance(v, kind) or (isinstance(v, float) and not math.isfinite(v)):
        raise Error("bad_request", f"param '{name}' has wrong type")
    return v


def parse_address(params: dict) -> int:
    v = param(params, "address", (str, int))
    try:
        addr = int(v, 16) if isinstance(v, str) else v
    except ValueError:
        raise Error("bad_request", "address must be a hex string") from None
    if not 0 <= addr < 1 << 63:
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


def list_processes(filt: str, only_pid: int | None = None) -> list[dict]:
    out = []
    if only_pid == 0:
        return out
    for d in Path("/proc").iterdir() if only_pid is None else [Path(f"/proc/{only_pid}")]:
        if not d.name.isdigit():
            continue
        name, cmdline = read_text(d / "comm"), read_text(d / "cmdline")[:200]
        if name and (filt.lower() in name.lower() or filt.lower() in cmdline.lower()):
            out.append({"pid": int(d.name), "name": name, "cmdline": cmdline})
    return sorted(out, key=lambda p: p["pid"])


class Target:
    """An attached process, accessed through /proc/<pid>/mem (needs ptrace-level permission)."""

    def __init__(self, pid: int, read_only: bool = False):
        self.pid = pid
        self.name = read_text(Path(f"/proc/{pid}/comm"))
        try:
            self.fd = os.open(f"/proc/{pid}/mem", os.O_RDONLY if read_only else os.O_RDWR)
        except FileNotFoundError:
            raise Error("no_such_process", f"no process {pid}") from None
        except PermissionError:
            raise Error("permission_denied", f"cannot access {pid}. Check permissions or try Practice.") from None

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


class Practice:
    """A private, resettable game board. No OS process or real addresses involved."""

    name = "Practice"
    pid = 0

    def __init__(self):
        self.data = bytearray(PAGE)
        struct.pack_into("=iifi", self.data, 64, 100, 25, 1.5, 100)  # last value is a decoy

    def close(self):
        pass

    def regions(self):
        return [(0, PAGE, "rw", "practice")]

    def read(self, addr, size):
        if addr + size > PAGE:
            raise Error("io_error", "outside practice board")
        return bytes(self.data[addr:addr + size])

    pread = read

    def write(self, addr, data):
        if addr + len(data) > PAGE:
            raise Error("io_error", "outside practice board")
        self.data[addr:addr + len(data)] = data

    def play(self, action):
        hp, coins, speed = struct.unpack_from("=iif", self.data, 64)
        if action == "hit":
            self.write(64, pack("i32", max(0, hp - 13)))
        elif action == "heal":
            self.write(64, pack("i32", min(100, hp + 13)))
        elif action == "collect":
            self.write(68, pack("i32", coins + 5))
        elif action == "boost":
            self.write(72, pack("f32", 1.5 if speed >= 3 else speed + 0.25))
        elif action != "status":
            raise Error("bad_request", "use hit, heal, collect, boost or status")
        hp, coins, speed = struct.unpack_from("=iif", self.data, 64)
        return {"health": hp, "coins": coins, "speed": num(speed)}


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
    if sum(k in p for k in ("cmp", "delta", "value", "min")) > 1 or ("min" in p) != ("max" in p):
        raise Error("bad_request", "give one value, range, delta or comparison")
    if "tolerance" in p and "value" not in p:
        raise Error("bad_request", "tolerance needs a value")
    if "delta" in p:
        if first:
            raise Error("bad_request", "delta needs a previous scan")
        delta = param(p, "delta", (int, float) if t.startswith("f") else int)
        if delta == 0:
            return "unchanged", None, CMPS["unchanged"]
        return "delta", None, lambda old, new: new - old == delta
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
        self.block_bytes = 0
        self.addrs, self.vals = array("Q"), array(self.code)

    def __len__(self):
        return len(self.addrs) + self.block_bytes // self.size

    def block(self, addr: int, data: bytes):
        self.blocks.append((addr, data))
        self.block_bytes += len(data)

    def storage(self):
        return (self.block_bytes + 128 * len(self.blocks) + sys.getsizeof(self.addrs)
                + sys.getsizeof(self.vals))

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
            if new.startswith(needle) and new == needle * (len(new) // self.size):
                self.block(base, new)
                return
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


def first_scan(target, res: Results, p: dict, budget: int):
    cmp, needle, pred = build_match(res.t, p, first=True)
    regions = target.regions()
    total = sum(end - start for start, end, _, _ in regions)
    if cmp == "unknown" and total > budget:
        raise Error("too_large", "snapshot too large. Search a value or range instead")
    done = 0
    for start, end, _, _ in regions:
        for base in range(start, end, CHUNK):
            data = target.pread(base, min(CHUNK, end - base))
            if data is None:
                done += end - base
                break  # region vanished or unreadable: skip it
            if cmp == "unknown":
                res.block(base, data)
            else:
                res.match(base, data, data, needle, pred)
            done += len(data)
            yield done * 100 // total


def next_scan(target, res: Results, prev: Results, p: dict):
    cmp, needle, pred = build_match(prev.t, p, first=False)
    done, total = 0, len(prev)
    for base, old in prev.blocks:
        done += len(old) // prev.size
        new = target.pread(base, len(old))
        if new is None:
            yield done * 100 // total
            continue
        if cmp is None:
            res.match(base, new, new, needle, pred)
        elif new == old:  # nothing in this block moved
            if cmp == "unchanged":
                res.block(base, old)
        else:  # compare page by page: untouched pages stay blocks, the rest is checked value by value
            for off in range(0, len(new), PAGE):
                o, n = old[off:off + PAGE], new[off:off + PAGE]
                if o != n:
                    res.match(base + off, o, n, None, pred)
                elif cmp == "unchanged":
                    res.block(base + off, n)
        yield done * 100 // total
    page_addr, page = -1, b""
    for a, old in zip(prev.addrs, prev.vals):  # mostly sorted, so each page is read about once
        done += 1
        if done % 8192 == 0:
            yield done * 100 // total
        p_addr = a & ~(PAGE - 1)
        if p_addr != page_addr:
            page_addr, page = p_addr, target.pread(p_addr, PAGE) or b""
        raw = page[a - p_addr:a - p_addr + prev.size]
        if len(raw) == prev.size and pred(old, new := unpack(prev.t, raw)):
            res.addrs.append(a)
            res.vals.append(new)
    if total:
        yield 100


# ---------- session ----------

class Session:
    def __init__(self, token: str, only_pid=None, read_only=False):
        self.token = token
        self.only_pid, self.read_only = only_pid, read_only
        self.authed = False
        self.target: Target | Practice | None = None
        self.results: Results | None = None
        self.previous: Results | None = None
        self.pending = None
        self.watches: dict[int, tuple[str, str]] = {}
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
        self.results = self.previous = self.pending = None
        self.watches.clear()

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

    def attached(self) -> Target | Practice:
        if not self.target:
            raise Error("not_attached", "attach to a process first")
        return self.target

    def scanned(self) -> Results:
        if self.results is None:
            raise Error("no_scan", "run scan first")
        return self.results

    def scan(self, p, first):
        target = self.attached()
        res = Results(parse_type(p) if first else self.scanned().t)
        budget = mem_available() // 2
        steps = first_scan(target, res, p, budget) if first else next_scan(target, res, self.results, p)
        for progress in steps:
            if res.storage() > budget:
                raise Error("too_large", "too many matches. Try a narrower range")
            yield progress
        self.previous = None
        if not first and self.results.storage() <= min(UNDO_LIMIT, budget):
            self.previous = self.results
        self.results = res

    def advance(self, incremental):
        if self.pending is None:
            raise Error("no_scan", "no scan in progress")
        job, self.pending = self.pending, None
        deadline = time.monotonic() + 0.12
        for progress in job:
            if incremental and time.monotonic() >= deadline:
                self.pending = job
                return {"progress": min(progress, 99)}
        return {"count": len(self.results), "can_undo": self.previous is not None}

    def row(self, addr, t):
        try:
            value = unpack(t, self.attached().read(addr, struct.calcsize(TYPES[t])))
        except Error:
            value = None
        return {"address": hex(addr), "value": num(value), "frozen": addr in self.frozen}

    def handle(self, method: str, p: dict) -> dict:
        if method == "hello":
            if not hmac.compare_digest(str(p.get("token", "")).encode(), self.token.encode()):
                raise Error("unauthorized", "bad token")
            if p.get("version") != VERSION:
                raise Error("bad_request", f"unsupported version, server speaks {VERSION}")
            self.authed = True
            return {"server": "remote-cheat", "version": VERSION, "read_only": self.read_only,
                    "practice_only": self.only_pid == 0, "features": ["steps", "watch", "practice", "delta"]}
        if not self.authed:
            raise Error("unauthorized", "send hello first")

        if method == "ping":
            return {}
        if method == "scan_step":
            return self.advance(True)
        if method == "cancel_scan":
            self.pending = None
            return {}
        if self.pending and method not in ("detach", "unfreeze", "unfreeze_all"):
            raise Error("busy", "finish or cancel the scan first")
        if self.read_only and method in ("write", "freeze"):
            raise Error("permission_denied", "daemon is read-only")
        if method == "processes":
            return {"processes": list_processes(param(p, "filter", str, ""), self.only_pid)}
        if method in ("attach", "practice"):
            if method == "practice":
                target = Practice()
            else:
                pid = param(p, "pid", int)
                if pid <= 0 or (self.only_pid is not None and pid != self.only_pid):
                    raise Error("permission_denied", "this process is outside the daemon's scope")
                target = Target(pid, self.read_only)
            self.detach()
            self.target = target
            return {"pid": target.pid, "name": target.name}
        if method == "play":
            if not isinstance(self.target, Practice):
                raise Error("bad_request", "open practice first")
            with self.lock:
                board = self.target.play(param(p, "action", str, "status"))
            goals = {64: ("health", "i32"), 68: ("coins", "i32"), 72: ("speed", "f32")}
            board["found"] = [name for a, (name, t) in goals.items()
                              if a in self.watches and self.watches[a][1] == t]
            return board
        if method == "detach":
            self.detach()
            return {}
        if method == "regions":
            return {"regions": [{"start": hex(s), "end": hex(e), "perms": perms, "path": path}
                                for s, e, perms, path in self.attached().regions()]}
        if method in ("scan", "next_scan"):
            incremental = p.get("incremental", False)
            if not isinstance(incremental, bool):
                raise Error("bad_request", "incremental must be boolean")
            self.pending = self.scan(p, method == "scan")
            return self.advance(incremental)
        if method == "undo":
            if self.previous is None:
                raise Error("no_scan", "no filter available to undo")
            self.results, self.previous = self.previous, None
            return {"count": len(self.results), "can_undo": False}
        if method == "reset_scan":
            self.results = self.previous = None
            return {}
        if method == "results":
            res = self.scanned()
            offset = min(len(res), max(0, param(p, "offset", int, 0)))
            limit = min(max(0, param(p, "limit", int, 100)), 1000)
            rows = [dict(self.row(a, res.t), previous=num(prev)) for a, prev in islice(res.items(offset), limit)]
            return {"count": len(res), "type": res.t, "results": rows}
        if method == "watch":
            addr, t = parse_address(p), parse_type(p)
            name = param(p, "name", str).strip()
            if not name.isprintable() or not 1 <= len(name) <= 48:
                raise Error("bad_request", "name must be 1–48 printable characters")
            if len(self.watches) >= 100 and addr not in self.watches:
                raise Error("too_large", "watchlist full (100)")
            self.attached().read(addr, struct.calcsize(TYPES[t]))
            self.watches[addr] = (name, t)
            return {}
        if method == "unwatch":
            self.watches.pop(parse_address(p), None)
            return {}
        if method == "watches":
            return {"watches": [dict(self.row(a, t), name=name, type=t)
                                for a, (name, t) in self.watches.items()]}
        if method == "read":
            size = param(p, "size", int)
            if not 0 < size <= 65536:
                raise Error("bad_request", "size must be 1..65536")
            return {"hex": self.attached().read(parse_address(p), size).hex()}
        if method == "write":
            addr, t = parse_address(p), parse_type(p)
            if addr in self.frozen:
                raise Error("bad_request", "value is frozen. Update the freeze or unfreeze first")
            self.attached().write(addr, pack(t, param(p, "value", (int, float))))
            return {}
        if method == "freeze":
            addr, t = parse_address(p), parse_type(p)
            data = pack(t, param(p, "value", (int, float)))
            with self.lock:
                self.attached().write(addr, data)
                self.frozen[addr] = (t, data)
            if not self.freezer:
                self.freezer = threading.Thread(target=self.freeze_loop, daemon=True)
                self.freezer.start()
            return {}
        if method in ("unfreeze", "unfreeze_all"):
            with self.lock:
                if method == "unfreeze_all":
                    self.frozen.clear()
                else:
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
        session = Session(self.server.token, self.server.only_pid, self.server.read_only)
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

    def __init__(self, addr, token: str, only_pid=None, read_only=False):
        super().__init__(addr, Handler)
        self.token = token
        self.only_pid, self.read_only = only_pid, read_only


def main():
    ap = argparse.ArgumentParser(description="remote-cheat daemon")
    ap.add_argument("--host", default="127.0.0.1", help="bind address (0.0.0.0 to allow your phone)")
    ap.add_argument("--port", type=int, default=7777)
    scope = ap.add_mutually_exclusive_group()
    scope.add_argument("--pid", type=int, help="limit process listing and attachment to this PID")
    scope.add_argument("--practice-only", action="store_true", help="disable access to OS processes")
    ap.add_argument("--read-only", action="store_true", help="disable writes and freezes")
    ap.add_argument("--token", default=os.environ.get("REMOTE_CHEAT_TOKEN"),
                    help="shared secret (default: $REMOTE_CHEAT_TOKEN or a random one)")
    args = ap.parse_args()
    if args.pid is not None and args.pid <= 0:
        ap.error("--pid must be positive")
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    token = args.token or secrets.token_urlsafe(12)
    with Server((args.host, args.port), token, 0 if args.practice_only else args.pid, args.read_only) as srv:
        log.info("listening on %s:%d", args.host, args.port)
        if not args.token:
            print(f"Session token: {token}", flush=True)
        try:
            srv.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()

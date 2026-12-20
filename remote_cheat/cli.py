#!/usr/bin/env python3
"""remote-cheat terminal client. See PROTOCOL.md."""

import argparse
import cmd
import itertools
import json
import os
import shlex
import socket

TYPES = ("i8", "u8", "i16", "u16", "i32", "u32", "i64", "u64", "f32", "f64")


class RemoteError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(f"{code}: {message}")
        self.code = code


class Client:
    def __init__(self, host: str, port: int, token: str):
        self.sock = socket.create_connection((host, port), timeout=10)
        self.sock.settimeout(None)  # scans can take a while
        self.file = self.sock.makefile("rwb")
        self.ids = itertools.count(1)
        self.call("hello", token=token, version=1)

    def call(self, method: str, **params):
        rid = next(self.ids)
        self.file.write(json.dumps({"id": rid, "method": method, "params": params}).encode() + b"\n")
        self.file.flush()
        line = self.file.readline()
        if not line:
            raise ConnectionError("daemon closed the connection")
        resp = json.loads(line)
        if resp.get("id") != rid:
            raise ConnectionError("response id mismatch")
        if "error" in resp:
            raise RemoteError(resp["error"]["code"], resp["error"]["message"])
        return resp["result"]

    def close(self):
        self.sock.close()


CMPS = ("changed", "unchanged", "increased", "decreased")


def parse_value(t: str, s: str):
    return float(s) if t.startswith("f") else int(s, 0)


def parse_match(t: str, s: str) -> dict:
    """'100' exact, '10..20' range, '1.5~0.1' value with tolerance, 'changed' etc. compared to last scan."""
    if s in CMPS:
        return {"cmp": s}
    if ".." in s:
        lo, hi = s.split("..")
        return {"min": parse_value(t, lo), "max": parse_value(t, hi)}
    if "~" in s:
        v, tol = s.split("~")
        return {"value": parse_value(t, v), "tolerance": float(tol)}
    return {"value": parse_value(t, s)}


class Shell(cmd.Cmd):
    intro = "Connected. Type help or ? to list commands."
    prompt = "cheat> "

    def __init__(self, client: Client):
        super().__init__()
        self.c = client
        self.scan_type = "i32"

    def onecmd(self, line):
        try:
            return super().onecmd(line)
        except RemoteError as e:
            print(f"error: {e}")
        except (ValueError, IndexError):
            print("bad arguments, see: help " + (line.split() or [""])[0])

    def emptyline(self):
        pass

    def do_ps(self, arg):
        "ps [filter]          list processes"
        for p in self.c.call("processes", filter=arg.strip())["processes"]:
            print(f"{p['pid']:>7}  {p['name']:<16} {p['cmdline'][:60]}")

    def do_attach(self, arg):
        "attach <pid>         attach to a process"
        r = self.c.call("attach", pid=int(arg))
        print(f"attached to {r['pid']} ({r['name']})")
        self.prompt = f"cheat[{r['pid']}]> "

    def do_detach(self, arg):
        "detach               detach from the process"
        self.c.call("detach")
        self.prompt = "cheat> "

    def do_regions(self, arg):
        "regions              list writable memory regions"
        for r in self.c.call("regions")["regions"]:
            print(f"{r['start']:>14}-{r['end']:<14} {r['perms']} {r['path']}")

    def do_scan(self, arg):
        """scan <what> [type]  new scan. what: 100 | 10..20 | 1.5~0.1 | ? (unknown value, snapshot)
                     type: i8 u8 i16 u16 i32 u32 i64 u64 f32 f64, default i32"""
        a = shlex.split(arg)
        t = a[1] if len(a) > 1 else "i32"
        if t not in TYPES:
            raise ValueError(t)
        params = {} if a[0] == "?" else parse_match(t, a[0])
        print(f"{self.c.call('scan', type=t, **params)['count']} matches")
        self.scan_type = t

    def do_next(self, arg):
        """next <what>        narrow the matches. what: 100 | 10..20 | 1.5~0.1 |
                     changed | unchanged | increased | decreased (vs the last scan)"""
        print(f"{self.c.call('next_scan', **parse_match(self.scan_type, arg.strip()))['count']} matches")

    def do_list(self, arg):
        "list [limit] [offset]  show matches: live value, value at last scan, * if frozen"
        a = [int(x) for x in arg.split()]
        r = self.c.call("results", limit=a[0] if a else 20, offset=a[1] if len(a) > 1 else 0)
        for row in r["results"]:
            mark = "*" if row["frozen"] else " "
            print(f"{row['address']:>16} {mark} {row['value']!s:>20}  (was {row['previous']})")
        print(f"({r['count']} total, {r['type']})")

    def do_read(self, arg):
        "read <address> <size>  hex dump"
        addr, size = arg.split()
        data = bytes.fromhex(self.c.call("read", address=addr, size=int(size, 0))["hex"])
        base = int(addr, 16)
        for i in range(0, len(data), 16):
            print(f"{base + i:016x}  {data[i:i + 16].hex(' ')}")

    def do_write(self, arg):
        "write <address> <value> [type]  write a value (type defaults to last scan type)"
        a = arg.split()
        t = a[2] if len(a) > 2 else self.scan_type
        if t not in TYPES:
            raise ValueError(t)
        self.c.call("write", address=a[0], type=t, value=parse_value(t, a[1]))
        print("ok")

    def do_freeze(self, arg):
        "freeze <address> <value> [type]  keep rewriting a value (type defaults to last scan type)"
        a = arg.split()
        t = a[2] if len(a) > 2 else self.scan_type
        if t not in TYPES:
            raise ValueError(t)
        self.c.call("freeze", address=a[0], type=t, value=parse_value(t, a[1]))
        print("frozen")

    def do_unfreeze(self, arg):
        "unfreeze <address>   stop freezing"
        self.c.call("unfreeze", address=arg.strip())
        print("ok")

    def do_frozen(self, arg):
        "frozen               list frozen values"
        for f in self.c.call("frozen")["frozen"]:
            print(f"{f['address']:>16}  {f['value']} ({f['type']})")

    def do_quit(self, arg):
        "quit                 exit"
        return True

    do_EOF = do_quit


def main():
    ap = argparse.ArgumentParser(description="remote-cheat terminal client")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=7777)
    ap.add_argument("--token", default=os.environ.get("REMOTE_CHEAT_TOKEN"), help="default: $REMOTE_CHEAT_TOKEN")
    args = ap.parse_args()
    if not args.token:
        ap.error("--token or REMOTE_CHEAT_TOKEN is required")
    try:
        client = Client(args.host, args.port, args.token)
    except (OSError, RemoteError) as e:
        raise SystemExit(f"cannot connect: {e}")
    try:
        Shell(client).cmdloop()
    except (KeyboardInterrupt, ConnectionError):
        print()
    finally:
        client.close()


if __name__ == "__main__":
    main()

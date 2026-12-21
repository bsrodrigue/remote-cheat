#!/usr/bin/env python3
"""End-to-end check: daemon + Python client against a live target process. Run: python3 test_e2e.py"""

import subprocess
import sys
import threading
import time
from pathlib import Path

root = Path(__file__).parent
sys.path.insert(0, str(root))
from remote_cheat import daemon  # noqa: E402
from remote_cheat.cli import Client, RemoteError  # noqa: E402

# A "game": holds an int32 in memory, lets us set/get it over stdin.
GAME = """
import ctypes, sys
ctypes.CDLL(None).prctl(0x59616d61, -1, 0, 0, 0)  # PR_SET_PTRACER_ANY, for yama ptrace_scope=1
hp, speed = ctypes.c_int32(0), ctypes.c_float(1.5)
print(ctypes.addressof(hp), ctypes.addressof(speed), flush=True)
for line in sys.stdin:
    cmd, *arg = line.split()
    if cmd == "set": hp.value = int(arg[0])
    print(hp.value, flush=True)
"""


def main():
    game = subprocess.Popen([sys.executable, "-c", GAME], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
    real_addr, speed_addr = map(int, game.stdout.readline().split())

    def game_cmd(line):
        game.stdin.write(line + "\n")
        game.stdin.flush()
        return int(game.stdout.readline())

    srv = daemon.Server(("127.0.0.1", 0), "s3cret", only_pid=game.pid)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    port = srv.server_address[1]
    try:
        try:
            Client("127.0.0.1", port, "wrong")
            raise AssertionError("bad token accepted")
        except RemoteError as e:
            assert e.code == "unauthorized"

        c = Client("127.0.0.1", port, "s3cret")
        assert [p["pid"] for p in c.call("processes")["processes"]] == [game.pid]
        assert "steps" in c.info["features"]
        try:
            c.call("attach", pid=game.pid + 1)
            raise AssertionError("outside PID scope")
        except RemoteError as e:
            assert e.code == "permission_denied"
        try:
            c.call("scan", type="i32", value=1)
            raise AssertionError("scan without attach")
        except RemoteError as e:
            assert e.code == "not_attached"

        c.call("attach", pid=game.pid)
        game_cmd("set 918273645")
        count = c.call("scan", type="i32", value=918273645)["count"]
        game_cmd("set 192837465")
        count = c.call("next_scan", value=192837465)["count"]
        rows = c.call("results", limit=1000)["results"]
        assert hex(real_addr) in [r["address"] for r in rows], rows
        print(f"found hp at {hex(real_addr)} among {count} match(es)")

        c.call("watch", address=hex(real_addr), type="i32", name="Health")
        game_cmd("set 192837452")
        assert c.call("next_scan", delta=13)["count"] == 0
        assert c.call("results")["results"] == []
        assert c.call("undo")["count"] == count
        assert c.call("next_scan", delta=-13)["count"] >= 1
        assert hex(real_addr) in [r["address"] for r in c.call("results")["results"]]
        assert c.call("watches")["watches"][0]["value"] == 192837452

        c.call("write", address=hex(real_addr), type="i32", value=9999)
        assert game_cmd("get") == 9999
        assert c.call("read", address=hex(real_addr), size=4)["hex"] == (9999).to_bytes(4, sys.byteorder).hex()

        try:
            c.call("write", address=hex(real_addr), type="u8", value=300)
            raise AssertionError("out of range accepted")
        except RemoteError as e:
            assert e.code == "bad_request"

        def found(addr):
            count = c.call("results", limit=0)["count"]
            for off in range(0, count, 1000):
                rows = c.call("results", offset=off, limit=1000)["results"]
                if hex(addr) in [r["address"] for r in rows]:
                    return True
            return False

        # unknown initial value, then narrow by how it moved
        game_cmd("set 1000")
        snap = c.call("scan", type="i32")["count"]
        game_cmd("set 2000")
        count = c.call("next_scan", cmp="increased")["count"]
        game_cmd("set 1500")
        count = c.call("next_scan", cmp="decreased")["count"]
        count = c.call("next_scan", cmp="unchanged")["count"]
        game_cmd("set 1501")
        count = c.call("next_scan", cmp="changed")["count"]
        assert found(real_addr), count
        print(f"unknown scan: {snap} values -> {count} after increased/decreased/unchanged/changed")
        row = next(r for r in c.call("results", limit=1000)["results"] if r["address"] == hex(real_addr))
        assert (row["value"], row["previous"]) == (1501, 1501), row

        # unchanged on a fresh snapshot keeps untouched pages as blocks
        c.call("scan", type="i32")
        assert c.call("next_scan", cmp="unchanged")["count"] > 0
        assert found(real_addr)

        # float tolerance and ranges
        reply = c.call("scan", type="f32", value=1.5001, tolerance=0.01, incremental=True)
        while "progress" in reply:
            assert 0 <= reply["progress"] < 100
            reply = c.call("scan_step")
        assert found(speed_addr)
        assert c.call("watches")["watches"][0]["type"] == "i32"
        c.call("scan", type="f32", min=1.4, max=1.6)
        assert found(speed_addr)
        c.call("next_scan", value=1.5)
        assert found(speed_addr)
        c.call("scan", type="i32", min=1400, max=1600)
        assert found(real_addr)
        for bad in ({"cmp": "changed"}, {"min": 5, "max": 1}, {"value": 1, "tolerance": -1}):
            try:
                c.call("scan", type="i32", **bad)
                raise AssertionError(f"accepted {bad}")
            except RemoteError as e:
                assert e.code == "bad_request"

        # freeze keeps rewriting the value
        c.call("freeze", address=hex(real_addr), type="i32", value=777)
        game_cmd("set 5")
        time.sleep(0.2)
        assert game_cmd("get") == 777
        assert c.call("frozen")["frozen"] == [{"address": hex(real_addr), "type": "i32", "value": 777}]
        c.call("unfreeze", address=hex(real_addr))
        game_cmd("set 5")
        time.sleep(0.2)
        assert game_cmd("get") == 5
        c.call("freeze", address=hex(real_addr), type="i32", value=1)
        c.call("detach")  # detaching drops freezes
        assert c.call("frozen")["frozen"] == []
        assert c.call("watches")["watches"] == []
        c.close()
        print("OK")
    finally:
        game.kill()
        game.wait()
        srv.shutdown()
        srv.server_close()


if __name__ == "__main__":
    main()

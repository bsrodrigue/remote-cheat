"""Offline regression checks. No sockets or OS process access required."""
import unittest
from contextlib import redirect_stdout
from io import StringIO
from unittest.mock import patch

from remote_cheat import daemon
from remote_cheat.cli import Shell


class SessionTest(unittest.TestCase):
    def setUp(self):
        self.session = daemon.Session("demo", only_pid=0)
        self.addCleanup(self.session.close)
        self.info = self.call("hello", version=1, token="demo")
        self.call("practice")

    def call(self, method, **params):
        return self.session.handle(method, params)

    def rejects(self, code, method, **params):
        with self.assertRaises(daemon.Error) as ctx:
            self.call(method, **params)
        self.assertEqual(ctx.exception.code, code)

    def test_undo_empty_and_delta(self):
        self.assertEqual(self.call("scan", type="i32", value=100)["count"], 2)
        self.call("play", action="hit")
        self.assertEqual(self.call("next_scan", delta=13), {"count": 0, "can_undo": True})
        self.assertEqual(self.call("results")["results"], [])
        self.assertEqual(self.call("undo")["count"], 2)
        self.rejects("no_scan", "undo")
        self.assertEqual(self.call("next_scan", delta=-13)["count"], 1)
        self.assertEqual(self.call("results")["results"][0]["value"], 87)
        self.call("reset_scan")
        self.rejects("no_scan", "results")
        self.rejects("no_scan", "undo")

    def test_progress_and_cancellation(self):
        self.call("scan", type="i32", value=100)
        with patch.object(daemon.time, "monotonic", side_effect=[0, 1]):
            step = self.call("scan", type="u8", incremental=True)
        self.assertIn("progress", step)
        self.rejects("busy", "next_scan", cmp="changed")
        self.call("cancel_scan")
        self.assertEqual(self.call("results")["count"], 2)
        self.rejects("no_scan", "scan_step")
        with patch.object(daemon.time, "monotonic", side_effect=[0, 1]):
            self.call("scan", type="u8", incremental=True)
        self.assertEqual(self.call("scan_step")["count"], daemon.PAGE)
        self.call("play", action="collect")
        self.assertEqual(self.call("next_scan", delta=5)["count"], 1)

    def test_dense_pages_and_budget(self):
        with patch.object(daemon, "CHUNK", 256):
            count = self.call("scan", type="u8", value=0)["count"]
        self.assertGreater(count, 4000)
        self.assertEqual(self.session.results.block_bytes, daemon.PAGE - 256)
        self.assertLess(len(self.session.results.addrs), 256)
        self.assertEqual(len(self.call("results", offset=count - 2)["results"]), 2)
        with patch.object(daemon, "mem_available", return_value=1024):
            self.rejects("too_large", "scan", type="u8")
            self.rejects("too_large", "scan", type="u8", value=0)
            self.rejects("too_large", "next_scan", cmp="unchanged")
        self.assertEqual(self.call("results", limit=0)["count"], count)
        with patch.object(daemon, "UNDO_LIMIT", 1):
            self.assertFalse(self.call("next_scan", cmp="changed")["can_undo"])
        self.rejects("no_scan", "undo")

    def test_watches_follow_target_not_search(self):
        self.call("scan", type="i32", value=25)
        addr = self.call("results")["results"][0]["address"]
        self.call("watch", address=addr, type="i32", name="Gold")
        self.call("scan", type="f32", value=1.5)
        self.assertEqual(self.call("play", action="collect")["found"], ["coins"])
        self.assertEqual(self.call("watches")["watches"][0]["value"], 30)
        self.call("freeze", address=addr, type="i32", value=50)
        self.assertTrue(self.call("watches")["watches"][0]["frozen"])
        self.call("unfreeze_all")
        self.assertEqual(self.call("frozen")["frozen"], [])
        self.call("unwatch", address=addr)
        self.assertEqual(self.call("watches")["watches"], [])
        self.call("watch", address=addr, type="i32", name="Coins")
        self.call("practice")
        self.assertEqual(self.call("watches")["watches"], [])
        self.assertEqual(self.call("play")["coins"], 25)

    def test_limits(self):
        self.assertEqual(self.call("processes")["processes"], [])
        self.rejects("permission_denied", "attach", pid=1)
        self.rejects("bad_request", "watch", name=" ", type="i32", address="0")
        self.rejects("bad_request", "scan", type="i32", delta=1)
        self.rejects("bad_request", "scan", type="f32", value=float("inf"))
        self.rejects("bad_request", "scan", type="u8", value=0, min=0, max=10)
        self.session.read_only = True
        for method in ("write", "freeze"):
            self.rejects("permission_denied", method, address="0", value=10, type="i32")

    def test_cli(self):
        shell = Shell(self)
        with redirect_stdout(StringIO()) as output:
            for command in ("practice", "scan 100", "play hit", "next delta=-13", "undo",
                            "history", "scan 1.5 f32", "detach"):
                shell.onecmd(command)
        self.assertIn("delta=-13 → 1 match", output.getvalue())
        self.assertEqual(shell.scan_type, "i32")
        self.assertFalse(shell.history)


if __name__ == "__main__":
    unittest.main()

# remote-cheat

Memory scanner and editor for games running on Linux, controlled over the network. A daemon on the game
machine finds and rewrites values such as health or gold in a running process, and a terminal client or an
Android app drives it over TCP.

```
 Android app ──┐
               ├── TCP, JSON lines ──> remote-cheat-daemon ──> /proc/<pid>/mem ──> game memory
 remote-cheat ─┘
```

The daemon reads and writes the game's memory through `/proc/<pid>/mem`, so the game keeps running and no
debugger is attached. It uses only the Python standard library.

## Install

Requires Linux and Python 3.10 or newer.

```sh
uv tool install remote-cheat      # or: pipx install remote-cheat
```

This installs two commands:

| Command | What it is |
| --- | --- |
| `remote-cheat-daemon` | The server. Runs on the machine where the game runs |
| `remote-cheat` | The terminal client |

From a clone of the repository: `uv tool install .`, or run without installing with
`python3 -m remote_cheat.daemon` and `python3 -m remote_cheat.cli`.

## Try the practice board

Start `python3 -m remote_cheat.daemon --practice-only`. This mode disables process access.
In a second terminal run `python3 -m remote_cheat.cli --token TOKEN` using the printed token.
Each connection gets its own board with health, coins, speed and a decoy.

```text
cheat> practice
cheat[0]> scan 100
cheat[0]> play hit
cheat[0]> next increased
cheat[0]> undo
cheat[0]> next delta=-13
cheat[0]> list
cheat[0]> watch 0x40 Health
cheat[0]> play heal
cheat[0]> watches
```

Try finding coins with `play collect` and speed with `play boost`. Use `play` to check your
progress and `practice` to reset. Android has the same board under **Start practice**.

## Run the daemon

```sh
remote-cheat-daemon --pid 4242 --read-only
```

| Option | Default | Meaning |
| --- | --- | --- |
| `--host` | `127.0.0.1` | Address to listen on. Use `0.0.0.0` so a phone on your network can connect |
| `--port` | `7777` | TCP port |
| `--token` | `$REMOTE_CHEAT_TOKEN`, else random | Shared secret every client must send. Only generated tokens are printed |
| `--pid PID` | unrestricted | Limit process listing and attachment to this PID. Stop the daemon when that game exits, as PIDs can be reused |
| `--practice-only` | off | Serve only the built-in practice board. Mutually exclusive with `--pid` |
| `--read-only` | off | Reject write and freeze requests. Practice actions still work |

**Permissions.** Opening another process's memory needs the same permission as attaching a debugger:

- Games started by your own user work without root when `cat /proc/sys/kernel/yama/ptrace_scope` prints `0`.
- If the game disallows access, use the practice board or a local test program you control.

**Phone over USB.** With USB debugging enabled, use `adb reverse tcp:7777 tcp:7777`
and enter `127.0.0.1` in the app. No LAN listener is needed.

## Use the terminal client

```sh
remote-cheat --host 127.0.0.1 --token TOKEN   # or set REMOTE_CHEAT_TOKEN
```

For the editing example below, start the daemon without `--read-only`.

```
cheat> ps mygame                    # find the game's pid
cheat> attach 4242
cheat[4242]> scan 100               # health is 100 right now
cheat[4242]> next 87                # took damage in game, health is 87
cheat[4242]> list                   # a few addresses left
cheat[4242]> write 0x55d0c3a1b2c4 9999
cheat[4242]> freeze 0x55d0c3a1b2c4 9999   # and keep it there
```

No number on screen, like a health bar? Snapshot everything, then narrow by how it moved:

```
cheat[4242]> scan ? f32             # unknown value: snapshot all writable memory
cheat[4242]> next decreased         # took damage
cheat[4242]> next unchanged         # stood still for a bit
cheat[4242]> next increased         # healed
```

| Command | What it does |
| --- | --- |
| `ps [filter]` | List processes whose name or command line contains `filter` |
| `attach <pid>` / `detach` | Start or stop working on a process |
| `regions` | List the writable memory regions that scans read |
| `scan <what> [type]` | New scan. `what`: `100` exact, `10..20` range, `1.5~0.1` value ± tolerance, `?` unknown value. Types: `i8 u8 i16 u16 i32 u32 i64 u64 f32 f64`, default `i32` |
| `next <what>` | Narrow with a value, range, tolerance, `changed`, `unchanged`, `increased`, `decreased` or exact signed change (`delta=-5`) |
| `undo` / `history` | Restore the previous candidate set once when available / show the last 100 search steps for this target |
| `watch <address> "name" [type]` / `unwatch <address>` | Name, rename or remove a session bookmark. Removing a bookmark leaves freezes alone |
| `watches [live]` | Show watched values once or every second until Ctrl+C |
| `practice` / `play [action]` | Open/reset the training board or use `hit`, `heal`, `collect`, `boost`, `status` |
| `list [limit] [offset]` | Show matches: current value, value at the last scan, `*` if frozen |
| `read <address> <size>` | Hex dump of memory |
| `write <address> <value> [type]` | Write a value; the type defaults to the last scan's |
| `freeze <address> <value> [type]` / `unfreeze <address\|all>` / `frozen` | Keep rewriting a value every 50 ms, stop, list |
| `help`, `quit` | Help for each command, or leave |

**The workflow:** scan for the value you see on screen, change it in the game, run `next` with the new
value, and repeat until one or two addresses are left. Then write or freeze. Floats are rarely exactly what
the game shows: use a range or a tolerance (`scan 99.5..100.5 f32`).

## Android app

A native Android client (Kotlin, no extra libraries) with Search, Watchlist and History tabs,
live graphs and local profiles. Build and install instructions are in
[mobile/README.md](https://github.com/bsrodrigue/remote-cheat/blob/main/mobile/README.md).

## Protocol

Clients and daemon speak newline-delimited JSON over TCP, with a token handshake and fixed error codes.
Writing your own client takes a socket and a JSON parser: see
[PROTOCOL.md](https://github.com/bsrodrigue/remote-cheat/blob/main/PROTOCOL.md).

## Security

By default anyone with the token can read and rewrite the memory of every process the daemon's user
can debug. Run as a regular user and narrow access with `--pid`, `--read-only` or `--practice-only`.

- Traffic is plain TCP. Anyone on the same network can read the token. Use a network you trust, or an SSH tunnel.
- The daemon listens only on `127.0.0.1` unless you pass `--host`.

## Limits

- Scans are aligned to the type size.
- Each scan checks its estimated result storage against half the RAM available at its start.
  This is a per-scan estimate, not a global cap. Filters over a big snapshot can take tens of seconds.
  Press Ctrl+C in the CLI or tap Cancel during an incremental scan to keep your previous results.
- Undo retains at most one previous set after a filter, up to 128 MiB and subject to the scan budget.
  It restores candidates and their comparison values. It never rewinds game state.
- Frozen values are rewritten every 50 ms: a game can still read its own value in between.
- Values held by a game server (online games) or stored encrypted cannot be changed this way.
- Linux only.

## Development

```
remote_cheat/daemon.py           daemon: TCP server, sessions, memory scan and write
remote_cheat/cli.py              terminal client
mobile/                          Android app
PROTOCOL.md                      protocol specification
test_e2e.py                      end-to-end test against a live fake game
test_session.py                  offline practice, scan, session and CLI checks
daemon/daemon_repl_original.py   first version (python-ptrace REPL), kept for reference
```

```sh
python3 -m unittest -v test_session                # offline tests
python3 test_e2e.py                               # end-to-end test, no install needed
rm -rf dist && uv build                           # build sdist + wheel into dist/
uvx twine upload --repository testpypi dist/*     # rehearse on TestPyPI, then: uvx twine upload dist/*
```

Bump `version` in `pyproject.toml` before each release: PyPI never accepts the same version twice.

## License

MIT. See [LICENSE](https://github.com/bsrodrigue/remote-cheat/blob/main/LICENSE).

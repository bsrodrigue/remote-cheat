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

## Run the daemon

```sh
remote-cheat-daemon --host 0.0.0.0 --token pick-a-secret
```

| Option | Default | Meaning |
| --- | --- | --- |
| `--host` | `127.0.0.1` | Address to listen on. Use `0.0.0.0` so a phone on your network can connect |
| `--port` | `7777` | TCP port |
| `--token` | `$REMOTE_CHEAT_TOKEN`, else random | Shared secret every client must send. A random one is printed at startup |

**Permissions.** Opening another process's memory needs the same permission as attaching a debugger:

- Games started by your own user work without root when `cat /proc/sys/kernel/yama/ptrace_scope` prints `0`.
- Otherwise, run the daemon as root. `sudo` does not search `~/.local/bin`, so pass the full path:
  `sudo "$(command -v remote-cheat-daemon)" --host 0.0.0.0 --token pick-a-secret`

**Firewall.** On Fedora, open the port for your phone with `sudo firewall-cmd --add-port=7777/tcp`
(add `--permanent` to keep it after a reboot).

## Use the terminal client

```sh
remote-cheat --host 127.0.0.1 --token pick-a-secret   # or set REMOTE_CHEAT_TOKEN
```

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
| `next <what>` | Keep only the matches that pass: same forms as `scan` (except `?`), or `changed`, `unchanged`, `increased`, `decreased` |
| `list [limit] [offset]` | Show matches: current value, value at the last scan, `*` if frozen |
| `read <address> <size>` | Hex dump of memory |
| `write <address> <value> [type]` | Write a value; the type defaults to the last scan's |
| `freeze <address> <value> [type]` / `unfreeze <address>` / `frozen` | Keep rewriting a value every 50 ms, stop, list |
| `help`, `quit` | Help for each command, or leave |

**The workflow:** scan for the value you see on screen, change it in the game, run `next` with the new
value, and repeat until one or two addresses are left. Then write or freeze. Floats are rarely exactly what
the game shows: use a range or a tolerance (`scan 99.5..100.5 f32`).

## Android app

A native Android client (Kotlin, no libraries) with the same features, laid out like a chat: type a value
or tap a filter chip to scan, tap a result to write it, tap its lock to freeze it. Build and install instructions are in
[mobile/README.md](https://github.com/bsrodrigue/remote-cheat/blob/main/mobile/README.md).

## Protocol

Clients and daemon speak newline-delimited JSON over TCP, with a token handshake and fixed error codes.
Writing your own client takes a socket and a JSON parser: see
[PROTOCOL.md](https://github.com/bsrodrigue/remote-cheat/blob/main/PROTOCOL.md).

## Security

Anyone with the token can read and rewrite the memory of every process the daemon's user can debug; as root,
every process on the machine.

- Traffic is plain TCP. Anyone on the same network can read the token. Use a network you trust, or an SSH tunnel.
- The daemon listens only on `127.0.0.1` unless you pass `--host`.

## Limits

- Scans are aligned to the type size.
- An unknown-value scan keeps a copy of all the game's writable memory in the daemon, and is refused above half
  the free RAM. Filters over a big snapshot run in pure Python and can take tens of seconds.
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
daemon/daemon_repl_original.py   first version (python-ptrace REPL), kept for reference
```

```sh
python3 test_e2e.py                               # end-to-end test, no install needed
rm -rf dist && uv build                           # build sdist + wheel into dist/
uvx twine upload --repository testpypi dist/*     # rehearse on TestPyPI, then: uvx twine upload dist/*
```

Bump `version` in `pyproject.toml` before each release: PyPI never accepts the same version twice.

## License

MIT. See [LICENSE](https://github.com/bsrodrigue/remote-cheat/blob/main/LICENSE).

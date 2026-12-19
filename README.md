# remote-cheat

Memory scanner/editor for local games. A daemon on the game machine reads and writes game memory
(`/proc/<pid>/mem`); a terminal client and an Android app drive it over TCP. Protocol: [PROTOCOL.md](https://github.com/bsrodrigue/remote-cheat/blob/main/PROTOCOL.md).

```
remote_cheat/daemon.py   Python stdlib only, threaded TCP server
remote_cheat/cli.py      Python terminal client
mobile/                  Android app (Kotlin, no libraries)
test_e2e.py              end-to-end check against a live fake game
```

## Install

```sh
uv tool install .        # or: pip install --user .
```

This installs two commands, `remote-cheat-daemon` and `remote-cheat`. No dependencies.

## Run

```sh
# daemon: same user as the game with kernel.yama.ptrace_scope=0, or root
# (without installing: python3 -m remote_cheat.daemon / python3 -m remote_cheat.cli)
REMOTE_CHEAT_TOKEN=pick-a-secret remote-cheat-daemon --host 0.0.0.0   # 0.0.0.0 so the phone can reach it
sudo "$(command -v remote-cheat-daemon)" --host 0.0.0.0 --token pick-a-secret   # as root (sudo's PATH lacks ~/.local/bin)

# terminal client
REMOTE_CHEAT_TOKEN=pick-a-secret remote-cheat --host 127.0.0.1
cheat> ps mygame
cheat> attach 4242
cheat> scan 100          # health is 100
cheat> next 87           # took damage, health is 87
cheat> list
cheat> write 0x55d0c3a1b2c4 9999

# android
cd mobile && ./gradlew installDebug   # then enter the PC's LAN IP, port 7777 and the token
```

Typical loop: scan the current value → change it in game → `next` with the new value → repeat until a few
addresses remain → write.

## Test

```sh
python3 test_e2e.py
```

## Limits
- Plain TCP: the token and traffic are visible to anyone on the LAN. Use a trusted network (or an SSH tunnel).
- Exact-value scans only, aligned to the type size. No "changed/increased/unknown value" scans, no value freezing.
- Linux only.
# remote-cheat

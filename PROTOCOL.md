# remote-cheat protocol v1

## Transport
- TCP, default port `7777`.
- UTF-8 JSON, **one object per line** (`\n`-terminated). Max line: 1 MiB, longer lines close the connection.
- Strictly request → response, in order. One connection = one session (own attached process, own scan results).

## Messages
Request:
```json
{"id": 1, "method": "scan", "params": {"type": "i32", "value": 100}}
```
Success:
```json
{"id": 1, "result": {"count": 523}}
```
Error:
```json
{"id": 1, "error": {"code": "not_attached", "message": "attach to a process first"}}
```
`id` is any JSON value chosen by the client and echoed back. `params` may be omitted when empty.

Addresses are always **hex strings** (`"0x7ffd3a2c10"`), never JSON numbers.

## Value types
`i8 u8 i16 u16 i32 u32 i64 u64 f32 f64`, native byte order. Scans are aligned to the type size.

## Handshake
The first request must be `hello`. Anything else, or a wrong token, gets `unauthorized` and the connection is closed.

| method | params | result |
|---|---|---|
| `hello` | `token`, `version` (=1) | `server`, `version`, `features`, `read_only`, `practice_only` |

New daemons advertise `features: ["steps", "watch", "practice", "delta"]`. Older v1 daemons omit these
fields. Use synchronous searches and the original methods when features are absent. In particular,
never send a delta to an older daemon. `read_only` disables writes and freezes. In `practice_only`
mode the process list is empty and all OS attachments are denied.

## Methods
| method | params | result |
|---|---|---|
| `ping` | – | `{}` |
| `processes` | `filter`? (substring of name/cmdline) | `processes: [{pid, name, cmdline}]` |
| `attach` | `pid` | `pid`, `name` |
| `detach` | – | `{}` |
| `regions` | – | `regions: [{start, end, perms, path}]` (scanned rw regions) |
| `practice` | – | `pid: 0`, `name: "Practice"`. Opens a fresh private practice board like a new attachment |
| `play` | `action`? (status, hit, heal, collect, boost) | `health`, `coins`, `speed`, `found` (names of correctly pinned counters) |
| `scan` | `type`, match (below), `incremental`? | `count`, `can_undo` or a progress reply. Replaces previous results on completion |
| `next_scan` | match, `incremental`? | `count`, `can_undo` or a progress reply. Keeps results that pass, with the scan's type |
| `scan_step` | – | Continue pending search. Same response as `scan` |
| `cancel_scan` | – | `{}`. Discards only the pending search |
| `undo` | – | `count`, `can_undo: false`. Restore candidates and comparison values before the last filter |
| `reset_scan` | – | `{}`. Clears candidates and undo. Keeps watches and freezes |
| `results` | `offset`=0, `limit`=100 (≤1000) | `count`, `type`, `results: [{address, value, previous, frozen}]` |
| `read` | `address`, `size` (≤65536) | `hex` |
| `write` | `address`, `type`, `value` | `{}` |
| `freeze` | `address`, `type`, `value` | `{}`. Writes now, then every 50 ms |
| `unfreeze` | `address` | `{}` |
| `unfreeze_all` | – | `{}`. Stops all freezes in this session |
| `frozen` | – | `frozen: [{address, type, value}]` |
| `watch` | `address`, `type`, `name` | `{}`. Add or update by address, up to 100 watches. Names must contain 1–48 printable characters |
| `unwatch` | `address` | `{}`. Remove a watch without affecting freezes |
| `watches` | – | `watches: [{address, type, name, value, frozen}]`. Live values, null if unavailable |

### Incremental scans

Scans remain synchronous by default. With `incremental: true`, a reply containing `progress` (0–99 percent)
means the daemon paused between chunks. Request `scan_step` until a reply contains `count`, or send
`cancel_scan`. Progress estimates bytes on the first pass and candidates on subsequent passes.
No work runs between requests. While paused only step, cancellation, ping, unfreeze operations and detach
are available. A failed or cancelled scan leaves the previous search and undo state intact.

### Matches
| params | keeps values that |
|---|---|
| `value` | equal `value` |
| `value`, `tolerance` | are within `value ± tolerance` (use it for floats) |
| `min`, `max` | are in `[min, max]` |
| none (`scan` only) | exist: an **unknown-value** scan, a snapshot of all writable memory |
| `cmp` (`next_scan` only) | `changed`, `unchanged`, `increased` or `decreased` since the last scan |
| `delta` (`next_scan` only) | current minus last scanned value equals the signed number exactly, including for floats |

In `results`, `value` is read live and `previous` is the value at the last scan; either is `null` if unreadable (or NaN/inf).
Zero matches is a valid result. Each scan can fail with `too_large` when estimated storage exceeds
half the available RAM at scan start. A filter retains one undo set up to the smaller of 128 MiB and
the current scan budget. Check `can_undo` before offering undo. Undo has no effect on game memory.

Watches, freezes and scan state belong to the connection. A successful `attach`, `practice`, `detach`
or disconnect clears them. Use `freeze` again to change a frozen value. A plain `write` to that address
returns `bad_request`. Poll `frozen` to notice dropped freezes when addresses become unwritable.

## Error codes
`bad_request`, `unauthorized`, `unknown_method`, `not_attached`, `no_scan`, `busy`, `too_large`, `no_such_process`, `permission_denied`, `io_error`, `internal`.

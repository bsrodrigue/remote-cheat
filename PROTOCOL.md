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
| `hello` | `token`, `version` (=1) | `server`, `version` |

## Methods
| method | params | result |
|---|---|---|
| `ping` | – | `{}` |
| `processes` | `filter`? (substring of name/cmdline) | `processes: [{pid, name, cmdline}]` |
| `attach` | `pid` | `pid`, `name` |
| `detach` | – | `{}` |
| `regions` | – | `regions: [{start, end, perms, path}]` (scanned rw regions) |
| `scan` | `type` + a match (below) | `count`. New scan, replaces previous results |
| `next_scan` | a match, or `cmp` | `count`. Keeps results that pass, with the scan's type |
| `results` | `offset`=0, `limit`=100 (≤1000) | `count`, `type`, `results: [{address, value, previous, frozen}]` |
| `read` | `address`, `size` (≤65536) | `hex` |
| `write` | `address`, `type`, `value` | `{}` |
| `freeze` | `address`, `type`, `value` | `{}`. Writes now, then every 50 ms |
| `unfreeze` | `address` | `{}` |
| `frozen` | – | `frozen: [{address, type, value}]` |

### Matches
| params | keeps values that |
|---|---|
| `value` | equal `value` |
| `value`, `tolerance` | are within `value ± tolerance` (use it for floats) |
| `min`, `max` | are in `[min, max]` |
| none (`scan` only) | exist: an **unknown-value** scan, a snapshot of all writable memory |
| `cmp` (`next_scan` only) | `changed`, `unchanged`, `increased` or `decreased` since the last scan |

In `results`, `value` is read live and `previous` is the value at the last scan; either is `null` if unreadable (or NaN/inf).
An unknown-value scan fails with `too_large` if the snapshot would exceed half the daemon machine's available RAM.

Frozen values belong to the connection: `attach`, `detach` and disconnecting drop them. A frozen address that becomes unwritable is dropped silently; poll `frozen` to notice.

## Error codes
`bad_request`, `unauthorized`, `unknown_method`, `not_attached`, `no_scan`, `too_large`, `no_such_process`, `permission_denied`, `io_error`, `internal`.

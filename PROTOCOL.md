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
| `scan` | `type`, `value` | `count`. New scan, replaces previous results |
| `next_scan` | `value` | `count`. Keeps results whose current value equals `value` |
| `results` | `offset`=0, `limit`=100 (≤1000) | `count`, `type`, `results: [{address, value}]` (live values) |
| `read` | `address`, `size` (≤65536) | `hex` |
| `write` | `address`, `type`, `value` | `{}` |

## Error codes
`bad_request`, `unauthorized`, `unknown_method`, `not_attached`, `no_scan`, `no_such_process`, `permission_denied`, `io_error`, `internal`.

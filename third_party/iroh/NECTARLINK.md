# iroh, patched

This is [iroh](https://crates.io/crates/iroh) 1.3.0 by the n0 team
(MIT OR Apache-2.0, see `LICENSE-BSD3` and the crate metadata), vendored
from the crates.io release with the changes below, each marked
"NectarLink patch" in the source. Tests, examples and dev-dependencies
were dropped; the library code is otherwise upstream's.

## Why

Upstream iroh keeps every multipath path alive with a ping every 5 seconds
(`HEARTBEAT_INTERVAL`) and abandons a path idle for 15 seconds
(`PATH_MAX_IDLE_TIMEOUT`). `QuicTransportConfigBuilder` refuses to relax
either: `default_path_keep_alive_interval` ignores values above 5s and
`default_path_max_idle_timeout` clamps to 15s.

Linktou is a phone that must stay reachable all day. On 2026-12-15/16 the
app was 38%, then 48%, of a full charge, background 1h29m, because each
path (direct, relay, IPv6 backup) pinged ~720 times an hour, screen off
included, and every path ping also reset the connection-level 20s
keep-alive timer, making that setting dead code.

## The changes

- `src/endpoint/quic.rs`: `default_path_keep_alive_interval` and
  `default_path_max_idle_timeout` honour the caller's value instead of
  ignoring/clamping it. Defaults are unchanged; Linktou sets 20s / 60s in
  `core/nectarlink-core/src/node.rs` (`bind_endpoint`).
- `src/socket.rs`: `RELAY_PATH_MAX_IDLE_TIMEOUT` 30s to 60s, matching the
  connection idle timeout Linktou configures, so a relay path survives
  between 20s keep-alives with two missed pings of margin.

Tradeoff, accepted: dead-path detection and direct-to-relay failover are
about 4x slower, and on some NATs a mapping may drop between pings and
fall back to relay or redial, so a ring can arrive a few seconds late on
those networks. Battery wins; the session layer still probes quiet links.

## Dropping it

Once upstream lets callers set path keep-alive/idle above 5s/15s (or
exposes a battery profile), remove this folder and the `[patch.crates-io]`
entry in the workspace `Cargo.toml`. The node.rs builder calls stay.

# iroh-relay, patched

This is [iroh-relay](https://crates.io/crates/iroh-relay) 1.3.0 by the n0
team (MIT OR Apache-2.0), vendored from the crates.io release with one
change, marked "NectarLink patch" in the source. Tests and
dev-dependencies were dropped; the library code is otherwise upstream's.

## The change

`src/quic.rs`: the QAD (QUIC address discovery) connection keep-alive is
20s instead of 25s, aligned with Linktou's 20s path keep-alive, so QAD
probes wake a phone's radio on the same cadence instead of their own
phase. See `third_party/iroh/NECTARLINK.md` for the battery background.

## Dropping it

Drop together with the patched `iroh` crate once upstream allows relaxed
path timers, or if the 5s phase difference stops mattering.

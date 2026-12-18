# Vendored: fm1-emu

A subset of [joakimeriksson/fm1-emu](https://github.com/joakimeriksson/fm1-emu), MIT licence (`LICENSE` here),
copied unchanged from commit `59842ca` (release 0.6.0), except that the crates' `Cargo.toml` files name
their version, edition and licence directly instead of inheriting them from the upstream workspace, and the
upstream crates' `tests/` and `examples/` directories are left out.

- `crates/fm1-isa`, `crates/fm1-core`, `crates/fm1-soc`: the CPU, its JITs and the FM-1 chip and board
- `crates/fm1-live/src/panel.rs`: the front panel's drawing and hit-testing, shared with the upstream web page

Refresh with `scripts/update-fm1-emu.sh <commit>`.

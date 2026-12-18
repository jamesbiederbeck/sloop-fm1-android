#!/bin/sh
# Refresh third_party/fm1-emu from upstream at a commit (default: master), as VENDORED.md describes.
#   scripts/update-fm1-emu.sh [COMMIT]
set -eu
cd "$(dirname "$0")/.."
rev="${1:-master}"
tmp="$(mktemp -d)"
git clone -q https://github.com/joakimeriksson/fm1-emu "$tmp/fm1-emu"
git -C "$tmp/fm1-emu" checkout -q "$rev"
dst=third_party/fm1-emu
rm -rf "$dst/crates"
mkdir -p "$dst/crates/fm1-live/src"
cp -r "$tmp/fm1-emu/crates/fm1-isa" "$tmp/fm1-emu/crates/fm1-core" "$tmp/fm1-emu/crates/fm1-soc" "$dst/crates/"
cp "$tmp/fm1-emu/crates/fm1-live/src/panel.rs" "$dst/crates/fm1-live/src/"
cp "$tmp/fm1-emu/LICENSE" "$dst/"
rm -rf "$dst"/crates/*/tests "$dst"/crates/*/examples
for f in "$dst"/crates/*/Cargo.toml; do
    sed -i.bak 's/^version.workspace = true/version = "0.6.0"/; s/^edition.workspace = true/edition = "2021"/; s/^license.workspace = true/license = "MIT"/' "$f"
    rm -f "$f.bak"
done
echo "fm1-emu $(git -C "$tmp/fm1-emu" rev-parse --short HEAD) vendored; update the commit in $dst/VENDORED.md"
rm -rf "$tmp"

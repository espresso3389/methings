#!/bin/sh
# Builds the browser version: the same engine and data as on Android -> app/src/main/assets/www/kome-tts.wasm
# Needs Rust with the wasm32-unknown-unknown target.
set -e
cd "$(dirname "$0")"
root=$(pwd)
# Keep local paths out of the published file.
export RUSTFLAGS="-C target-feature=+simd128 --remap-path-prefix=$root=kome-tts --remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=cargo"
cargo build --release --locked --lib --no-default-features --target wasm32-unknown-unknown
cp "${CARGO_TARGET_DIR:-target}/wasm32-unknown-unknown/release/kome_tts.wasm" ../../app/src/main/assets/www/kome-tts.wasm
ls -l ../../app/src/main/assets/www/kome-tts.wasm

#!/bin/sh
set -eu
export PATH="$HOME/.cargo/bin:/opt/homebrew/bin:$PATH"
case "${PLATFORM_NAME:-iphonesimulator}" in
  iphonesimulator) rust_target=aarch64-apple-ios-sim ;;
  iphoneos) rust_target=aarch64-apple-ios ;;
  *) echo 'Unsupported platform for this iOS preview' >&2; exit 1 ;;
esac
if [ "${CURRENT_ARCH:-arm64}" != arm64 ] && [ "${CURRENT_ARCH:-undefined_arch}" != undefined_arch ]; then
  echo 'This initial iOS preview supports arm64 only.' >&2; exit 1
fi
python3 "$SRCROOT/../tools/release/cohort.py" --root "$SRCROOT/.." --check-source --target ios-arm64
cd "$SRCROOT/../emulator"
cargo build --locked --release --lib --no-default-features --features embedded,load-test --target "$rust_target"
# Shared Android contract and approved branding, no proprietary support files.
cmp "$SRCROOT/OpenSAAB/interface-contract.json" ui/interface-contract.json

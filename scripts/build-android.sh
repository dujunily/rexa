#!/usr/bin/env bash
# Build the Rust engine for Android and generate the Kotlin bindings.
#   scripts/build-android.sh                 # arm64-v8a, release
#   ABIS="arm64-v8a x86_64" PROFILE=debug scripts/build-android.sh
set -euo pipefail
cd "$(dirname "$0")/.."
ABIS=${ABIS:-"arm64-v8a"}
PROFILE=${PROFILE:-release}
APP=android/app/src/main
T=${CARGO_TARGET_DIR:-target}
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Library/Android/sdk}
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  ANDROID_NDK_HOME=$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -1)
  export ANDROID_NDK_HOME
fi
export PATH="$HOME/.cargo/bin:$PATH"
command -v cargo-about > /dev/null || {
  echo "cargo-about is missing: cargo install cargo-about --version 0.9.3 --locked --features cli" >&2
  exit 1
}
flags=()
for abi in $ABIS; do flags+=(-t "$abi"); done
release=()
[ "$PROFILE" = release ] && release=(--release)
# The app's own Tailscale node (libtailscale, userspace), one .so per ABI beside the engine's.
for abi in $ABIS; do
  native/tailscale/build.sh "$abi" "$PWD/$APP/jniLibs/$abi"
done
cargo ndk "${flags[@]}" --platform 28 -o "$APP/jniLibs" build -p rexc-ffi "${release[@]}"
# Bindings come from the host build's metadata (identical across targets).
cargo build -p rexc-ffi --features bindgen --bin uniffi-bindgen
cargo build -p rexc-ffi
lib=$T/debug/librexc_ffi.dylib
[ -f "$lib" ] || lib=$T/debug/librexc_ffi.so
rm -rf "$APP/java/uniffi"
"$T/debug/uniffi-bindgen" generate --library "$lib" --language kotlin --no-format --out-dir "$APP/java"
# The licenses of the crates linked into the app, and the texts the licenses screen shows for rexc itself.
mkdir -p "$APP/assets"
cargo about generate --format json --locked --fail -m crates/rexc-ffi/Cargo.toml -c about.toml -o "$APP/assets/rust-licenses.json"
cp LICENSE "$APP/assets/LICENSE"
cp crates/rexc-term/themes/NOTICE.md "$APP/assets/themes-NOTICE.md"
echo "Android engine ready: $APP/jniLibs, $APP/java/uniffi, $APP/assets"

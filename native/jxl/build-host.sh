#!/usr/bin/env bash
# Build the JPEG XL JNI decoder for the host JVM (used by Gradle unit tests).
# Output: native/jxl/target/release/mamimi_jxl.dll (Windows) or libmamimi_jxl.so (Linux/macOS).
set -euo pipefail
cd "$(dirname "$0")"

export RUSTUP_HOME="${RUSTUP_HOME:-$HOME/.rustup}"
export CARGO_HOME="${CARGO_HOME:-$HOME/.cargo}"
export PATH="$CARGO_HOME/bin:$PATH"

# On this workstation the Rust GNU toolchain links with the winlibs MinGW GCC runtime;
# the system clang-22 toolchain lacks libgcc_eh. Override on other machines if needed.
WINLIBS="${WINLIBS:-$HOME/AppData/Local/hermes/cache/winlibs/mingw64}"
if [ -x "$WINLIBS/bin/gcc.exe" ] && [[ "$(uname -s)" == MINGW* ]]; then
  export PATH="$WINLIBS/bin:$PATH"
  export CARGO_TARGET_X86_64_PC_WINDOWS_GNU_LINKER="$WINLIBS/bin/gcc.exe"
fi

cargo build --release
ls -lh target/release/mamimi_jxl.dll target/release/libmamimi_jxl.so 2>/dev/null || true

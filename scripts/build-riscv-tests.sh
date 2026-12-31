#!/usr/bin/env bash
# Rebuild the official RISC-V ISA test ELF fixtures in src/test/resources/riscv-tests.
# Requires: git, and Zig 0.14.1 (set ZIG=/path/to/zig or put zig on PATH).
# When Nix is available, the third-party sources come from the pinned flake inputs.
# Set RISCV_TESTS_SRC and RISCV_TEST_ENV_SRC to override those source trees.
set -euo pipefail

ZIG=${ZIG:-zig}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT="$ROOT/src/test/resources/riscv-tests"
BUILD="$ROOT/target/riscv-tests-build"

if [ -z "${RISCV_TESTS_SRC:-}" ]; then
    if command -v nix >/dev/null 2>&1 && [ -f "$ROOT/flake.nix" ]; then
        RISCV_TESTS_SRC=$(nix build --extra-experimental-features "nix-command flakes" --no-link --print-out-paths "$ROOT#riscvTestsSrc")
    else
        RISCV_TESTS_SRC="$ROOT/target/riscv-tests"
        if [ ! -d "$RISCV_TESTS_SRC/isa" ]; then
            git clone --depth 1 https://github.com/riscv-software-src/riscv-tests.git "$RISCV_TESTS_SRC"
        fi
    fi
fi
if [ -z "${RISCV_TEST_ENV_SRC:-}" ]; then
    if command -v nix >/dev/null 2>&1 && [ -f "$ROOT/flake.nix" ]; then
        RISCV_TEST_ENV_SRC=$(nix build --extra-experimental-features "nix-command flakes" --no-link --print-out-paths "$ROOT#riscvTestEnvSrc")
    else
        RISCV_TEST_ENV_SRC="$RISCV_TESTS_SRC/env"
        if [ ! -d "$RISCV_TEST_ENV_SRC/p" ]; then
            git clone --depth 1 https://github.com/riscv/riscv-test-env.git "$RISCV_TEST_ENV_SRC"
        fi
    fi
fi

mkdir -p "$BUILD" "$OUT"
# ld.lld does not accept the symbolic SHF_* names in the upstream linker script.
sed 's/FLAGS(SHF_ALLOC | SHF_EXECINSTR)/FLAGS(5)/' \
    "$RISCV_TEST_ENV_SRC/p/link.ld" > "$BUILD/link.ld"

for suite in rv64ui rv64um; do
    for src in "$RISCV_TESTS_SRC/isa/$suite"/*.S; do
        name=$(basename "$src" .S)
        "$ZIG" cc -target riscv64-linux-musl -mcpu=baseline_rv64-c -mabi=lp64 \
            -nostdlib -static -fno-pie -no-pie \
            -Wl,-T,"$BUILD/link.ld" -Wl,--strip-all \
            -I"$RISCV_TEST_ENV_SRC/p" -I"$RISCV_TESTS_SRC/isa/macros/scalar" \
            "$src" -o "$OUT/$suite-$name.elf"
    done
done
for suite in rv32ui rv32um; do
    for src in "$RISCV_TESTS_SRC/isa/$suite"/*.S; do
        name=$(basename "$src" .S)
        "$ZIG" cc -target riscv32-linux-musl -mcpu=baseline_rv32-c -mabi=ilp32 \
            -nostdlib -static -fno-pie -no-pie \
            -Wl,-T,"$BUILD/link.ld" -Wl,--strip-all \
            -I"$RISCV_TEST_ENV_SRC/p" -I"$RISCV_TESTS_SRC/isa/macros/scalar" \
            "$src" -o "$OUT/$suite-$name.elf"
    done
done
cp "$RISCV_TESTS_SRC/LICENSE" "$OUT/LICENSE"

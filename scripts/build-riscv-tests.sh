#!/usr/bin/env bash
# Rebuild the official RISC-V ISA test ELF fixtures in src/test/resources/riscv-tests.
# Requires: git, and Zig 0.14.1 (set ZIG=/path/to/zig or put zig on PATH).
set -euo pipefail

ZIG=${ZIG:-zig}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TESTS="$ROOT/target/riscv-tests"
BUILD="$ROOT/target/riscv-tests-build"
OUT="$ROOT/src/test/resources/riscv-tests"

if [ ! -d "$TESTS/isa" ]; then
    git clone --depth 1 https://github.com/riscv-software-src/riscv-tests.git "$TESTS"
fi
if [ ! -d "$TESTS/env/p" ]; then
    git clone --depth 1 https://github.com/riscv/riscv-test-env.git "$TESTS/env"
fi
mkdir -p "$BUILD" "$OUT"
# ld.lld does not accept the symbolic SHF_* names in the upstream linker script.
sed 's/FLAGS(SHF_ALLOC | SHF_EXECINSTR)/FLAGS(5)/' \
    "$TESTS/env/p/link.ld" > "$BUILD/link.ld"

for suite in rv64ui rv64um; do
    for src in "$TESTS/isa/$suite"/*.S; do
        name=$(basename "$src" .S)
        "$ZIG" cc -target riscv64-linux-musl -mcpu=baseline_rv64-c -mabi=lp64 \
            -nostdlib -static -fno-pie -no-pie \
            -Wl,-T,"$BUILD/link.ld" -Wl,--strip-all \
            -I"$TESTS/env/p" -I"$TESTS/isa/macros/scalar" \
            "$src" -o "$OUT/$suite-$name.elf"
    done
done
for suite in rv32ui rv32um; do
    for src in "$TESTS/isa/$suite"/*.S; do
        name=$(basename "$src" .S)
        "$ZIG" cc -target riscv32-linux-musl -mcpu=baseline_rv32-c -mabi=ilp32 \
            -nostdlib -static -fno-pie -no-pie \
            -Wl,-T,"$BUILD/link.ld" -Wl,--strip-all \
            -I"$TESTS/env/p" -I"$TESTS/isa/macros/scalar" \
            "$src" -o "$OUT/$suite-$name.elf"
    done
done
cp "$TESTS/LICENSE" "$OUT/LICENSE"

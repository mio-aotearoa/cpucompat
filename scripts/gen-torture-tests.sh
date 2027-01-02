#!/usr/bin/env bash
# Rebuild the prebuilt test programs in src/test/resources/torture and record
# their reference output under QEMU user mode.
#
# Requires zig (tested with 0.14.1) and the qemu-<arch> user-mode emulators
# (tested with 11.1.2) on PATH. Override with ZIG=/path/to/zig, QEMU_DIR=/path/to/bin.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export SRC="$ROOT/src/test/native"
export OUT="$ROOT/src/test/resources/torture"
export ZIG="${ZIG:-zig}"
export QEMU_PREFIX="${QEMU_DIR:+$QEMU_DIR/}qemu-"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
export WORK ZIG_GLOBAL_CACHE_DIR="$WORK/cache" ZIG_LOCAL_CACHE_DIR="$WORK/cache"
mkdir -p "$OUT"

build() {
    local arch=$1 source=$2 opt=$3 target flags qemu=$1
    case $arch in
        x86_64) target=x86_64-linux-musl flags="-mno-sse -mno-sse2 -mno-mmx -msoft-float" ;;
        x86_32) target=x86-linux-musl flags="-march=i386 -mno-sse -mno-mmx -msoft-float" qemu=i386 ;;
        aarch64) target=aarch64-linux-musl flags="-mcpu=generic-fp_armv8-neon" ;;
        arm) target=arm-linux-musleabi flags="-mcpu=cortex_a7 -marm -mfloat-abi=soft" ;;
        riscv64) target=riscv64-linux-musl flags="-mcpu=generic_rv64+m -mabi=lp64" ;;
        riscv32) target=riscv32-linux-musl flags="-mcpu=generic_rv32+m -mabi=ilp32" ;;
        ppc) target=powerpc-linux-musleabi flags="-mcpu=ppc" ;;
        ppc64) target=powerpc64-linux-musl flags="-mcpu=ppc64-altivec" ;;
        ppc64le) target=powerpc64le-linux-musl
            flags="-mcpu=ppc64le-altivec-vsx-power8_altivec-power8_vector-direct_move-crypto" ;;
    esac
    local name="$source-$arch" status=0
    # shellcheck disable=SC2086
    "$ZIG" cc -target "$target" $flags "-$opt" -s -ffreestanding -fno-builtin-memcpy \
        -fno-builtin-memset -fno-stack-protector -fno-sanitize=all -fno-pie -no-pie \
        -fno-vectorize -fno-slp-vectorize -nostdlib -static -w \
        "$SRC/$source.c" -lcompiler_rt -o "$OUT/$name.elf"
    chmod 644 "$OUT/$name.elf"
    cp "$OUT/$name.elf" "$WORK/$name" && chmod +x "$WORK/$name"
    "$QEMU_PREFIX$qemu" "$WORK/$name" > "$OUT/$name.expected" || status=$?
    if [ "$status" -ne 42 ]; then
        echo "$name: reference run exited with $status instead of 42" >&2
        return 1
    fi
}
export -f build

xtensa() {
    local seed=$1 name="random$1-xtensa" status=0
    python3 "$SRC/xtensa-random.py" "$seed" 64 93 "$OUT/$name.elf"
    python3 "$SRC/xtensa-random.py" "$seed" 13 118 "$WORK/$name"
    chmod +x "$WORK/$name"
    "${QEMU_PREFIX}xtensa" -cpu dc232b "$WORK/$name" > "$OUT/$name.expected" || status=$?
    [ "$status" -eq 42 ]
}
export -f xtensa

{
    for arch in x86_64 x86_32 aarch64 arm riscv64 riscv32 ppc ppc64 ppc64le; do
        echo "build $arch torture O2"
    done
    for arch in x86_64 x86_32 aarch64 arm ppc ppc64 ppc64le; do
        echo "build $arch instructions O1"
    done
    echo "xtensa 1"
    echo "xtensa 2"
} | xargs -P "${JOBS:-8}" -I{} bash -euc '{}'
echo "wrote $OUT"

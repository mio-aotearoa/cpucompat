#!/usr/bin/env bash
# Build CoreMark for each guest architecture and compare cpucompat
# with QEMU user mode. Full-system QEMU runs when a Linux kernel is available.
# Requirements: Zig 0.14.1 (set ZIG=/path/to/zig). QEMU commands are optional.
set -euo pipefail

ZIG=${ZIG:-zig}
ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT="$ROOT/target/bench"
if [ -z "${JAVA:-}" ]; then
    if [ -x "$ROOT/target/graalvm/bin/java" ]; then
        JAVA="$ROOT/target/graalvm/bin/java"
    elif [ -n "${GRAALVM_HOME:-}" ] && [ -x "$GRAALVM_HOME/bin/java" ]; then
        JAVA="$GRAALVM_HOME/bin/java"
    else
        JAVA=java
    fi
fi
if ! "$JAVA" -version 2>&1 | grep -q 'GraalVM'; then
    echo "benchmark needs a GraalVM JDK; set JAVA=/path/to/graalvm/bin/java or link target/graalvm" >&2
    exit 2
fi
ARCHS=${ARCHS-"x86_64 x86_32 aarch64 arm riscv64 riscv32 ppc"}
if [ -n "${COREMARK_SRC:-}" ]; then
    COREMARK=$COREMARK_SRC
elif [ -d "$ROOT/target/coremark-src" ]; then
    COREMARK="$ROOT/target/coremark-src"
else
    echo "set COREMARK_SRC or run nix build .#coremarkSrc -o target/coremark-src" >&2
    exit 2
fi
PORT="$ROOT/benchmarks/coremark-port"
COREMARK_ITERATIONS=${BENCH_ITERATIONS:-2000}
COREMARK_SOURCES=("$COREMARK/core_main.c" "$COREMARK/core_list_join.c"
    "$COREMARK/core_matrix.c" "$COREMARK/core_state.c" "$COREMARK/core_util.c"
    "$PORT/core_portme.c" "$PORT/ee_printf_port.c"
    "$PORT/start.c")
mkdir -p "$OUT"

if [ "${BENCH_ROSETTA:-1}" != 0 ] && [ "$(uname -s)" = Darwin ] \
        && [ "$(uname -m)" = arm64 ] && command -v arch >/dev/null 2>&1; then
    rosetta="$OUT/bench-rosetta-x86_64"
    cc -arch x86_64 -O2 -mno-sse -mno-sse2 -msoft-float -ffunction-sections -fdata-sections -fno-builtin -fno-stack-protector -fno-pie \
        -fno-vectorize -fno-slp-vectorize -I"$COREMARK" -I"$PORT" \
        -DFLAGS_STR='"CoreMark freestanding"' -DHAS_FLOAT=0 -DTOTAL_DATA_SIZE=2000 \
        -DMAIN_HAS_NOARGC=1 -DMEM_METHOD=0 -DSEED_METHOD=2 \
        -DPERFORMANCE_RUN=1 -DITERATIONS="$COREMARK_ITERATIONS" -Wl,-static -Wl,-e,__start \
        -Wl,-dead_strip -nostdlib "${COREMARK_SOURCES[@]}" -o "$rosetta"
    run_rosetta=1
else
    run_rosetta=0
fi

if [ -n "${CPUCOMPAT:-}" ]; then
    read -r -a CPUCOMPAT_CMD <<< "$CPUCOMPAT"
elif [ -f "$ROOT/target/cpucompat-0.1.0.jar" ]; then
    CPUCOMPAT_CMD=("$JAVA" -jar "$ROOT/target/cpucompat-0.1.0.jar")
else
    CPUCOMPAT_CMD=(cpucompat)
fi
# BenchmarkMain can warm up the compiled guest code in one JVM when CPUCOMPAT is a jar.
BENCHMAIN_CMD=()
for ((i = 0; i < ${#CPUCOMPAT_CMD[@]}; i++)); do
    if [ "${CPUCOMPAT_CMD[$i]}" = "-jar" ] && [ $((i + 1)) -lt ${#CPUCOMPAT_CMD[@]} ]; then
        BENCHMAIN_CMD=("${CPUCOMPAT_CMD[@]:0:$i}" -cp "${CPUCOMPAT_CMD[$((i + 1))]}" com.cpucompat.BenchmarkMain)
        break
    fi
done

compile_bench() {
    local arch=$1
    local elf="$OUT/bench-$arch.elf"
    local common=(-ffreestanding -mno-sse -mno-sse2 -msoft-float -ffunction-sections -fdata-sections -fno-builtin -fno-stack-protector -nostdlib -static
        -fno-pie -no-pie -O2 -fno-vectorize -fno-slp-vectorize
        -I"$COREMARK" -I"$PORT" -DFLAGS_STR='"CoreMark freestanding"' -DHAS_FLOAT=0
        -DTOTAL_DATA_SIZE=2000 -DMAIN_HAS_NOARGC=1 -DMEM_METHOD=0
        -DSEED_METHOD=2 -DPERFORMANCE_RUN=1 -DITERATIONS="$COREMARK_ITERATIONS"
        -Wl,--build-id=none -Wl,--gc-sections "${COREMARK_SOURCES[@]}" -o "$elf")
    case "$arch" in
        x86_64)
            "$ZIG" cc -target x86_64-linux-musl "${common[@]}" || return 1
            ;;
        x86_32)
            "$ZIG" cc -target x86-linux-musl -march=i386 -mno-sse -mno-mmx "${common[@]}" || return 1
            ;;
        aarch64)
            "$ZIG" cc -target aarch64-linux-musl -mcpu=generic "${common[@]}" || return 1
            ;;
        arm)
            "$ZIG" cc -target arm-linux-musleabi -mcpu=cortex_a7 -marm -mfloat-abi=soft "${common[@]}" || return 1
            ;;
        riscv64)
            "$ZIG" cc -target riscv64-linux-musl -mcpu=baseline_rv64-c -mabi=lp64 "${common[@]}" || return 1
            ;;
        riscv32)
            "$ZIG" cc -target riscv32-linux-musl -mcpu=baseline_rv32-c -mabi=ilp32 "${common[@]}" || return 1
            ;;
        ppc)
            "$ZIG" cc -target powerpc-linux-musl -mcpu=ppc "${common[@]}" || return 1
            ;;
        *)
            echo "unknown benchmark architecture: $arch" >&2
            return 1
            ;;
    esac
    echo "$elf"
}

qemu_user_for() {
    case "$1" in
        x86_64) echo qemu-x86_64 ;;
        x86_32) echo qemu-i386 ;;
        aarch64) echo qemu-aarch64 ;;
        arm) echo qemu-arm ;;
        riscv64) echo qemu-riscv64 ;;
        riscv32) echo qemu-riscv32 ;;
        ppc) echo qemu-ppc ;;
        *) return 1 ;;
    esac
}

qemu_system_for() {
    case "$1" in
        x86_64) echo qemu-system-x86_64 ;;
        aarch64) echo qemu-system-aarch64 ;;
        arm) echo qemu-system-arm ;;
        riscv64) echo qemu-system-riscv64 ;;
        riscv32) echo qemu-system-riscv32 ;;
        ppc) echo qemu-system-ppc ;;
        *) return 1 ;;
    esac
}

now_ns() {
    if command -v python3 >/dev/null 2>&1; then
        python3 -c 'import time; print(time.monotonic_ns())'
    else
        # BSD and GNU date both support seconds since the epoch.
        printf '%s000000000\n' "$(date +%s)"
    fi
}

run_timed() {
    local label=$1
    shift
    local warmups=${BENCH_WARMUP:-2}
    local runs=${BENCH_RUNS:-5}
    local i start end code out checksum expected="" warm_checksum
    local -a timings=()
    for ((i = 0; i < warmups; i++)); do
        out=$("$@" 2>&1) && code=0 || code=$?
        if [ "$code" -ne 0 ]; then
            printf '%-28s warm-up failed\n' "$label"
            return 1
        fi
        warm_checksum=$(printf '%s\n' "$out" \
            | grep -aoE 'bench checksum=[0-9]+ 0x[0-9a-f]+|crcfinal[[:space:]]*:[[:space:]]*0x[0-9a-f]+' \
            | head -1 || true)
        if [ -z "$warm_checksum" ] || { [ -n "$expected" ] && [ "$warm_checksum" != "$expected" ]; }; then
            printf '%-28s warm-up checksum mismatch\n' "$label"
            return 1
        fi
        expected=${expected:-$warm_checksum}
    done
    for ((i = 0; i < runs; i++)); do
        # BSD date (used by macOS) does not implement %N.
        start=$(now_ns)
        out=$("$@" 2>&1) && code=0 || code=$?
        end=$(now_ns)
        if [ "$code" -ne 0 ]; then
            printf '%-28s run failed exit=%d\n' "$label" "$code"
            return 1
        fi
        checksum=$(printf '%s\n' "$out" \
            | grep -aoE 'bench checksum=[0-9]+ 0x[0-9a-f]+|crcfinal[[:space:]]*:[[:space:]]*0x[0-9a-f]+' \
            | head -1 || true)
        if [ -z "$checksum" ] || { [ -n "$expected" ] && [ "$checksum" != "$expected" ]; }; then
            printf '%-28s checksum mismatch\n' "$label"
            return 1
        fi
        expected=${expected:-$checksum}
        timings+=("$(( (end - start) / 1000000 ))")
    done
    local sorted median min max
    sorted=$(printf '%s\n' "${timings[@]}" | sort -n)
    median=$(printf '%s\n' "$sorted" | sed -n "$(( (runs + 1) / 2 ))p")
    min=$(printf '%s\n' "$sorted" | head -1)
    max=$(printf '%s\n' "$sorted" | tail -1)
    printf '%-28s median=%4d ms  min=%4d max=%4d runs=%d  %s\n' \
        "$label" "$median" "$min" "$max" "$runs" "$expected"
}

run_cpucompat() {
    local label=$1
    local binary=$2
    local warmups=${BENCH_WARMUP:-2}
    local runs=${BENCH_RUNS:-5}
    local code out checksum line candidate
    local -a timings=() checksums=()
    out=$("${BENCHMAIN_CMD[@]}" --warmup "$warmups" --runs "$runs" --max-steps 0 "$binary" 2>&1) && code=0 || code=$?
    if [ "$code" -ne 0 ]; then
        printf '%-28s benchmark failed exit=%d\n' "$label" "$code"
        return 1
    fi
    while IFS= read -r line; do
        if [[ $line =~ benchmark\ phase=measured\ iteration=[0-9]+\ elapsed_ms=([0-9]+) ]]; then
            timings+=("${BASH_REMATCH[1]}")
        elif [[ $line =~ (bench\ checksum=[0-9]+\ 0x[0-9a-f]+|crcfinal[[:space:]]*:[[:space:]]*0x[0-9a-f]+) ]]; then
            checksums+=("${BASH_REMATCH[1]}")
        fi
    done <<< "$out"
    if [ "${#timings[@]}" -ne "$runs" ]; then
        printf '%-28s expected %d measured runs, got %d\n' "$label" "$runs" "${#timings[@]}"
        return 1
    fi
    if [ "${#checksums[@]}" -ne $((warmups + runs)) ]; then
        printf '%-28s expected %d benchmark checksums, got %d\n' \
            "$label" "$((warmups + runs))" "${#checksums[@]}"
        return 1
    fi
    checksum=${checksums[0]}
    for candidate in "${checksums[@]:1}"; do
        if [ "$candidate" != "$checksum" ]; then
            printf '%-28s checksum changed: %s != %s\n' "$label" "$checksum" "$candidate"
            return 1
        fi
    done
    local sorted median min max
    sorted=$(printf '%s\n' "${timings[@]}" | sort -n)
    median=$(printf '%s\n' "$sorted" | sed -n "$(( (runs + 1) / 2 ))p")
    min=$(printf '%s\n' "$sorted" | head -1)
    max=$(printf '%s\n' "$sorted" | tail -1)
    printf '%-28s median=%4d ms  min=%4d max=%4d runs=%d  %s\n' \
        "$label" "$median" "$min" "$max" "$runs" "$checksum"
}

make_initramfs() {
    local elf=$1
    local image=$2
    local dir
    dir=$(mktemp -d)
    cp "$elf" "$dir/init"
    chmod +x "$dir/init"
    (cd "$dir" && find . -print0 | cpio --null -o --format=newc 2>/dev/null | gzip -9) > "$image"
    rm -rf "$dir"
}

for arch in $ARCHS; do
    echo "== $arch =="
    elf=$(compile_bench "$arch")

    if [ -n "${BENCH_CPUCOMPAT:-1}" ] && [ "${BENCH_CPUCOMPAT:-1}" != 0 ]; then
        if [ "${#BENCHMAIN_CMD[@]}" -gt 0 ]; then
            run_cpucompat "cpucompat" "$elf"
        else
            run_timed "cpucompat" "${CPUCOMPAT_CMD[@]}" "$elf"
        fi
    fi

    qemu=$(qemu_user_for "$arch")
    if command -v "$qemu" >/dev/null 2>&1 && [ "${BENCH_QEMU_USER:-1}" != 0 ]; then
        run_timed "$qemu (user)" "$qemu" "$elf"
    else
        echo "skip $qemu: not installed"
    fi

    if [ "${BENCH_QEMU_SYSTEM:-1}" == 0 ]; then
        continue
    fi
    system=$(qemu_system_for "$arch") || continue
    if ! command -v "$system" >/dev/null 2>&1; then
        echo "skip $system: not installed"
        continue
    fi
    kernel=""
    if [ -n "${BENCH_SYSTEM_KERNEL:-}" ]; then
        kernel=$BENCH_SYSTEM_KERNEL
    elif [ -n "${BENCH_SYSTEM_ARCH:-}" ] && [ "$BENCH_SYSTEM_ARCH" != "$arch" ]; then
        kernel=""
    elif [ "$arch" == "x86_64" ] && [ -r /run/booted-system/kernel ]; then
        kernel=/run/booted-system/kernel
    fi
    if [ -z "$kernel" ] || [ ! -r "$kernel" ]; then
        echo "skip $system: set BENCH_SYSTEM_KERNEL and BENCH_SYSTEM_ARCH=$arch"
        continue
    fi
    initrd="$OUT/bench-$arch.cpio.gz"
    make_initramfs "$elf" "$initrd"
    console=ttyS0
    if [ "$arch" == "arm" ] || [ "$arch" == "aarch64" ]; then
        console=ttyAMA0
    fi
    append="console=$console rdinit=/init quiet panic=-1"
    extra=()
    case "$arch" in
        x86_64) extra=(-cpu max) ;;
        aarch64) extra=(-M virt -cpu cortex-a53) ;;
        arm) extra=(-M virt -cpu cortex-a15) ;;
        riscv64|riscv32) extra=(-M virt) ;;
    esac
    run_timed "$system (linux)" timeout 120s "$system" "${extra[@]}" -m 128 -nographic \
        -no-reboot -kernel "$kernel" -initrd "$initrd" -append "$append"
done

if [ "$run_rosetta" = 1 ]; then
    if [ "${BENCH_CPUCOMPAT:-1}" != 0 ]; then
        if [ "${#BENCHMAIN_CMD[@]}" -gt 0 ]; then
            run_cpucompat "cpucompat (Darwin)" "$rosetta"
        else
            run_timed "cpucompat (Darwin)" "${CPUCOMPAT_CMD[@]}" "$rosetta"
        fi
    fi
    run_timed "Rosetta 2 (x86-64)" arch -x86_64 "$rosetta"
fi

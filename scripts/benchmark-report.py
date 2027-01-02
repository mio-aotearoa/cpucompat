#!/usr/bin/env python3
"""Build CoreMark binaries and write a Markdown benchmark report.

The report covers the supported ELF architectures under cpucompat and, on
Apple Silicon macOS, the same x86-64 Mach-O binary under Rosetta 2 and
cpucompat. The output is written to benchmarks/RESULTS.md by default.
"""
from __future__ import annotations

import argparse
import glob
import os
import platform
import re
import shutil
import statistics
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PORT = ROOT / "benchmarks" / "coremark-port"
DEFAULT_ARCHS = "x86_64 x86_32 aarch64 arm riscv64 riscv32 ppc"
COREMARK_FILES = [
    "core_main.c",
    "core_list_join.c",
    "core_matrix.c",
    "core_state.c",
    "core_util.c",
]

# Target flags that produce binaries handled by each CPU implementation.
ARCH_FLAGS = {
    "x86_64": ["-target", "x86_64-linux-musl", "-mno-sse", "-mno-sse2", "-msoft-float"],
    "x86_32": [
        "-target", "x86-linux-musl", "-march=i386",
        "-mno-sse", "-mno-sse2", "-mno-mmx", "-msoft-float",
    ],
    "aarch64": ["-target", "aarch64-linux-musl", "-mgeneral-regs-only"],
    "arm": ["-target", "arm-linux-musleabi", "-mcpu=cortex_a7", "-marm", "-mfloat-abi=soft"],
    "riscv64": ["-target", "riscv64-linux-musl", "-mcpu=generic_rv64+m", "-mabi=lp64"],
    "riscv32": ["-target", "riscv32-linux-musl", "-mcpu=generic_rv32+m", "-mabi=ilp32"],
    "ppc": ["-target", "powerpc-linux-musl", "-mcpu=ppc"],
    "ppc64": ["-target", "powerpc64-linux-musl", "-mcpu=ppc64-altivec"],
    "ppc64le": [
        "-target", "powerpc64le-linux-musl",
        "-mcpu=ppc64le-altivec-vsx-power8_altivec-power8_vector-direct_move-crypto",
    ],
}

CRC_RE = re.compile(r"crcfinal\s*:\s*(0x[0-9a-fA-F]+)")
PHASE_RE = re.compile(r"benchmark phase=measured iteration=\d+ elapsed_ms=(\d+)")


def find_zig() -> Path:
    value = os.environ.get("ZIG")
    if value:
        path = Path(value)
        if path.exists():
            return path
        found = shutil.which(value)
        if found:
            return Path(found)
        raise SystemExit(f"ZIG not found: {value}")
    found = shutil.which("zig")
    if found:
        return Path(found)
    candidates = sorted(glob.glob("/nix/store/*-zig-*/bin/zig"))
    if candidates:
        return Path(candidates[-1])
    raise SystemExit("zig not found; set ZIG to the Zig executable")


def is_graalvm(java: Path) -> bool:
    try:
        proc = subprocess.run(
            [str(java), "-version"], stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, text=True,
        )
    except OSError:
        return False
    return proc.returncode == 0 and "GraalVM" in proc.stdout


def find_java() -> Path:
    value = os.environ.get("JAVA")
    if value:
        path = Path(value)
        candidates = [path] if path.exists() else []
        found = shutil.which(value)
        if found:
            candidates.append(Path(found))
        if not candidates:
            raise SystemExit(f"JAVA not found: {value}")
        java = candidates[0]
    else:
        candidates = [ROOT / "target" / "graalvm" / "bin" / "java"]
        graalvm_home = os.environ.get("GRAALVM_HOME")
        if graalvm_home:
            candidates.append(Path(graalvm_home) / "bin" / "java")
        found = shutil.which("java")
        if found:
            candidates.append(Path(found))
        java = next((path for path in candidates if path.exists()), None)
        if java is None:
            raise SystemExit("java not found; set JAVA to a GraalVM CE java executable")
    if not is_graalvm(java):
        raise SystemExit(
            f"{java} is not a GraalVM JDK; set JAVA=/path/to/graalvm/bin/java "
            "or link target/graalvm"
        )
    return java


def run_checked(command: list[str], cwd: Path = ROOT) -> subprocess.CompletedProcess[str]:
    proc = subprocess.run(
        command, cwd=str(cwd), stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True
    )
    if proc.returncode != 0:
        raise SystemExit(
            f"command failed ({proc.returncode}): {' '.join(command)}\n{proc.stdout}"
        )
    return proc


def coremark_sources(coremark: Path) -> list[str]:
    sources = [str(coremark / name) for name in COREMARK_FILES]
    sources += [
        str(PORT / "core_portme.c"),
        str(PORT / "ee_printf_port.c"),
        str(PORT / "start.c"),
    ]
    return sources


def common_defines(iterations: int) -> list[str]:
    return [
        '-DFLAGS_STR="CoreMark freestanding"',
        "-DHAS_FLOAT=0",
        "-DTOTAL_DATA_SIZE=2000",
        "-DMAIN_HAS_NOARGC=1",
        "-DMEM_METHOD=0",
        "-DSEED_METHOD=2",
        "-DPERFORMANCE_RUN=1",
        f"-DITERATIONS={iterations}",
    ]


def build_elf(zig: Path, coremark: Path, arch: str, iterations: int, out: Path) -> None:
    if arch not in ARCH_FLAGS:
        raise SystemExit(f"unknown benchmark architecture: {arch}")
    command = [
        str(zig), "cc", *ARCH_FLAGS[arch],
        "-ffreestanding", "-ffunction-sections", "-fdata-sections",
        "-fno-builtin", "-fno-stack-protector", "-nostdlib", "-static",
        "-fno-pie", "-no-pie", "-O2", "-fno-vectorize", "-fno-slp-vectorize",
        f"-I{coremark}", f"-I{PORT}",
        *common_defines(iterations),
        "-Wl,--build-id=none", "-Wl,--gc-sections",
        *coremark_sources(coremark), "-o", str(out),
    ]
    run_checked(command)
    out.chmod(0o755)


def build_macho(cc: Path, coremark: Path, iterations: int, out: Path) -> None:
    command = [
        str(cc), "-arch", "x86_64", "-O2",
        "-mno-sse", "-mno-sse2", "-msoft-float",
        "-ffunction-sections", "-fdata-sections", "-fno-builtin",
        "-fno-stack-protector", "-fno-pie", "-fno-vectorize", "-fno-slp-vectorize",
        f"-I{coremark}", f"-I{PORT}",
        *common_defines(iterations),
        "-Wl,-static", "-Wl,-e,__start", "-Wl,-dead_strip", "-nostdlib",
        *coremark_sources(coremark), "-o", str(out),
    ]
    run_checked(command)
    out.chmod(0o755)


def parse_checksum(output: str) -> str:
    matches = CRC_RE.findall(output)
    if not matches:
        raise SystemExit(f"no CoreMark checksum in output:\n{output}")
    if len(set(matches)) != 1:
        raise SystemExit(f"checksum mismatch between runs: {sorted(set(matches))}")
    return matches[0].lower()


def measure_cpucompat(
    java: Path, jar: Path, binary: Path, warmup: int, runs: int
) -> dict[str, object]:
    command = [
        str(java), "-Xmx1g", "-cp", str(jar), "com.cpucompat.BenchmarkMain",
        "--warmup", str(warmup), "--runs", str(runs), "--max-steps", "0", str(binary),
    ]
    proc = run_checked(command)
    times = [int(value) for value in PHASE_RE.findall(proc.stdout)]
    if len(times) != runs:
        raise SystemExit(
            f"expected {runs} measured runs, got {len(times)}:\n{proc.stdout}"
        )
    return {
        "times": times,
        "checksum": parse_checksum(proc.stdout),
    }


def measure_process(
    command: list[str], warmup: int, runs: int
) -> dict[str, object]:
    for _ in range(warmup):
        run_checked(command)
    times: list[float] = []
    checksum: str | None = None
    for _ in range(runs):
        start = time.monotonic_ns()
        proc = run_checked(command)
        elapsed = (time.monotonic_ns() - start) / 1_000_000.0
        crc = parse_checksum(proc.stdout)
        if checksum is None:
            checksum = crc
        elif checksum != crc:
            raise SystemExit(f"checksum changed: {checksum} != {crc}")
        times.append(elapsed)
    return {"times": times, "checksum": checksum}


def summary(times: list[float]) -> tuple[float, float, float]:
    return statistics.median(times), min(times), max(times)


def format_row(
    name: str, runtime: str, iterations: int, result: dict[str, object]
) -> str:
    times = [float(value) for value in result["times"]]  # type: ignore[arg-type]
    median, minimum, maximum = summary(times)
    return (
        f"| {name} | {runtime} | {iterations} | {median:.1f} | "
        f"{minimum:.1f} | {maximum:.1f} | `{result['checksum']}` |"
    )


def host_description() -> str:
    return f"{platform.system()} {platform.machine()} ({platform.platform()})"


def java_version(java: Path) -> str:
    proc = subprocess.run([str(java), "-version"], stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, text=True)
    lines = [line.strip() for line in proc.stdout.splitlines() if line.strip()]
    if not lines:
        return "unknown"
    runtime = next((line for line in lines if "GraalVM" in line), None)
    return f"{lines[0]} ({runtime})" if runtime else lines[0]


def write_report(
    output: Path,
    iterations: int,
    warmup: int,
    runs: int,
    elf_rows: list[str],
    rosetta_rows: list[str],
    rosetta_note: str,
    java: Path,
) -> None:
    generated = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M UTC")
    lines = [
        "# Benchmark Results",
        "",
        f"Generated by `scripts/benchmark-report.py` on {generated}.",
        "",
        f"- Host: {host_description()}",
        f"- Java: {java_version(java)}",
        f"- CoreMark iterations: {iterations}",
        f"- Warm-up runs: {warmup}",
        f"- Measured runs: {runs}",
        "- cpucompat rows use `BenchmarkMain` (warmed JVM, same process).",
        "- Rosetta 2 rows time separate process invocations.",
        "",
        "## CoreMark (ELF)",
        "",
        "| Architecture | Runtime | Iterations | Median (ms) | Min (ms) | Max (ms) | Checksum |",
        "|---|---|---:|---:|---:|---:|---|",
        *elf_rows,
        "",
    ]
    if rosetta_rows:
        lines += [
            "## CoreMark (x86-64 Mach-O, Rosetta 2 comparison)",
            "",
            "| Benchmark | Runtime | Iterations | Median (ms) | Min (ms) | Max (ms) | Checksum |",
            "|---|---|---:|---:|---:|---:|---|",
            *rosetta_rows,
            "",
        ]
    elif rosetta_note:
        lines += [
            "## CoreMark (x86-64 Mach-O, Rosetta 2 comparison)",
            "",
            rosetta_note,
            "",
        ]
    lines += [
        "## Reproduce",
        "",
        "```sh",
        f"BENCH_ITERATIONS={iterations} BENCH_WARMUP={warmup} BENCH_RUNS={runs} scripts/benchmark-report.py",
        "```",
        "",
    ]
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text("\n".join(lines), encoding="utf-8")


def commit_report(output: Path) -> None:
    relative = output.resolve().relative_to(ROOT.resolve())
    run_checked(["git", "add", "--", str(relative)])
    diff = subprocess.run(
        ["git", "diff", "--cached", "--quiet"], cwd=str(ROOT)
    )
    if diff.returncode == 0:
        print("benchmark report unchanged; nothing to commit")
        return
    message = (
        "Update benchmark results\n\n"
        "🤖 Generated with Freebuff\n"
        "Co-Authored-By: Freebuff <noreply@freebuff.com>\n"
    )
    run_checked(["git", "commit", "-m", message])


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--iterations", type=int,
        default=int(os.environ.get("BENCH_ITERATIONS", "200")),
    )
    parser.add_argument(
        "--warmup", type=int,
        default=int(os.environ.get("BENCH_WARMUP", "3")),
    )
    parser.add_argument(
        "--runs", type=int,
        default=int(os.environ.get("BENCH_RUNS", "3")),
    )
    parser.add_argument(
        "--archs", default=os.environ.get("BENCH_ARCHS", DEFAULT_ARCHS),
        help="space-separated architecture list",
    )
    parser.add_argument(
        "--output", type=Path,
        default=ROOT / "benchmarks" / "RESULTS.md",
    )
    parser.add_argument(
        "--commit", action="store_true",
        help="git add and commit the generated report",
    )
    args = parser.parse_args()

    if args.iterations <= 0 or args.warmup < 0 or args.runs <= 0:
        raise SystemExit("iterations and runs must be positive; warmup must be >= 0")

    coremark = Path(os.environ.get("COREMARK_SRC", str(ROOT / "target" / "coremark-src")))
    if not (coremark / "core_main.c").exists():
        raise SystemExit(
            "CoreMark source not found; set COREMARK_SRC or run:\n"
            "  nix build .#coremarkSrc -o target/coremark-src"
        )
    jar = Path(os.environ.get("JAR", str(ROOT / "target" / "cpucompat-0.1.0.jar")))
    if not jar.exists():
        raise SystemExit(
            "cpucompat jar not found; set JAR or build it with:\n"
            "  nix develop -c mvn -q -DskipTests package"
        )
    zig = find_zig()
    java = find_java()
    out_dir = ROOT / "target" / "bench"
    out_dir.mkdir(parents=True, exist_ok=True)

    elf_rows: list[str] = []
    for arch in args.archs.split():
        binary = out_dir / f"report-{args.iterations}-{arch}.elf"
        build_elf(zig, coremark, arch, args.iterations, binary)
        result = measure_cpucompat(java, jar, binary, args.warmup, args.runs)
        elf_rows.append(format_row(arch, "cpucompat", args.iterations, result))
        print(f"{arch}: {result['checksum']} median={statistics.median(result['times']):.1f} ms")

    rosetta_rows: list[str] = []
    rosetta_note = "Rosetta 2 comparison is only available on Apple Silicon macOS."
    if os.environ.get("BENCH_ROSETTA", "1") != "0" and sys.platform == "darwin" \
            and platform.machine() == "arm64":
        cc = os.environ.get("CC")
        cc_path = Path(cc) if cc else (Path(shutil.which("cc")) if shutil.which("cc") else None)
        if cc_path is not None and Path(cc_path).exists() and Path("/usr/bin/arch").exists():
            binary = out_dir / f"report-{args.iterations}-rosetta-x86_64"
            build_macho(Path(cc_path), coremark, args.iterations, binary)
            try:
                rosetta = measure_process(
                    ["arch", "-x86_64", str(binary)], args.warmup, args.runs
                )
            except SystemExit as error:
                rosetta_note = f"Rosetta 2 run failed and was skipped: {error}"
            else:
                cpucompat = measure_cpucompat(java, jar, binary, args.warmup, args.runs)
                rosetta_rows = [
                    format_row("x86-64 Mach-O", "Rosetta 2", args.iterations, rosetta),
                    format_row("x86-64 Mach-O", "cpucompat", args.iterations, cpucompat),
                ]
                print(
                    f"Rosetta 2: {rosetta['checksum']} "
                    f"median={statistics.median(rosetta['times']):.1f} ms"
                )
                print(
                    f"cpucompat Mach-O: {cpucompat['checksum']} "
                    f"median={statistics.median(cpucompat['times']):.1f} ms"
                )
        else:
            rosetta_note = "Rosetta 2 comparison skipped: cc or arch is not available."

    write_report(
        args.output, args.iterations, args.warmup, args.runs,
        elf_rows, rosetta_rows, rosetta_note, java,
    )
    print(f"wrote {args.output}")
    if args.commit:
        commit_report(args.output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

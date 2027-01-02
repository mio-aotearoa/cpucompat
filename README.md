# cpucompat

A user-mode instruction-set interpreter for **x86-64**, **x86-32**, **x86-16**,
**AArch64**, **ARMv7**, **RISC-V 64**, **RISC-V 128**, **RISC-V 32**,
**PowerPC 32**, **PowerPC 64** (big- and little-endian), **JieLi pi32v2**,
**Xtensa LX6/LX7**, **Voyager FDS**, and **AMD RDNA 4** (Wave32 integer subset), implemented in
Java as a GraalVM Truffle language.

It loads static ELF32/ELF64 and thin 64-bit Mach-O executables, builds a Linux-style initial stack,
runs the guest CPU loop, and handles a small set of Linux system calls.
No native code from the guest is executed on the host.

## Build and run

Requirements: JDK 25 or newer and Maven 3.9 or newer.

```sh
mvn package
java -jar target/cpucompat-0.1.0.jar examples/hello-x86_64.elf
# or with Nix:
nix build .#cpucompat
./result/bin/cpucompat examples/hello-x86_64.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-x86_32.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-aarch64.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-arm.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-riscv64.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-riscv32.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-ppc.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-ppc64.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-ppc64le.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-riscv128.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-xtensa.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-pi32v2.elf
java -jar target/cpucompat-0.1.0.jar examples/hello-x86_16.bin
java -jar target/cpucompat-0.1.0.jar examples/hello-rdna4.bin
java -jar target/cpucompat-0.1.0.jar examples/hello-fds.bin
```

Output:

```
Hello from x86-64
Hello from x86-32
Hello from AArch64
Hello from ARMv7
Hello from RISC-V 64
Hello from RISC-V 32
Hello from PPC
Hello from PowerPC 64
Hello from PowerPC 64 LE
Hello from RISC-V 128
Hello from Xtensa
Hello from pi32v2
Hello from x86-16
Hello from RDNA 4
Hello from FDS
```

The architecture is selected from the ELF class and `e_machine` field, with
four extensions described below: RISC-V 128 uses `e_flags`, 16-bit x86 uses a
raw `X16\0` image, RDNA 4 uses `RDNA`, and Voyager FDS uses `FDS\0`.

```
usage: cpucompat [options] <program> [guest arguments...]

options:
  --max-steps N   stop after N guest instructions (0 = unlimited)
  --allow-llvm    allow trusted LLVM bitcode full host access
  --safe-memory   use managed Java arrays for guest memory
  --trace         write guest system calls to stderr
  -h, --help      show this help
```

Guest memory has two modes. By default, trusted guest code uses off-heap memory
from an arena and raw pointer access. This is the fastest mode. Use
`--safe-memory` (or the Polyglot option `cpucompat.SafeMemory=true`) to keep
guest memory in managed Java arrays instead. The default falls back to safe
memory on hosts that are not little-endian.

The CLI also recognizes WebAssembly and LLVM bitcode by magic bytes or by
the `.wasm` and `.bc` extensions. GraalWasm runs a WASI `_start` or a
zero-argument `main` export. Sulong runs LLVM programs with **full host
access**. Only use `cpucompat --allow-llvm program.bc` with trusted input.
The CPU instruction limit, syscall tracing and guest environment options
do not apply to these two runtimes.

The CPU interpreter is available through the Polyglot API:

```java
try (Context context = Context.newBuilder("cpucompat")
        .option("cpucompat.MaxSteps", "10000000")
        .arguments("cpucompat", "program.elf", "arg1")
        .build()) {
    Value exitCode = context.eval(Source.newBuilder("cpucompat", new File("program.elf"))
            .mimeType("application/x-cpucompat-elf").build());
    System.out.println(exitCode.asInt());
}
```

Truffle language options are `cpucompat.MaxSteps`, `cpucompat.Trace` and
`cpucompat.SafeMemory`.
`cpucompat.Regions` and `cpucompat.RegionThreshold` control the compiler, see
[How the GraalVM part works](#how-the-graalvm-part-works).

The CLI also accepts QEMU user-mode options: `-strace`, `-L PATH`, `-E VAR=VALUE`,
`-U VAR`, `-0 ARGV0`, `-cpu MODEL`, `-singlestep`, `-one-insn-per-tb`, and
`-version`. The Nix package installs wrapper names `cpucompat-qemu-x86_64`,
`cpucompat-qemu-i386`, `cpucompat-qemu-aarch64`, `cpucompat-qemu-arm`,
`cpucompat-qemu-riscv64`, `cpucompat-qemu-riscv128`, `cpucompat-qemu-riscv32`,
`cpucompat-qemu-ppc`, `cpucompat-qemu-ppc64`, `cpucompat-qemu-ppc64le`,
`cpucompat-qemu-xtensa`, `cpucompat-qemu-pi32v2`, `cpucompat-qemu-x86_16`, `cpucompat-qemu-fds`, and
`cpucompat-qemu-rdna4`.
Guest arguments and environment entries from `-E` are passed on the initial stack.
`-L`, `-cpu`, `-d`, `-D`, `-B`, `-R`, `-p`, `-g`, `-G`, and single-step options
are accepted for compatibility where the interpreter can ignore them.

## Pinned third-party test sources

The Nix flake pins third-party repositories by commit revision:
`riscv-tests` at `7cd98fb4c6c96ef2b9c98f232a3538d444eb089e`,
`riscv-test-env` at `a1c373ec89a3500630bafabf406108a8fc568bcc`, and
`pi32v2-isa` (the JieLi pi32v2 reference table, assembler, and linker) at
`afcf24b4e16b646df32c6c36028f14056d91d513`. The exact resolved revisions and
hashes are recorded in `flake.lock`.

```sh
nix build .#riscvTestsSrc .#riscvTestEnvSrc .#pi32v2IsaSrc
nix flake update riscv-tests riscv-test-env pi32v2-isa
nix flake update nixpkgs
```

`scripts/build-riscv-tests.sh` uses these pinned Nix sources when Nix is
available. `flake.lock` must be committed so every checkout uses the same
revisions. To override a source tree without Nix, set `RISCV_TESTS_SRC` and
`RISCV_TEST_ENV_SRC` to local checkouts. `scripts/gen-pi32v2-fixture.sh`
rebuilds `examples/hello-pi32v2.elf` from `examples/hello-pi32v2.s` with the
pinned pi32v2 assembler and linker; set `PI32V2_ISA_SRC` to a local checkout
to skip Nix.

No public official ARM A32 instruction suite comparable to `riscv-tests` was
found. `ArmCpuTest` contains checked A32 vectors, and the benchmark script below
also exercises the ARM core.

## What runs

The guest must be a static ELF executable or a thin little-endian 64-bit Mach-O executable for one of the supported
architectures (or an `X16\0` raw image for x86-16). Inputs are little-endian
except big-endian PowerPC 32 and PowerPC 64 (`hello-ppc64.elf` is big-endian,
`hello-ppc64le.elf` is little-endian). The loader rejects dynamic executables
(`PT_INTERP` or `PT_DYNAMIC`), dynamically linked Mach-O input, and unsupported input, except the `X16\0` raw image
described below. Both `ET_EXEC` and simple `ET_DYN` images are
accepted. The initial stack uses native word size (8 bytes for 64-bit guests,
4 bytes for 32-bit guests, 2 bytes for x86-16) and endianness of the guest. It contains `argc`,
`argv`, `envp` (empty by default, or filled by `-E`), and `AT_PAGESZ`,
`AT_ENTRY`, `AT_NULL` entries.

### x86-64

Implemented:

- 64-bit, 32-bit, 16-bit, and 8-bit general-purpose integer operations,
  including the legacy high-byte registers when no REX prefix is present.
- REX prefixes, ModRM/SIB addressing, RIP-relative addressing, and 32-bit
  address-size override.
- `MOV`, `MOVSXD`, `MOVZX`, `MOVSX`, `LEA`, `XCHG`, `PUSH`, `POP`, `XCHG rAX`.
- ALU operations `ADD`, `ADC`, `SUB`, `SBB`, `CMP`, `AND`, `OR`, `XOR`, `TEST`,
  `INC`, `DEC`, `NEG`, `NOT`.
- Shifts and rotates (`ROL`, `ROR`, `RCL`, `RCR`, `SHL`, `SHR`, `SAR`) by
  immediate, 1, or `CL`, and the double shifts `SHLD` and `SHRD`.
- String instructions (`MOVS`, `CMPS`, `STOS`, `LODS`, `SCAS`) with `REP`,
  `REPE`, and `REPNE`, and `CLD`/`STD`/`CLC`/`STC`/`CMC`.
- `MUL`, `IMUL` (one-, two-, and three-operand forms), `DIV`, `IDIV`.
- `JMP`, `Jcc`, `LOOP`, `CALL`, `RET`, and stack frames with `LEAVE`.
- `CMOVcc`, `SETcc`, `BSF`, `BSR`, `BSWAP`, `CQO`/`CDQ`/`CWD`, register bit
  tests (`BT`/`BTS`/`BTR`/`BTC`).
- `SYSCALL`, and `ENDBR64`/`ENDBR32` and multi-byte `NOP` as no-ops.

Not implemented: x87, SSE/AVX, atomics, FS/GS segment bases (TLS), and general
hardware exceptions.
An unsupported opcode stops execution with a diagnostic.

### x86-32

The same x86 core runs in 32-bit mode for ELF32 Intel i386 executables. It
uses 32-bit default operand and address size, the eight general registers,
32-bit stack pushes/pops, one-byte `INC`/`DEC`, and `INT 0x80` Linux system
calls. REX prefixes do not apply. The same integer instruction subset as
x86-64 is available, without 64-bit operands or `SYSCALL`.

Not implemented: 16-bit addressing (`0x67` prefix in 32-bit mode),
x87/SSE/AVX, atomics, TLS, and hardware exceptions.

### AArch64

Implemented:

- Integer add/subtract immediate, shifted register, and extended register forms.
- Logical immediate and shifted register forms (`AND`, `ORR`, `EOR`, `BICS`,
  `BIC`, `ORN`, `EON`), including `MOV` bitmask aliases.
- Move wide (`MOVN`, `MOVZ`, `MOVK`), bitfield (`SBFM`, `BFM`, `UBFM`, and
  aliases such as `UBFX`, `SBFX`, `LSL`, `LSR`, `ASR`).
- `MADD`/`MSUB`, `SMULH`/`UMULH`, `SDIV`/`UDIV`, variable shifts.
- `ADC`/`SBC`, `RBIT`, `REV`/`REV16`/`REV32`, `CLZ`, and `CLS`.
- Conditional select (`CSEL`, `CSINC`, `CSINV`, `CSNEG`) and conditional
  compare (`CCMP`, `CCMN`).
- Hints and barriers (`NOP`, `BTI`, `DMB`, `DSB`, `ISB`) as no-ops.
- Branches (`B`, `BL`, `B.cond`, `CBZ`, `CBNZ`, `TBZ`, `TBNZ`, `BR`, `BLR`,
  `RET`) and `ADR`/`ADRP`.
- Integer loads and stores: unsigned offset, unscaled, pre-index, post-index,
  register offset, literal, and load/store pair (`LDP`/`STP`).
- `SVC` with the Linux AArch64 system call convention.

Not implemented: floating point and SIMD (including their load/store forms),
atomics and exclusive accesses, system registers, exception return, pointer
authentication, and hardware exceptions.

### ARMv7

A32 (ARM state) integer interpreter for ELF32 ARM executables. Implemented:

- Conditional execution of all instructions (NZCV condition codes).
- Data processing immediate and register forms (`AND`, `EOR`, `SUB`, `RSB`,
  `ADD`, `ADC`, `SBC`, `RSC`, `TST`, `TEQ`, `CMP`, `CMN`, `ORR`, `MOV`, `BIC`,
  `MVN`) with barrel-shifter immediates, shifts, and rotate-with-extend.
- `MUL`/`MLA`/`MLS`, `UMULL`/`UMLAL`/`SMULL`/`SMLAL`/`UMAAL`, `SDIV`/`UDIV`, the
  halfword and most-significant-word multiplies (`SMULxy`, `SMLAxy`, `SMULWy`,
  `SMLAWy`, `SMLALxy`, `SMMUL`, `SMMLA`, `SMMLS`), and `MOVW`/`MOVT`.
- `CLZ`, `RBIT`, `REV`/`REV16`/`REVSH`, bitfields, `PKHBT`/`PKHTB`, and the
  saturating `QADD`/`QSUB`/`QDADD`/`QDSUB`/`SSAT`/`USAT` (without the Q flag).
- `PLD`/`PLI` and the barriers `DMB`/`DSB`/`ISB` as no-ops.
- `B`, `BL`, `BX`, `BLX`, and all conditional branches.
- Loads and stores: word, byte, halfword, and signed byte/halfword, with
  immediate or register offset, pre/post indexing, and writeback.
- `LDM`/`STM` (`PUSH`/`POP`) block transfers, extend instructions
  (`SXTB`/`SXTH`/`UXTB`/`UXTH` and their `16` and add forms), and `SVC` with the Linux ARM EABI convention.

Not implemented: Thumb/Thumb-2 instructions, floating point and NEON,
atomics/exclusive accesses, the parallel (SIMD-in-register) media instructions,
coprocessors, and hardware exceptions.

### PowerPC 32

Big-endian 32-bit PowerPC interpreter for ELF32 PowerPC executables.
Implemented:

- D-form arithmetic and logical immediates, X-form integer arithmetic,
  multiply/divide, logical, shift, and rotate/mask instructions (`rlwinm`,
  `rlwimi`, `rlwnm`).
- `CMP`/`CMPL` and immediate compares, `BC`, `B`, `BL`, `BCLR`, `BCCTR`, and
  `CTR`-based loops (`bdnz`/`bdz`).
- CR logical instructions (`crand`, `cror`, `crxor`, ...) and `mcrf`.
- Loads and stores: word, byte, halfword, signed halfword, byte-swapped
  variants, indexed forms, update forms, and `lmw`/`stmw`.
- Special registers `LR`, `CTR`, `XER`, `MFCR`/`MTCRF`, and `SC` with the
  Linux PowerPC system call convention.

Not implemented in the 32-bit core: 64-bit and little-endian PowerPC (see
PowerPC 64 below), floating point and AltiVec, atomics, and privileged state.

### PowerPC 64

ELF64 PowerPC (`e_machine=21`) in both big-endian and little-endian byte
order. Implemented: D-form arithmetic/logical immediates (`addi`, `addis`,
`ori`, `oris`, `andi.`), 64-bit X-form integer arithmetic including
`mulld`/`divd` and the carrying and high-multiply forms, the 32- and 64-bit
shift and rotate/mask instructions, `isel`, CR logical instructions, `std`/`ld` and word/byte/halfword loads and stores with
64-bit update forms, `CMP`/`CMPL` and `CMPD`/`CMPLD`, `B`/`BC`/`BCLR`/`BCCTR`,
`MFCR`/`MTCRF`, and `SC` with the PowerPC 64 Linux system call convention.

Not implemented: floating point and vector/VSX, atomics, hardware page table/privileged instructions, and full ISA coverage.

### RISC-V 128

ELF64 with `e_machine=243` and bit `0x80` set in `e_flags` selects the
128-bit core. There is no standard Linux user-mode ELF machine or ABI number
for RV128 yet, so both values are this project's convention. Registers are
128-bit `BigInteger` values; implemented: RV128I base integer instructions
(arithmetic and logical operations, shifts up to 127 bits, 64-bit loads and
stores, branches, `JAL`/`JALR`, `AUIPC`/`LUI`, `ECALL`, `WFI`, and CSR forms) and 128-bit
multiply and divide. System calls use the RISC-V Linux numbering with `a7`
and arguments `a0`-`a5`.

Not implemented: A/F/D/C extensions, standard toolchain support, and
privileged state.

### 16-bit x86

16-bit x86 runs from a nonstandard flat image, because Linux has no 16-bit
ELF ABI. The format is a 16-byte header followed by raw machine code:

| Offset | Size | Field |
|---|---:|---|
| 0 | 4 | magic `X16\0` |
| 4 | 4 | entry address (little-endian `u32`) |
| 8 | 4 | load address (little-endian `u32`) |
| 12 | 4 | image size in bytes (little-endian `u32`) |

The image is loaded into a flat 64 KiB address space; the stack starts at
`0xFFF0`, and `INT 0x80` makes Linux system calls using the x86-32 numbering
(`ax` = number, `bx`/`cx`/`dx` = arguments). Implemented: 16-bit and 8-bit
integer ALU operations, `MOV`/`XCHG`/`LEA`/`PUSH`/`POP`/`LEAVE`, `LOOPcc`/`JCXZ`, `INC`/`DEC`/`NEG`/`NOT`,
`MUL`/`IMUL`/`DIV`/`IDIV`, shifts, `JMP`/`Jcc`/`CALL`/`RET`, and `INT 0x80`.

Not implemented: real-mode segmentation/boot sector, 32-bit operand prefixes,
interrupt controller, BIOS calls, and x87.

### JieLi pi32v2

Tru32 pi32v2 interpreter following the reference in `tidelands/pi32v2-isa`.
The core has 16-bit instructions, 32-bit and 48-bit forms, 32-bit registers
with `r0` as a general register, and special registers `sp`, `rets`, and `psr`.
Implemented subset: `li.u8`, `li.neg5`, `li.u32`, `li.s16`, `li.modimm`,
`li.zero_pair`, `li.zero_hi`, `mov.rr`, `mov.r_sr`/`mov.sr_r`, `add.rr`,
`add.rrr`, `sub.rrr`, `mul.rr`, `and.rr`, `or.rr`, `xor.rr`, `lsl`/`lsr`/`asr`
register and immediate forms, `add.rri`, `add.sp_i`, `add.r_sp_i`,
`ld`/`st` word/byte/halfword and stack forms, `beqz`/`bnez`, register and flag
conditional branches, `goto`/`call` short and long forms, `goto r`/`call r`,
`push.rl`/`pop.rl`, `push`/`pop` return state, `syscall`, and `rts`.

System calls use the ARM EABI (Linux) numbering with the number and result in
`r0` and arguments in `r1`, `r2`, `r3`. No standard Linux user-mode ABI exists
for pi32v2; this convention is defined here.

Not implemented: the complete vendor instruction table, DSP/media extensions,
and a Linux kernel ABI. Results and flags of the implemented instructions follow
the hardware measurements recorded in `pi32v2-isa`. Unsupported instructions stop with a diagnostic.

### Xtensa LX6 and LX7

24-bit non-windowed Xtensa integer subset for ESP32 (LX6) and ESP32-S2/S3 (LX7)
ELF32 images (`e_machine=94`). Implemented: `L32R`, `MOVI`, `ADDI`/`ADDMI`,
`L8UI`/`L16SI`/`L16UI`/`L32I`/`S8I`/`S16I`/`S32I`, `ADD`/`SUB`/`AND`/`OR`/`XOR`,
logical and arithmetic shifts, `NEG`/`ABS`, `BEQZ`/`BNEZ`/`BLTZ`/`BGEZ`,
`BRI8` and `BRI12` integer branches, `BEQ`/`BNE`/`BLT`/`BGE`/`BLTU`/`BGEU` and
bit branches, `ADDX2/4/8`, `SUBX2/4/8`, `EXTUI`, `CALL0`, `J`, `JX`, `CALLX0`,
`RET`, `SYSCALL`, `RSR`/`WSR` of `LITBASE`, barriers, and `NOP`.

System calls use number `a2`, arguments `a6`, `a3`, `a4`, `a5`, `a8`, `a9`, and
result `a2` (the Linux Xtensa register convention), but with the asm-generic
Linux numbers instead of the Xtensa ones.

Not implemented: 16-bit narrow instructions, windowed register calls
(`CALL4`/`CALL8`/`CALL12`, `ENTRY`, `RETW`), floating point and SIMD, MAC16,
and cache/MMU control.

### Voyager FDS

The FDS core uses the raw header described below with magic `FDS\0`.
Entry, load address and payload length are even byte quantities. The program
counter addresses 4096 words, and the full data space holds 16384 little-endian
16-bit words. There is no Linux startup stack. Hardware I/O and timer delays
are stubbed. MCX adds its immediate only when the index register is nonzero.

The project reserves word `0xffff` for system calls. GR1 holds the asm-generic
call number and receives the result. GR2 through GR4 carry arguments.
For read (63) and write (64), GR3 is a word address and GR4 is a byte count.
Exit (93) takes its status from GR2.

### AMD RDNA 4

Wave32 integer interpreter for the RDNA 4 ISA described in AMD's
"RDNA4" Instruction Set Architecture Reference Guide. RDNA 4 is a GPU ISA and
has no Linux user-mode execution ABI, so the core loads a flat raw image. The
header matches the x86-16 layout above, but the magic is `RDNA`: entry `u32`,
load address `u32`, and image size `u32`, all little-endian. Code and data are
mapped at the load address. The 64-bit initial stack pointer is stored in the
SGPR pair `s30:s31`, and EXEC starts as `0xFFFFFFFF` (all 32 lanes active).

Implemented:

- SALU formats SOP1, SOP2, SOPK, SOPC, and SOPP: 32-bit integer arithmetic,
  carry and overflow, shifts, bitwise operations, bitfields, bit counts,
  compares, conditional moves and selects, `SAVEEXEC`/`WREXEC`, branches, and
  `S_ENDPGM`.
- VALU formats VOP1, VOP2, VOP3, and VOPC: 32-bit vector moves, arithmetic,
  shifts, bitwise operations, min/max, 24-bit multiply, packed compare masks,
  `V_CNDMASK_B32`, compare-mask writing to VCC/EXEC, and selected three-input
  integer instructions.
- SMEM scalar loads (`S_LOAD_B8`-style narrow loads, `S_LOAD_B32`, `S_LOAD_B64`)
  and VDS data-share loads/stores (8, 16, 32, and 64 bits). The data-share
  address space maps directly to guest memory, with no separate LDS aperture.
- All 32 lanes of a Wave32 wave, 256 VGPRs, 106 SGPRs, VCC, EXEC, SCC, M0, and
  TTMP registers.

RDNA 4 uses project-defined conventions for user-mode I/O. The reserved SOPP
opcode 63 is treated as `S_SYSCALL`. The call number is in `s0`, arguments are
in `s1` through `s6` (low 32 bits), and the result is written to `s0`. Call
numbers are the Linux asm-generic numbers (`write=64`, `exit=93`, and so on).
`S_ENDPGM` exits with the low 8 bits of `s0` as the status code.

Not implemented: floating point and vector floating point, 64-bit vector
integer operations, wave64, matrix/WMMA, texture and image instructions,
buffer resource descriptors, atomics, DPP and SDWA, and privileged or trap
handler instructions.

### RISC-V 64 and RISC-V 32

Implemented: RV64IM and RV32IM (base integer set plus the M extension). The
32-bit core uses 32-bit registers, addresses, `LW`/`SW` accesses, and 32-bit
multiply/divide high-half results; it has no `*W` or doubleword instructions.

- `LUI`, `AUIPC`, `JAL`, `JALR`, all conditional branches.
- Loads and stores: `LB`, `LH`, `LW`, `LD`, `LBU`, `LHU`, `LWU`, `SB`, `SH`,
  `SW`, `SD`.
- Integer register-immediate and register-register operations, including the
  32-bit `*W` forms and sign extension.
- `MUL`, `MULH`, `MULHSU`, `MULHU`, `DIV`, `DIVU`, `REM`, `REMU` and their
  `*W` forms.
- `FENCE`/`FENCE.I` as no-ops, `ECALL`, `WFI`, `MRET`, and the unprivileged
  CSR instructions (`CSRRW`/`CSRRS`/`CSRRC` and immediate forms) with a simple
  CSR file and hardwired zero for `mhartid` and the cycle counters.

Not implemented: compressed 16-bit instructions (RVC), floating point, atomics,
privileged state, traps/interrupts, debug/trace triggers, and hardware
exceptions. Compile test programs with RVC disabled, for example
`-mcpu=baseline_rv64-c` or `-mcpu=baseline_rv32-c` with Zig's clang.

The official `riscv-tests` user-level integer suites (`rv64ui`, `rv64um`,
`rv32ui`, `rv32um`) are included as prebuilt ELF fixtures and run as JUnit
dynamic tests.

## Benchmark

`benchmarks/coremark/` vendors the official EEMBC CoreMark source and license,
with a freestanding port for the supported guest architectures. `scripts/benchmark.sh`
builds CoreMark and compares `cpucompat` with QEMU user mode. It also
runs a QEMU full-system x86-64 Linux guest when a kernel is available. On this
machine the host kernel is used through `/run/booted-system/kernel`; set
`BENCH_SYSTEM_KERNEL` and `BENCH_SYSTEM_ARCH` to test another architecture.

```sh
nix build .#coremarkSrc -o target/coremark-src
ZIG=/path/to/zig scripts/benchmark.sh
```

Each command is warmed up twice and measured five times by default. The output
reports the median, minimum and maximum measured times, and every run must
produce the same checksum. Set `BENCH_WARMUP` and `BENCH_RUNS` to change those
counts. For example, with QEMU in `PATH`:

```
cpucompat                   median=1028 ms  min=1019 max=1041 runs=5  crcfinal : 0x988c
qemu-x86_64 (user)          median=  20 ms  min=  19 max=  22 runs=5  crcfinal : 0x988c
qemu-system-x86_64 (linux)  median=3000 ms  min=2981 max=3024 runs=5  crcfinal : 0x988c
```

On Apple Silicon macOS, the script also builds a Darwin Mach-O benchmark and
runs it through Rosetta 2. Set `BENCH_ROSETTA=0` to skip that run. Rosetta is
only available on Apple Silicon macOS, so it is omitted on other hosts.

Set `BENCH_QEMU_SYSTEM=0` or `BENCH_QEMU_USER=0` to skip those runs.
`BENCH_ITERATIONS` controls the CoreMark iteration count and defaults to 2000.
CoreMark's official reporting rules require a run of at least ten seconds.

Both benchmark scripts need a GraalVM JDK so that Truffle compiles the hot guest
code. They use `JAVA` when set, else `target/graalvm/bin/java`, else
`GRAALVM_HOME/bin/java`, else `java` in `PATH`; the selected JDK must report
`GraalVM` in `java -version`. Set `JAVA=/path/to/graalvm/bin/java` to choose one
explicitly. The shell benchmark runs `cpucompat` through `BenchmarkMain` when the
launcher is `java -jar` or the built jar exists. Other launchers still start a
new process for each run.

`BenchmarkMain` runs all warm-up and measured executions in one Truffle context:

```sh
nix build .#default -o target/cpucompat-result
java -cp target/cpucompat-result/share/java/cpucompat.jar \
  com.cpucompat.BenchmarkMain --warmup 2 --runs 3 --max-steps 0 \
  target/bench/bench-rosetta-2000
```

`BenchmarkMain` prints a timing for every warm-up and measured execution. Each
run resets the guest memory, CPU and system calls, and reuses the recorded and
compiled regions, so the measured runs use the code warmed up by earlier runs.
It disables background compilation, so a warm-up run waits for Truffle
compilations to finish instead of timing while compiler threads still run.
GraalWasm modules and Sulong bitcode also run in one context, so their compiled code is reused too.

`scripts/benchmark-report.py` builds CoreMark, runs every ELF architecture with
`BenchmarkMain`, and compares x86-64 Mach-O execution under Rosetta 2 on Apple
Silicon macOS. It writes a Markdown table to `benchmarks/RESULTS.md`. Use
`BENCH_ITERATIONS` (default 200), `BENCH_WARMUP` (default 3), and `BENCH_RUNS`
(default 3) to change the run counts. Add `--commit` to commit the updated
report automatically.

```sh
scripts/benchmark-report.py
scripts/benchmark-report.py --commit
```

## System calls

The same operations are exposed under each architecture's Linux system call
numbers:

| Operation | x86-64 | x86-32/16 | AArch64 | ARM/pi32v2 | RISC-V 32/64/128 | PowerPC 32/64 | Xtensa | RDNA 4 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `read` (stdin only) | 0 | 3 | 63 | 3 | 63 | 3 | 63 | 63 |
| `write` (stdout/stderr) | 1 | 4 | 64 | 4 | 64 | 4 | 64 | 64 |
| `close` | 3 | 6 | 57 | 6 | 57 | 6 | 57 | 57 |
| `mmap` (anonymous, private) | 9 | 192 (`mmap2`) | 222 | 192 (`mmap2`) | 222 | 90, and 192 (`mmap2`) on 32-bit | 222 | 222 |
| `munmap` (accepted, no-op) | 11 | 91 | 215 | 91 | 215 | 91 | 215 | 215 |
| `brk` | 12 | 45 | 214 | 45 | 214 | 45 | 214 | 214 |
| `exit` | 60 | 1 | 93 | 1 | 93 | 1/0 | 93 | 93 |
| `exit_group` | 231 | 252 | 94 | 248 | 94 | 234/234 | 94 | 94 |

ARM and pi32v2 use the Linux EABI numbers (`write=4`, `exit=1`); PowerPC 64
uses `exit=0` (and `exit_group=234`) as in the Linux PowerPC64 ABI; AArch64,
RISC-V, Xtensa, and RDNA 4 use asm-generic numbers. x86-16 uses the x86-32 `INT 0x80`
numbering. `read` and `write` map directly to the host
`InputStream`/`OutputStream` given to the Truffle context. Anonymous `mmap`
returns memory from a fixed address range (`0x700000000000` for 64-bit,
`0x40000000` for 32-bit) and skips pages already in use. A guest may map at
most three quarters of the maximum JVM heap; beyond that `mmap` and `brk` fail,
so raise `-Xmx` for larger guests. PowerPC reports errors in `CR0.SO`, and
Mach-O guests in the carry flag, both with a positive error number. File-backed
`mmap`, `openat`, `fstat`, `ioctl`, signals, threads, `arch_prctl`, and other
calls return `-ENOSYS` (or are reported as unsupported). x86-32 uses
`int 0x80`; `sysenter` is not implemented.

## How the GraalVM part works

`CpuLanguage` is a Truffle language registered with the `truffle-dsl-processor`.
A `Source` (ELF bytes) is parsed into a `RootNode` call target. The root node
runs `CpuContext.runProgram`, which creates fresh guest memory, loads the ELF,
sets up the CPU and system call handler, and loops `cpu.step()` until exit or
the step limit. Each CPU has its own decoder and state class; the shared pieces
are the sparse page memory, ELF loader, system call layer, and Truffle wrapper.

This build uses Truffle API `25.6.5.1`. It is a real Truffle language embeddable
through the Polyglot API. Guest code starts in a Java interpreter loop. The hot
x86 and PowerPC dispatch loops use GraalVM `BytecodeInterpreterSwitch` host hints;
x86 also uses the threaded-switch hint and cached decoded blocks.

On a GraalVM JDK, hot guest code is then compiled to machine code. This works for
x86-64, x86-32, AArch64, ARMv7, RISC-V 64 and 32, and PowerPC 32 and 64:

1. `Regions` counts backward jumps. When a target is hot, it records the
   instructions that the interpreter executes, and how often each jump between them
   is taken.
2. The recorded code is divided into regions of about 100 instructions, so that the
   most frequent jumps stay inside a region. Small regions compile in parallel.
3. `RegionRootNode` executes a region with the same `execute` methods as the
   interpreter. The instruction words are compilation constants, so Truffle's
   partial evaluation unrolls the region and folds the decoding. Flags are kept in a
   private copy, so the compiler drops flag results that are never used.
4. The interpreter continues until the compiled code is ready. Code that becomes hot
   later gets its own regions.

The program image with the first 16 MiB of its heap, the stack, and the first 32 MiB of
mappings each have contiguous host storage. Accesses there need one check of the page
permissions; other addresses need a page lookup.

Regions are checked against the version of their code pages, so self-modifying
code works, and the step limit stays exact. System calls always run in the
interpreter. Running the same program again in one context resets the guest
memory, CPU and system calls and reuses the regions, so warm-up runs keep their
compiled code. The option `cpucompat.Regions` is `auto` by default, which uses regions
only if the Truffle runtime can compile. A stock OpenJDK cannot, and uses the
interpreter loop alone. `false` turns regions off, and `true` also runs them without
a compiler, which is slow and meant for tests. `cpucompat.RegionThreshold` is the
number of backward jumps to an address before its code is recorded.

### Relationship to GraalVM's LLVM runtime (Sulong)

Sulong is the official GraalVM LLVM bitcode runtime. It is not a machine-code
emulator: its input is LLVM bitcode (optionally embedded in an ELF), not x86-64,
AArch64, or RISC-V instructions. Its memory/pointer classes are tied to LLVM
types and its POSIX layer calls host libraries. I reviewed it and reused the
Truffle language package pattern only; none of its runtime classes are
dependencies or copied into this project.

## Project layout

```
src/main/java/com/cpucompat/
  Main.java                 CLI
  Arch.java                 supported ELF machines
  memory/Memory.java        sparse 4 KiB page memory (native or managed storage)
  elf/ElfLoader.java        static ELF32/ELF64 loader
  elf/MachOLoader.java      static Mach-O x86-64 and arm64 loader
  sys/SyscallHandler.java   Linux user-mode system calls
  cpu/x86/X86Cpu.java       x86-64 and x86-32 decoder and CPU
  cpu/aarch64/AArch64Cpu.java
  cpu/arm/ArmCpu.java       ARMv7 A32 decoder and CPU
  cpu/riscv/RiscvCpu.java
  cpu/riscv/Riscv32Cpu.java
  cpu/ppc/PowerPcCpu.java   big-endian PowerPC 32 decoder and CPU
  cpu/ppc/PowerPc64Cpu.java PowerPC 64 big- and little-endian CPU
  cpu/riscv/Riscv128Cpu.java 128-bit RISC-V CPU
  cpu/xtensa/XtensaCpu.java  Xtensa LX6/LX7 24-bit subset
  cpu/pi32v2/Pi32V2Cpu.java  JieLi pi32v2 CPU
  cpu/x86/X86_16Cpu.java     16-bit x86 CPU
  cpu/fds/FdsCpu.java        Voyager FDS CPU
  embedded/EmbeddedRunner.java  GraalWasm and Sulong CLI support
  cpu/rdna4/Rdna4Cpu.java    RDNA 4 Wave32 integer CPU
  elf/RawImageLoader.java    x86-16, FDS and RDNA 4 raw image loader
  truffle/CpuLanguage.java  Truffle registration, options, parse, root node
  truffle/CpuContext.java   guest process startup and execution loop
  truffle/Regions.java      finds and records hot guest code
  truffle/RegionRootNode.java compiled form of recorded guest code
src/test/java/...           unit tests and end-to-end Truffle tests
src/test/resources/riscv-tests/  prebuilt official riscv-tests ELF fixtures
examples/                   source and prebuilt ELF fixtures
scripts/gen-elf-fixtures.py generator for the original hand-assembled fixtures
scripts/gen-more-fixtures.py generator for newer architecture fixtures
scripts/gen-pi32v2-fixture.sh rebuilds hello-pi32v2.elf using pi32v2-isa
src/test/native/            sources of the QEMU-checked test programs
src/test/resources/torture/ prebuilt test programs and their QEMU output
scripts/gen-torture-tests.sh rebuilds those programs and the recorded output
scripts/build-riscv-tests.sh rebuilds the official RISC-V test fixtures
src/test/native/linux-boot/ kernel options and init program of the Linux boot test
scripts/build-linux-boot-fixture.sh builds that kernel and its initramfs in target/linux-boot
scripts/benchmark.sh       builds and compares the integer benchmark
scripts/benchmark-report.py builds CoreMark and writes benchmarks/RESULTS.md
benchmarks/RESULTS.md      generated CoreMark results table
benchmarks/coremark/        official CoreMark source and freestanding port
flake.nix, flake.lock      Nix package, pinned Nixpkgs and test source inputs
```

## Tests and examples

```sh
mvn test
```

The test suite checks:

- the hand-written hello-world fixtures through the full Truffle CLI on all
  fifteen architectures,
- compiled freestanding C programs on all seven architectures (loop, function
  calls, stack frames, decimal output, `argc`/`argv`, exit status),
- the official RISC-V ISA tests `rv64ui`, `rv64um`, `rv32ui`, `rv32um` from
  `riscv-tests` (119 prebuilt ELF fixtures, run as JUnit dynamic tests),
- programs in `src/test/native/` whose output must match QEMU user mode: a C
  torture program on nine targets, instruction-level tests of results and flags
  for x86, ARM, AArch64, and PowerPC, and random Xtensa programs. They are
  prebuilt; `scripts/gen-torture-tests.sh` rebuilds them with Zig and QEMU. Each
  program runs once in the interpreter and once with regions,
- a Linux 6.12 boot in RISC-V full-system mode: the kernel must reach user space,
  where an init program checks paging, fork, pipes, timers, preemption, SIGSEGV
  and procfs, and then powers the machine off. The kernel is not checked in: run
  `scripts/build-linux-boot-fixture.sh` once on Linux, or the test is skipped,
- exact step limits, self-modifying code and faults inside regions,
- direct CPU tests for multiply, shifts, stack loads/stores, branches, ALU flags,
  `push`/`pop`, 128-bit RISC-V wraparound, PowerPC 64 in both byte orders,
  pi32v2 arithmetic/stack/branches, Xtensa and x86-16 arithmetic, RDNA 4
  scalar/vector/memory operations, and the exit system call,
- step limit, syscall tracing, and usage errors.

Prebuilt fixtures in `examples/`:

- `hello-x86_64.elf` (GNU `gcc -nostdlib -static`),
- `hello-aarch64.elf`, `hello-riscv64.elf`, `hello-riscv32.elf` (generated by
  `scripts/gen-elf-fixtures.py`),
- `hello-x86_32.elf`, `hello-arm.elf`, `hello-ppc.elf` (assembled from
  `hello-*.s` with Zig's clang),
- `hello-ppc64.elf`, `hello-ppc64le.elf`, `hello-riscv128.elf`,
  `hello-xtensa.elf`, `hello-x86_16.bin`, `hello-rdna4.bin`, `hello-fds.bin` (generated by
  `scripts/gen-more-fixtures.py`),
- `hello-pi32v2.elf` (assembled and linked from `hello-pi32v2.s` by the pinned
  `pi32v2-isa` tools via `scripts/gen-pi32v2-fixture.sh`),
- `argdemo-*.elf` compiled from `argdemo-*.c` and `start-*.s` with Zig's clang
  using `-nostdlib -static -fno-pie -no-pie -fno-stack-protector -O1` and no
  floating-point/SIMD instructions (plus `-march=i386 -mno-sse -mno-mmx` for
  x86-32, `-mcpu=baseline_rv64-c`/`baseline_rv32-c` for RISC-V, and
  `-mcpu=ppc` for PowerPC).

The C fixtures use inline system call assembly, so they need no libc.

## Scope and limitations

- Single-threaded. User mode has no kernel, no signals and no threads.
- Full-system mode (`-kernel`) exists for RISC-V 64 only: one RV64IMAC hart with
  Sv39, built-in SBI firmware, a CLINT and an output-only UART. It has no FPU, no
  external interrupt controller and no disk or network.
- Static executables only. Dynamic linking and libc startup are out of scope.
- Unsupported instructions raise a clear diagnostic with the instruction word
  and program counter.
- Each architecture implements a practical integer subset, not the full ISA.
- RISC-V 128, x86-16, and RDNA 4 use the project-defined formats above because
  no standard Linux user-mode ABI exists for them; JieLi pi32v2 uses the
  project's ARM EABI system call convention, and RDNA 4 uses the `S_SYSCALL`
  extension and register convention described above.
- PowerPC 32 is big-endian only; PowerPC 64 supports both byte orders.
- Xtensa support is 24-bit non-windowed only; 16-bit narrow and windowed call
  instructions are not implemented.

## License

Mozilla Public License 2.0. See `LICENSE`. The prebuilt official RISC-V test
fixtures in `src/test/resources/riscv-tests/` come from `riscv-tests` and are
distributed under their BSD 3-Clause license, included in that directory.

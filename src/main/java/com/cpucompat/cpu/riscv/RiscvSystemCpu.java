/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.riscv;

import com.cpucompat.Arch;
import com.cpucompat.cpu.Cpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.memory.MemoryFault;
import java.io.PrintStream;
import java.util.concurrent.locks.LockSupport;

/**
 * One RV64IMAC hart with M, S and U mode, Sv39 translation, a CLINT and a 16550 UART.
 * The emulator itself acts as the SBI firmware, so a kernel starts directly in S mode.
 */
public final class RiscvSystemCpu implements Cpu {
    private static final int FETCH = 0;
    private static final int LOAD = 1;
    private static final int STORE = 2;

    private static final int SSTATUS = 0x100, SIE = 0x104, STVEC = 0x105, SCOUNTEREN = 0x106;
    private static final int SSCRATCH = 0x140, SEPC = 0x141, SCAUSE = 0x142, STVAL = 0x143, SIP = 0x144;
    private static final int SATP = 0x180;
    private static final int MSTATUS = 0x300, MISA = 0x301, MEDELEG = 0x302, MIDELEG = 0x303, MIE = 0x304;
    private static final int MTVEC = 0x305, MCOUNTEREN = 0x306;
    private static final int MSCRATCH = 0x340, MEPC = 0x341, MCAUSE = 0x342, MTVAL = 0x343, MIP = 0x344;

    private static final long STATUS_SIE = 1L << 1;
    private static final long STATUS_MIE = 1L << 3;
    private static final long STATUS_SPIE = 1L << 5;
    private static final long STATUS_MPIE = 1L << 7;
    private static final long STATUS_SPP = 1L << 8;
    private static final long STATUS_MPP = 3L << 11;
    private static final long STATUS_SUM = 1L << 18;
    private static final long STATUS_MXR = 1L << 19;
    private static final long STATUS_UXL_64 = 2L << 32;
    private static final long STATUS_SXL_64 = 2L << 34;
    private static final long SSTATUS_MASK =
            STATUS_SIE | STATUS_SPIE | STATUS_SPP | STATUS_SUM | STATUS_MXR;
    private static final long MSTATUS_MASK = SSTATUS_MASK | STATUS_MIE | STATUS_MPIE | STATUS_MPP;

    private static final long SSIP = 1L << 1;
    private static final long STIP = 1L << 5;
    private static final long MTIP = 1L << 7;
    private static final long SEIP = 1L << 9;
    /** Interrupts in the order in which they are taken. */
    private static final int[] INTERRUPT_PRIORITY = {11, 3, 7, 9, 1, 5};

    /** Every exception that S mode can handle; SBI firmware forwards the same ones. */
    private static final long DEFAULT_MEDELEG = 0xB1FF;
    private static final long DEFAULT_MIDELEG = SSIP | STIP | SEIP;

    private static final long CLINT_BASE = 0x02000000L;
    private static final long CLINT_SIZE = 0x10000L;
    private static final long UART_BASE = 0x10010000L;
    private static final long UART_SIZE = 0x100L;
    /** Devices are below this address and RAM is above it. */
    private static final long DEVICE_END = 0x80000000L;

    private static final int NANOS_PER_TICK = 100; // the device tree says 10 MHz
    /** Steps between two looks at the host clock. */
    private static final int TIMER_POLL_STEPS = 256;
    private static final long MAX_IDLE_NANOS = 10_000_000L;

    private static final int TLB_SIZE = 1024;

    private final Memory memory;
    private final PrintStream out;

    private final long[] x = new long[32];
    private long pc;
    private int mode = 3; // 3=M, 1=S, 0=U
    private final long[] csr = new long[4096];
    private long currentInsnAddr;
    private boolean halted;
    private int exitCode;

    /** Physical address of the LR reservation, or -1. */
    private long reservation = -1;

    private final long clockStart = System.nanoTime();
    private int timerPoll;
    private long mtimecmp = -1; // CLINT comparator, raises MTIP
    private long stimecmp = -1; // set through SBI, raises STIP

    private final int[] uart = new int[8];
    private int uartDivisor;

    // One direct-mapped TLB for each access type. A tag is the virtual page address with the
    // privilege state that the permission check used in the low bits; 0 marks an empty entry.
    private final long[][] tlbTags = new long[3][TLB_SIZE];
    private final long[][] tlbPages = new long[3][TLB_SIZE];

    public RiscvSystemCpu(Memory memory, PrintStream out) {
        this.memory = memory;
        this.out = out;
        resetCsrs();
    }

    private void resetCsrs() {
        java.util.Arrays.fill(csr, 0);
        csr[MISA] = (2L << 62) | (1 << 0) | (1 << 2) | (1 << 8) | (1 << 12) | (1 << 18) | (1 << 20); // ACIMSU
        csr[MEDELEG] = DEFAULT_MEDELEG;
        csr[MIDELEG] = DEFAULT_MIDELEG;
        flushTlb();
    }

    @Override
    public Arch arch() { return Arch.RISCV64; }

    /** Hands over to a kernel in S mode, as SBI firmware does: a0 = hart id, a1 = device tree. */
    public void startInSupervisorMode(long entry, long dtbAddr, long stackTop) {
        init(entry, stackTop);
        mode = 1;
        x[10] = 0;
        x[11] = dtbAddr;
    }

    @Override
    public void init(long entry, long stackPointer) {
        java.util.Arrays.fill(x, 0);
        resetCsrs();
        mode = 3;
        x[2] = stackPointer;
        pc = entry;
    }

    @Override
    public long register(int index) { return x[index]; }

    @Override
    public boolean halted() { return halted; }

    @Override
    public int exitCode() { return exitCode; }

    @Override
    public long pc() { return pc; }

    // ---- Address translation ----

    private void flushTlb() {
        for (long[] tags : tlbTags) {
            java.util.Arrays.fill(tags, 0);
        }
    }

    private long translate(long va, int type) {
        long satp = csr[SATP];
        if (mode == 3 || satp == 0) {
            return va;
        }
        // Bit 0 marks a valid entry, bit 1 is S mode, and SUM and MXR land in bits 2 and 3.
        long tag = (va & ~0xFFFL) | 1 | (mode << 1) | ((csr[MSTATUS] >>> 16) & 0xC);
        int slot = (int) (va >>> 12) & (TLB_SIZE - 1);
        if (tlbTags[type][slot] == tag) {
            return tlbPages[type][slot] | (va & 0xFFF);
        }
        long page = walk(satp, va, type);
        tlbTags[type][slot] = tag;
        tlbPages[type][slot] = page;
        return page | (va & 0xFFF);
    }

    /** Walks the Sv39 page table and returns the physical address of the 4 KiB page. */
    private long walk(long satp, long va, int type) {
        if ((va << 25) >> 25 != va) {
            throw pageFault(type, va);
        }
        long table = (satp & ((1L << 44) - 1)) << 12;
        for (int level = 2; level >= 0; level--) {
            int shift = 12 + 9 * level;
            long pteAddress = table + ((va >>> shift) & 0x1FF) * 8;
            long pte;
            try {
                pte = memory.read64(pteAddress);
            } catch (MemoryFault f) {
                throw accessFault(type, va);
            }
            boolean r = (pte & 2) != 0;
            boolean w = (pte & 4) != 0;
            boolean x = (pte & 8) != 0;
            if ((pte & 1) == 0 || (w && !r)) {
                throw pageFault(type, va);
            }
            long target = ((pte >>> 10) & ((1L << 44) - 1)) << 12;
            if (!r && !x) {
                table = target;
                continue;
            }
            boolean user = (pte & 16) != 0;
            boolean allowed = switch (type) {
                case FETCH -> x;
                case LOAD -> r || (x && (csr[MSTATUS] & STATUS_MXR) != 0);
                default -> w;
            };
            if (mode == 0) {
                allowed &= user;
            } else if (user) {
                allowed &= type != FETCH && (csr[MSTATUS] & STATUS_SUM) != 0;
            }
            long offsetMask = (1L << shift) - 1;
            if (!allowed || (target & offsetMask) != 0) {
                throw pageFault(type, va);
            }
            long updated = pte | (1L << 6) | (type == STORE ? 1L << 7 : 0); // A and D
            if (updated != pte) {
                memory.write64(pteAddress, updated);
            }
            return (target | (va & offsetMask)) & ~0xFFFL;
        }
        throw pageFault(type, va);
    }

    private Trap pageFault(int type, long va) {
        return new Trap(type == FETCH ? 12 : type == LOAD ? 13 : 15, va, currentInsnAddr);
    }

    private Trap accessFault(int type, long va) {
        return new Trap(type == FETCH ? 1 : type == LOAD ? 5 : 7, va, currentInsnAddr);
    }

    // ---- Memory and device access ----

    /** Loads 1, 2, 4 or 8 bytes without sign extension. */
    private long load(long va, int size) {
        if ((va & 0xFFF) + size > 0x1000) {
            long value = 0;
            for (int i = 0; i < size; i++) {
                value |= load(va + i, 1) << (8 * i);
            }
            return value;
        }
        return loadPhysical(translate(va, LOAD), va, size);
    }

    private void store(long va, long value, int size) {
        if ((va & 0xFFF) + size > 0x1000) {
            translate(va, STORE); // both pages must be writable before anything changes
            translate(va + size - 1, STORE);
            for (int i = 0; i < size; i++) {
                store(va + i, value >>> (8 * i), 1);
            }
            return;
        }
        storePhysical(translate(va, STORE), va, value, size);
    }

    private long loadPhysical(long pa, long va, int size) {
        if (pa >= 0 && pa < DEVICE_END) {
            if (pa >= CLINT_BASE && pa < CLINT_BASE + CLINT_SIZE) return clintRead(pa - CLINT_BASE, size);
            if (pa >= UART_BASE && pa < UART_BASE + UART_SIZE) return uartRead((int) (pa - UART_BASE));
            throw accessFault(LOAD, va);
        }
        try {
            return switch (size) {
                case 1 -> memory.read8(pa);
                case 2 -> memory.read16(pa);
                case 4 -> memory.read32(pa);
                default -> memory.read64(pa);
            };
        } catch (MemoryFault f) {
            throw accessFault(LOAD, va);
        }
    }

    private void storePhysical(long pa, long va, long value, int size) {
        if (pa >= 0 && pa < DEVICE_END) {
            if (pa >= CLINT_BASE && pa < CLINT_BASE + CLINT_SIZE) {
                clintWrite(pa - CLINT_BASE, value, size);
            } else if (pa >= UART_BASE && pa < UART_BASE + UART_SIZE) {
                uartWrite((int) (pa - UART_BASE), (int) value & 0xFF);
            } else {
                throw accessFault(STORE, va);
            }
            return;
        }
        try {
            switch (size) {
                case 1 -> memory.write8(pa, (int) value);
                case 2 -> memory.write16(pa, (int) value);
                case 4 -> memory.write32(pa, value);
                default -> memory.write64(pa, value);
            }
        } catch (MemoryFault f) {
            throw accessFault(STORE, va);
        }
    }

    private int fetch16(long va) {
        long pa = translate(va, FETCH);
        try {
            return memory.read16(pa);
        } catch (MemoryFault f) {
            throw accessFault(FETCH, va);
        }
    }

    // CLINT
    private long clintRead(long offset, int size) {
        long register = switch ((int) offset & ~7) {
            case 0xBFF8 -> mtime();
            case 0x4000 -> mtimecmp;
            default -> 0;
        };
        long value = register >>> (8 * (offset & 7));
        return size == 8 ? value : value & ((1L << (8 * size)) - 1);
    }

    private void clintWrite(long offset, long value, int size) {
        if ((offset & ~7) == 0x4000) {
            int shift = 8 * (int) (offset & 7);
            long mask = (size == 8 ? -1L : (1L << (8 * size)) - 1) << shift;
            mtimecmp = (mtimecmp & ~mask) | ((value << shift) & mask);
            timerPoll = 0;
        }
    }

    private long mtime() {
        return (System.nanoTime() - clockStart) / NANOS_PER_TICK;
    }

    // UART: a 16550 without an interrupt line or input, whose transmitter is always ready
    private int uartRead(int offset) {
        boolean divisorLatch = (uart[3] & 0x80) != 0;
        return switch (offset) {
            case 0 -> divisorLatch ? uartDivisor & 0xFF : 0;
            case 1 -> divisorLatch ? uartDivisor >>> 8 : uart[1];
            // Interrupt identification. Without an interrupt line the driver polls this, and
            // it only sends more when "transmitter empty" is reported while it is enabled.
            case 2 -> ((uart[2] & 1) != 0 ? 0xC0 : 0) | ((uart[1] & 2) != 0 ? 2 : 1);
            case 3, 4, 7 -> uart[offset];
            case 5 -> 0x60; // transmitter empty
            case 6 -> 0xB0; // carrier, DSR and CTS
            default -> 0;
        };
    }

    private void uartWrite(int offset, int value) {
        boolean divisorLatch = (uart[3] & 0x80) != 0;
        if (offset == 0 && divisorLatch) {
            uartDivisor = (uartDivisor & 0xFF00) | value;
        } else if (offset == 0) {
            out.write(value);
            out.flush();
        } else if (offset == 1 && divisorLatch) {
            uartDivisor = (uartDivisor & 0xFF) | (value << 8);
        } else if (offset < uart.length) {
            uart[offset] = value;
        }
    }

    // ---- CSRs ----

    private Trap illegal(long insn) {
        return new Trap(2, insn, currentInsnAddr);
    }

    private long readCsr(int index, long insn) {
        if (mode < ((index >>> 8) & 3)) {
            throw illegal(insn);
        }
        return switch (index) {
            case SSTATUS -> (csr[MSTATUS] & SSTATUS_MASK) | STATUS_UXL_64;
            case SIE -> csr[MIE] & csr[MIDELEG];
            case SIP -> csr[MIP] & csr[MIDELEG];
            case MSTATUS -> csr[MSTATUS] | STATUS_UXL_64 | STATUS_SXL_64;
            case 0xC01 -> mtime(); // time
            case 0xC00, 0xC02 -> (System.nanoTime() - clockStart); // cycle, instret
            case 0xF11, 0xF12, 0xF13, 0xF14 -> 0; // vendor, architecture, implementation, hart
            case STVEC, SCOUNTEREN, SSCRATCH, SEPC, SCAUSE, STVAL, SATP,
                    MISA, MEDELEG, MIDELEG, MIE, MTVEC, MCOUNTEREN,
                    MSCRATCH, MEPC, MCAUSE, MTVAL, MIP -> csr[index];
            default -> {
                if (!isPmp(index)) {
                    throw illegal(insn);
                }
                yield csr[index];
            }
        };
    }

    private static boolean isPmp(int index) {
        return index >= 0x3A0 && index < 0x3F0;
    }

    private void writeCsr(int index, long value, long insn) {
        if (mode < ((index >>> 8) & 3) || (index >>> 10) == 3) {
            throw illegal(insn);
        }
        switch (index) {
            case SSTATUS -> csr[MSTATUS] = (csr[MSTATUS] & ~SSTATUS_MASK) | (value & SSTATUS_MASK);
            case MSTATUS -> csr[MSTATUS] = value & MSTATUS_MASK;
            case SIE -> csr[MIE] = (csr[MIE] & ~csr[MIDELEG]) | (value & csr[MIDELEG]);
            case SIP -> csr[MIP] = (csr[MIP] & ~SSIP) | (value & SSIP);
            case MIP -> csr[MIP] = (csr[MIP] & ~DEFAULT_MIDELEG) | (value & DEFAULT_MIDELEG);
            case SATP -> {
                int scheme = (int) (value >>> 60);
                if (scheme == 0) {
                    csr[SATP] = 0;
                } else if (scheme == 8) {
                    csr[SATP] = value;
                } else {
                    return; // an unsupported scheme leaves satp unchanged
                }
                flushTlb();
            }
            case SEPC, MEPC -> csr[index] = value & ~1L;
            case MISA -> { }
            default -> {
                readCsr(index, insn); // raises an illegal instruction trap if it does not exist
                csr[index] = value;
            }
        }
    }

    // ---- Traps and interrupts ----

    private void deliverTrap(Trap t) {
        boolean interrupt = t.cause < 0;
        int code = (int) (t.cause & 0x3F);
        long delegated = interrupt ? csr[MIDELEG] : csr[MEDELEG];
        long status = csr[MSTATUS];
        long vector;
        reservation = -1;
        if (mode != 3 && ((delegated >>> code) & 1) != 0) {
            csr[SEPC] = t.epc;
            csr[SCAUSE] = t.cause;
            csr[STVAL] = t.tval;
            csr[MSTATUS] = (status & ~(STATUS_SPP | STATUS_SPIE | STATUS_SIE))
                    | (mode == 1 ? STATUS_SPP : 0)
                    | ((status & STATUS_SIE) != 0 ? STATUS_SPIE : 0);
            mode = 1;
            vector = csr[STVEC];
        } else {
            csr[MEPC] = t.epc;
            csr[MCAUSE] = t.cause;
            csr[MTVAL] = t.tval;
            csr[MSTATUS] = (status & ~(STATUS_MPP | STATUS_MPIE | STATUS_MIE))
                    | ((long) mode << 11)
                    | ((status & STATUS_MIE) != 0 ? STATUS_MPIE : 0);
            mode = 3;
            vector = csr[MTVEC];
        }
        pc = (vector & ~3L) + ((vector & 1) != 0 && interrupt ? 4L * code : 0);
        if (vector == 0) { // no handler is installed
            halted = true;
            exitCode = 1;
        }
    }

    private void updateTimers() {
        timerPoll = TIMER_POLL_STEPS;
        long now = mtime();
        long pending = csr[MIP] & ~(STIP | MTIP);
        if (Long.compareUnsigned(now, stimecmp) >= 0) pending |= STIP;
        if (Long.compareUnsigned(now, mtimecmp) >= 0) pending |= MTIP;
        csr[MIP] = pending;
    }

    private boolean takeInterrupt() {
        if (--timerPoll < 0) {
            updateTimers();
        }
        long pending = csr[MIP] & csr[MIE];
        if (pending == 0) {
            return false;
        }
        long status = csr[MSTATUS];
        boolean machineEnabled = mode < 3 || (status & STATUS_MIE) != 0;
        boolean supervisorEnabled = mode < 1 || (mode == 1 && (status & STATUS_SIE) != 0);
        long enabled = (machineEnabled ? pending & ~csr[MIDELEG] : 0)
                | (supervisorEnabled ? pending & csr[MIDELEG] : 0);
        for (int code : INTERRUPT_PRIORITY) {
            if (((enabled >>> code) & 1) != 0) {
                deliverTrap(new Trap(Long.MIN_VALUE | code, 0, pc));
                return true;
            }
        }
        return false;
    }

    /** WFI: sleeps until the next timer event, but not for long, so that step() returns. */
    private void waitForInterrupt() {
        updateTimers();
        if ((csr[MIP] & csr[MIE]) == 0) {
            long next = Long.compareUnsigned(stimecmp, mtimecmp) < 0 ? stimecmp : mtimecmp;
            long ticks = next - mtime();
            boolean soon = Long.compareUnsigned(ticks, MAX_IDLE_NANOS / NANOS_PER_TICK) < 0;
            LockSupport.parkNanos(soon ? ticks * NANOS_PER_TICK : MAX_IDLE_NANOS);
            timerPoll = 0;
        }
    }

    // ---- Step ----
    @Override
    public void step() {
        if (halted) return;
        try {
            if (takeInterrupt()) return;
            currentInsnAddr = pc;
            int half = fetch16(pc);
            if ((half & 3) != 3) {
                long insn = RiscvCpu.expandCompressed(half, pc);
                if (insn == 0) throw illegal(half);
                execute(pc, insn, 2);
            } else {
                execute(pc, half | ((long) fetch16(pc + 2) << 16), 4);
            }
        } catch (Trap t) {
            deliverTrap(t);
        }
    }

    private void execute(long at, long insn, int len) {
        long next = at + len;
        int opcode = (int)(insn & 0x7F);
        int rd = (int)((insn >>> 7) & 31);
        int funct3 = (int)((insn >>> 12) & 7);
        int rs1 = (int)((insn >>> 15) & 31);
        int rs2 = (int)((insn >>> 20) & 31);
        switch (opcode) {
            case 0x37 -> { setX(rd, (int)(insn & 0xFFFFF000L)); pc = next; }
            case 0x17 -> { setX(rd, at + (int)(insn & 0xFFFFF000L)); pc = next; }
            case 0x6F -> { // JAL
                long imm = ((insn >>> 31) << 20) | (((insn >>> 12)&0xFF)<<12) | (((insn>>>20)&1)<<11) | (((insn>>>21)&0x3FF)<<1);
                setX(rd, next); pc = at + sx(imm,21);
            }
            case 0x67 -> { // JALR
                if (funct3 != 0) throw illegal(insn);
                long target = (x[rs1] + sx((insn>>>20)&0xFFF,12)) & ~1L;
                setX(rd, next); pc = target;
            }
            case 0x63 -> { // branches
                long imm = ((insn >>> 31) << 12) | (((insn>>>7)&1)<<11) | (((insn>>>25)&0x3F)<<5) | (((insn>>>8)&0xF)<<1);
                long a = x[rs1]; long b = x[rs2];
                boolean take = switch (funct3) {
                    case 0 -> a == b;
                    case 1 -> a != b;
                    case 4 -> a < b;
                    case 5 -> a >= b;
                    case 6 -> Long.compareUnsigned(a,b) < 0;
                    case 7 -> Long.compareUnsigned(a,b) >= 0;
                    default -> throw illegal(insn);
                };
                pc = take ? at + sx(imm,13) : next;
            }
            case 0x03 -> { // loads
                long address = x[rs1] + sx((insn>>>20)&0xFFF,12);
                long value = switch (funct3) {
                    case 0 -> (byte) load(address, 1);
                    case 1 -> (short) load(address, 2);
                    case 2 -> (int) load(address, 4);
                    case 3 -> load(address, 8);
                    case 4 -> load(address, 1);
                    case 5 -> load(address, 2);
                    case 6 -> load(address, 4);
                    default -> throw illegal(insn);
                };
                setX(rd, value); pc = next;
            }
            case 0x23 -> { // stores
                if (funct3 > 3) throw illegal(insn);
                long imm = ((insn >>> 25) << 5) | ((insn >>> 7) & 0x1F);
                store(x[rs1] + sx(imm,12), x[rs2], 1 << funct3);
                pc = next;
            }
            case 0x13 -> { // OP-IMM
                long imm = sx((insn >>> 20) & 0xFFF, 12);
                long a = x[rs1];
                long result;
                switch (funct3) {
                    case 0 -> result = a + imm;
                    case 1 -> { if ((insn>>>26)!=0) throw illegal(insn); result = a << ((insn>>>20)&0x3F); }
                    case 2 -> result = (a < imm) ? 1 : 0;
                    case 3 -> result = (Long.compareUnsigned(a,imm) < 0) ? 1 : 0;
                    case 4 -> result = a ^ imm;
                    case 5 -> {
                        long f6 = insn >>> 26;
                        int sh = (int)((insn >>> 20) & 0x3F);
                        if (f6 == 0) result = a >>> sh;
                        else if (f6 == 0x10) result = a >> sh;
                        else throw illegal(insn);
                    }
                    case 6 -> result = a | imm;
                    case 7 -> result = a & imm;
                    default -> throw illegal(insn);
                }
                setX(rd, result); pc = next;
            }
            case 0x1B -> { // OP-IMM-32
                long imm = sx((insn >>> 20) & 0xFFF, 12);
                long funct7 = insn >>> 25;
                int shamt = (int)((insn >>> 20) & 0x1F);
                int result;
                switch (funct3) {
                    case 0 -> result = (int)(x[rs1] + imm);
                    case 1 -> { if (funct7 != 0) throw illegal(insn); result = (int)x[rs1] << shamt; }
                    case 5 -> {
                        if (funct7 == 0) result = (int)((x[rs1] & 0xFFFF_FFFFL) >>> shamt);
                        else if (funct7 == 0x20) result = (int)x[rs1] >> shamt;
                        else throw illegal(insn);
                    }
                    default -> throw illegal(insn);
                }
                setX(rd, result); pc = next;
            }
            case 0x33 -> { // OP
                long a = x[rs1]; long b = x[rs2]; long funct7 = insn >>> 25; long result;
                if (funct7 == 0x01) { // M
                    result = switch (funct3) {
                        case 0 -> a * b;
                        case 1 -> Math.multiplyHigh(a,b);
                        case 2 -> Math.multiplyHigh(a,b) + (b < 0 ? a : 0);
                        case 3 -> mulhu(a,b);
                        case 4 -> div(a,b);
                        case 5 -> (b == 0) ? -1L : Long.divideUnsigned(a,b);
                        case 6 -> rem(a,b);
                        case 7 -> (b == 0) ? a : Long.remainderUnsigned(a,b);
                        default -> throw illegal(insn);
                    };
                } else if (funct7 == 0) {
                    result = switch (funct3) {
                        case 0 -> a + b;
                        case 1 -> a << (b & 0x3F);
                        case 2 -> (a < b) ? 1 : 0;
                        case 3 -> (Long.compareUnsigned(a,b) < 0) ? 1 : 0;
                        case 4 -> a ^ b;
                        case 5 -> a >>> (b & 0x3F);
                        case 6 -> a | b;
                        case 7 -> a & b;
                        default -> throw illegal(insn);
                    };
                } else if (funct7 == 0x20) {
                    result = switch (funct3) {
                        case 0 -> a - b;
                        case 5 -> a >> (b & 0x3F);
                        default -> throw illegal(insn);
                    };
                } else throw illegal(insn);
                setX(rd, result); pc = next;
            }
            case 0x3B -> { // OP-32
                int a = (int) x[rs1]; int b = (int) x[rs2]; long funct7 = insn >>> 25; int result;
                if (funct7 == 0x01) {
                    result = switch (funct3) {
                        case 0 -> a * b;
                        case 4 -> (b == 0) ? -1 : (a == Integer.MIN_VALUE && b == -1) ? a : a / b;
                        case 5 -> (b == 0) ? -1 : (int)((a & 0xFFFF_FFFFL) / (b & 0xFFFF_FFFFL));
                        case 6 -> (b == 0) ? a : (a == Integer.MIN_VALUE && b == -1) ? 0 : a % b;
                        case 7 -> (b == 0) ? a : (int)((a & 0xFFFF_FFFFL) % (b & 0xFFFF_FFFFL));
                        default -> throw illegal(insn);
                    };
                } else if (funct7 == 0) {
                    result = switch (funct3) {
                        case 0 -> a + b;
                        case 1 -> a << (b & 0x1F);
                        case 5 -> (int)((a & 0xFFFF_FFFFL) >>> (b & 0x1F));
                        default -> throw illegal(insn);
                    };
                } else if (funct7 == 0x20) {
                    result = switch (funct3) {
                        case 0 -> a - b;
                        case 5 -> a >> (b & 0x1F);
                        default -> throw illegal(insn);
                    };
                } else throw illegal(insn);
                setX(rd, result); pc = next;
            }
            case 0x0F -> pc = next; // FENCE, FENCE.I
            case 0x2F -> { atomic(insn, funct3, rd, x[rs1], x[rs2]); pc = next; }
            case 0x73 -> system(insn, funct3, rd, rs1, next);
            default -> throw illegal(insn);
        }
    }

    private void atomic(long insn, int funct3, int rd, long address, long operand) {
        if (funct3 != 2 && funct3 != 3) throw illegal(insn);
        int size = 1 << funct3;
        int funct5 = (int) (insn >>> 27);
        boolean loadReserved = funct5 == 0b00010;
        if ((address & (size - 1)) != 0) {
            throw new Trap(loadReserved ? 4 : 6, address, currentInsnAddr);
        }
        long pa = translate(address, loadReserved ? LOAD : STORE);
        if (funct5 == 0b00011) { // SC
            boolean success = reservation == pa;
            reservation = -1;
            if (success) storePhysical(pa, address, operand, size);
            setX(rd, success ? 0 : 1);
            return;
        }
        long old = loadPhysical(pa, address, size);
        if (size == 4) {
            old = (int) old;
            operand = (int) operand;
        }
        if (loadReserved) {
            reservation = pa;
        } else {
            storePhysical(pa, address, switch (funct5) {
                case 0b00001 -> operand;
                case 0b00000 -> old + operand;
                case 0b00100 -> old ^ operand;
                case 0b01100 -> old & operand;
                case 0b01000 -> old | operand;
                case 0b10000 -> Math.min(old, operand);
                case 0b10100 -> Math.max(old, operand);
                case 0b11000 -> Long.compareUnsigned(old, operand) < 0 ? old : operand;
                case 0b11100 -> Long.compareUnsigned(old, operand) > 0 ? old : operand;
                default -> throw illegal(insn);
            }, size);
        }
        setX(rd, old);
    }

    private void system(long insn, int funct3, int rd, int rs1, long next) {
        if (funct3 == 4) throw illegal(insn);
        if (funct3 != 0) {
            int index = (int) (insn >>> 20);
            int kind = funct3 & 3;
            long operand = (funct3 & 4) != 0 ? rs1 : x[rs1];
            long old = readCsr(index, insn);
            if (kind == 1 || rs1 != 0) {
                writeCsr(index, kind == 1 ? operand : kind == 2 ? old | operand : old & ~operand, insn);
            }
            setX(rd, old);
            pc = next;
            return;
        }
        long status = csr[MSTATUS];
        if (insn == 0x00000073L) { // ECALL
            if (mode != 1) throw new Trap(8 + mode, 0, currentInsnAddr);
            handleSbi();
            pc = next;
        } else if (insn == 0x00100073L) { // EBREAK
            throw new Trap(3, currentInsnAddr, currentInsnAddr);
        } else if (insn == 0x10500073L) { // WFI
            if (mode == 0) throw illegal(insn);
            waitForInterrupt();
            pc = next;
        } else if (insn == 0x30200073L) { // MRET
            if (mode != 3) throw illegal(insn);
            mode = (int) ((status >>> 11) & 3);
            csr[MSTATUS] = (status & ~(STATUS_MPP | STATUS_MIE)) | STATUS_MPIE
                    | ((status & STATUS_MPIE) != 0 ? STATUS_MIE : 0);
            pc = csr[MEPC];
        } else if (insn == 0x10200073L) { // SRET
            if (mode < 1) throw illegal(insn);
            mode = (status & STATUS_SPP) != 0 ? 1 : 0;
            csr[MSTATUS] = (status & ~(STATUS_SPP | STATUS_SIE)) | STATUS_SPIE
                    | ((status & STATUS_SPIE) != 0 ? STATUS_SIE : 0);
            pc = csr[SEPC];
        } else if ((insn >>> 25) == 0b0001001 && rd == 0) { // SFENCE.VMA
            if (mode < 1) throw illegal(insn);
            flushTlb();
            pc = next;
        } else {
            throw illegal(insn);
        }
    }

    // ---- SBI firmware ----

    private static final long SBI_NOT_SUPPORTED = -2;
    private static final long SBI_INVALID_PARAM = -3;
    private static final int SBI_BASE = 0x10;
    private static final int SBI_TIME = 0x54494D45;
    private static final int SBI_IPI = 0x735049;
    private static final int SBI_RFENCE = 0x52464E43;
    private static final int SBI_SRST = 0x53525354;

    private void handleSbi() {
        int extension = (int) x[17];
        int function = (int) x[16];
        long a0 = x[10];
        long a1 = x[11];
        if (extension >= 0 && extension <= 8) { // legacy calls return one value in a0
            x[10] = switch (extension) {
                case 0 -> { setTimer(a0); yield 0; }
                case 1 -> { out.write((int) a0 & 0xFF); out.flush(); yield 0; }
                case 2 -> -1; // console getchar: no input
                case 3 -> { csr[MIP] &= ~SSIP; yield 0; }
                case 4 -> { csr[MIP] |= SSIP; yield 0; }
                case 8 -> { halted = true; exitCode = 0; yield 0; }
                default -> { flushTlb(); yield 0; } // remote fences
            };
            return;
        }
        long error = 0;
        long value = 0;
        switch (extension) {
            case SBI_BASE -> {
                switch (function) {
                    case 0 -> value = 1L << 24; // SBI 1.0
                    case 1, 2, 4, 5, 6 -> value = 0; // implementation and machine ids
                    case 3 -> value = switch ((int) a0) {
                        case 0, 1, 2, 3, 4, 5, 6, 7, 8,
                                SBI_BASE, SBI_TIME, SBI_IPI, SBI_RFENCE, SBI_SRST -> 1;
                        default -> 0;
                    };
                    default -> error = SBI_NOT_SUPPORTED;
                }
            }
            case SBI_TIME -> {
                if (function == 0) setTimer(a0); else error = SBI_NOT_SUPPORTED;
            }
            case SBI_IPI -> { // a0 = hart mask, a1 = first hart or -1 for all harts
                if (function != 0) error = SBI_NOT_SUPPORTED;
                else if (a1 == -1 || (a1 == 0 && (a0 & 1) != 0)) csr[MIP] |= SSIP;
            }
            case SBI_RFENCE -> {
                if (function >= 0 && function <= 2) flushTlb(); else error = SBI_NOT_SUPPORTED;
            }
            case SBI_SRST -> { // a0 = shutdown or reboot, a1 = reason
                if (function != 0) {
                    error = SBI_NOT_SUPPORTED;
                } else if (a0 < 0 || a0 > 2) {
                    error = SBI_INVALID_PARAM;
                } else {
                    halted = true;
                    exitCode = a1 == 0 ? 0 : 1;
                }
            }
            default -> error = SBI_NOT_SUPPORTED;
        }
        x[10] = error;
        x[11] = value;
    }

    private void setTimer(long deadline) {
        stimecmp = deadline;
        updateTimers();
    }

    private void setX(int rd, long value) {
        if (rd != 0) x[rd] = value;
    }

    private static long sx(long value, int bits) {
        int shift = 64 - bits;
        return (value << shift) >> shift;
    }
    private static long div(long a, long b) {
        if (b == 0) return -1;
        if (a == Long.MIN_VALUE && b == -1) return Long.MIN_VALUE;
        return a / b;
    }
    private static long rem(long a, long b) {
        if (b == 0) return a;
        if (a == Long.MIN_VALUE && b == -1) return 0;
        return a % b;
    }
    private static long mulhu(long a, long b) {
        long hi = Math.multiplyHigh(a, b);
        if (a < 0) hi += b;
        if (b < 0) hi += a;
        return hi;
    }

    public static class Trap extends RuntimeException {
        public final long cause;
        public final long tval;
        public final long epc;
        public Trap(long cause, long tval, long epc) {
            super("trap", null, false, false); // control flow, needs no stack trace
            this.cause = cause;
            this.tval = tval;
            this.epc = epc;
        }
    }
}

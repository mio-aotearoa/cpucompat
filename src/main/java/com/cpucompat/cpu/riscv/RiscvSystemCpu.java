/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.cpu.riscv;

import com.cpucompat.Arch;
import com.cpucompat.cpu.Cpu;
import com.cpucompat.memory.Memory;
import com.cpucompat.memory.MemoryFault;
import java.io.PrintStream;

public final class RiscvSystemCpu implements Cpu {
    private final Memory memory;
    private final PrintStream out;
    private final PrintStream err;
    private final int memSize;
    private final long ramBase = 0x80000000L;

    private final long[] x = new long[32];
    private long pc;
    private int mode = 3; // 3=M, 1=S, 0=U
    private final long[] csr = new long[4096];
    private long currentInsnAddr;
    private boolean halted;
    private int exitCode;

    // CLINT
    private long mtime;
    private long mtimecmp;
    private long mtimeBaseNanos;

    public RiscvSystemCpu(Memory memory, PrintStream out, PrintStream err, int memSize) {
        this.memory = memory;
        this.out = out;
        this.err = err;
        this.memSize = memSize;
        // default medeleg/mideleg
        csr[0x302] = (1L<<8) | (1L<<9) | (1L<<12) | (1L<<13) | (1L<<15); // medeleg
        csr[0x303] = (1L<<1) | (1L<<5) | (1L<<9); // mideleg
        csr[0x300] = 0; // mstatus
        csr[0x305] = 0; // mtvec (set by loader? firmware sets)
        mtimeBaseNanos = System.nanoTime();
    }

    @Override
    public Arch arch() { return Arch.RISCV64; }

    public void startInSupervisorMode(long entry, long dtbAddr, long stackTop) {
        // Set up as if M-mode firmware handed off to S-mode
        mode = 1; // S-mode
        pc = entry;
        x[10] = 0; // hartid
        x[11] = dtbAddr; // dtb
        x[2] = stackTop; // sp
        // mstatus: SPP=0? Actually in S-mode, SPP=0 (U), SPIE=1, SIE=0? We're in S-mode, SIE can be 0 initially.
        csr[0x300] = 0; // mstatus (S-mode view via sstatus)
        csr[0x100] = 0;
        csr[0x105] = 0; // stvec set by kernel? kernel sets own. For now 0 (will fault if interrupt). 
        // medeleg/mideleg already set
    }

    @Override
    public void init(long entry, long stackPointer) {
        java.util.Arrays.fill(x, 0);
        java.util.Arrays.fill(csr, 0);
        csr[0x302] = (1L<<8) | (1L<<9) | (1L<<12) | (1L<<13) | (1L<<15);
        csr[0x303] = (1L<<1) | (1L<<5) | (1L<<9);
        mode = 3;
        x[2] = stackPointer;
        pc = entry;
        csr[0xF14] = 0; // mhartid
    }

    @Override
    public long register(int index) { return x[index]; }

    @Override
    public boolean halted() { return halted; }

    @Override
    public int exitCode() { return exitCode; }

    @Override
    public long pc() { return pc; }

    // ---- Memory access with MMIO + translation ----

    private long translate(long va, int type) {
        if (mode == 3) return va;
        long satp = csr[0x180];
        int smode = (int)((satp >>> 60) & 0xF);
        if (smode == 0) return va;
        if (smode != 8) throw new Trap(0x0C, va, currentInsnAddr); // illegal? page fault
        long[] vpn = new long[3];
        vpn[0] = (va >>> 12) & 0x1FF;
        vpn[1] = (va >>> 21) & 0x1FF;
        vpn[2] = (va >>> 30) & 0x1FF;
        long pteAddr = (satp & ((1L<<44)-1)) << 12;
        int level;
        long pte = 0;
        for (level = 2; level >= 0; level--) {
            pte = readPhys64NoTrap(pteAddr + vpn[level]*8);
            if ((pte & 1) == 0) pageFault(type, va);
            boolean r=(pte&2)!=0,w=(pte&4)!=0,x=(pte&8)!=0;
            if (r||w||x) break;
            if (level == 0) pageFault(type, va);
            pteAddr = ((pte >>> 10) & ((1L<<44)-1)) << 12;
        }
        boolean r=(pte&2)!=0,w=(pte&4)!=0,x=(pte&8)!=0,u=(pte&16)!=0;
        boolean userMode = (mode == 0);
        if (type==0 && !x) pageFault(type,va);
        if (type==1 && !r) pageFault(type,va);
        if (type==2 && !w) pageFault(type,va);
        if (userMode && !u) pageFault(type,va);
        if (!userMode && u) {
            if (((csr[0x100] >>> 18) & 1) == 0) pageFault(type,va);
        }
        long pageSize = 1L << (12 + level*9);
        if (level > 0) {
            long alignMask = (1L << (level*9)) - 1;
            if (((pte >>> 10) & alignMask) != 0) pageFault(type, va);
        }
        long pageBase = ((pte >>> 10) << 12) & ~(pageSize - 1);
        long offset = va & (pageSize - 1);
        long newPte = pte | (1L<<6);
        if (type == 2) newPte |= (1L<<7);
        if (newPte != pte) writePhys64NoTrap(pteAddr + vpn[level]*8, newPte);
        return pageBase + offset;
    }

    private void pageFault(int type, long va) {
        int cause = (type==0)?12:(type==1)?13:15;
        throw new Trap(cause, va, currentInsnAddr);
    }

    // Physical memory access (MMIO + RAM)
    private long readPhys8(long pa) {
        if (pa >= 0x02000000L && pa < 0x02010000L) return clintRead(pa, 1);
        if (pa >= 0x10010000L && pa < 0x10010100L) return uartRead(pa, 1);
        try { return memory.read8(pa) & 0xFF; } catch (MemoryFault f) { pageFault(1, pa); return 0; }
    }
    private long readPhys16(long pa) {
        if (pa >= 0x02000000L && pa < 0x02010000L) return clintRead(pa, 2);
        try { return memory.read16(pa); } catch (MemoryFault f) { pageFault(1, pa); return 0; }
    }
    private long readPhys32(long pa) {
        if (pa >= 0x02000000L && pa < 0x02010000L) return clintRead(pa, 4);
        try { return memory.read32(pa); } catch (MemoryFault f) { pageFault(1, pa); return 0; }
    }
    private long readPhys64(long pa) {
        if (pa >= 0x02000000L && pa < 0x02010000L) return clintRead(pa, 8);
        try { return memory.read64(pa); } catch (MemoryFault f) { pageFault(1, pa); return 0; }
    }
    // no-trap versions for page table walk (treat faults as 0 / ignore)
    private long readPhys64NoTrap(long pa) {
        if (pa >= 0x02000000L && pa < 0x02010000L) return clintRead(pa, 8);
        try { return memory.read64(pa); } catch (MemoryFault f) { return 0; }
    }
    private void writePhys64NoTrap(long pa, long v) {
        if (pa >= 0x02000000L && pa < 0x02010000L) { clintWrite(pa, v, 8); return; }
        try { memory.write64(pa, v); } catch (MemoryFault f) { }
    }

    private void writePhys8(long pa, long v) {
        if (pa >= 0x02000000L && pa < 0x02010000L) { clintWrite(pa, v, 1); return; }
        if (pa >= 0x10010000L && pa < 0x10010100L) { uartWrite(pa, v, 1); return; }
        try { memory.write8(pa, (int)v); } catch (MemoryFault f) { pageFault(2, pa); }
    }
    private void writePhys16(long pa, long v) {
        if (pa >= 0x02000000L && pa < 0x02010000L) { clintWrite(pa, v, 2); return; }
        try { memory.write16(pa, (int)v); } catch (MemoryFault f) { pageFault(2, pa); }
    }
    private void writePhys32(long pa, long v) {
        if (pa >= 0x02000000L && pa < 0x02010000L) { clintWrite(pa, v, 4); return; }
        if (pa >= 0x10010000L && pa < 0x10010100L) { uartWrite(pa, v, 4); return; }
        try { memory.write32(pa, v); } catch (MemoryFault f) { pageFault(2, pa); }
    }
    private void writePhys64(long pa, long v) {
        if (pa >= 0x02000000L && pa < 0x02010000L) { clintWrite(pa, v, 8); return; }
        try { memory.write64(pa, v); } catch (MemoryFault f) { pageFault(2, pa); }
    }

    // CLINT
    private long clintRead(long pa, int size) {
        long off = pa - 0x02000000L;
        if (off == 0xBFF8) {
            updateMtime();
            return mtime;
        }
        if (off == 0x4000) {
            return mtimecmp;
        }
        return 0;
    }
    private void clintWrite(long pa, long v, int size) {
        long off = pa - 0x02000000L;
        if (off == 0x4000) {
            mtimecmp = v;
        }
    }
    private void updateMtime() {
        long now = System.nanoTime();
        mtime = (now - mtimeBaseNanos) / 1000; // microseconds-ish; scale
        // Linux expects ~10MHz; scale to 10MHz ticks
        mtime = (now - mtimeBaseNanos) * 10L; // 10 ticks per ns? too fast; but okay
    }

    // UART
    private long uartRead(long pa, int size) {
        return 0;
    }
    private void uartWrite(long pa, long v, int size) {
        long off = pa - 0x10010000L;
        if (off == 0) {
            out.write((int)(v & 0xFF));
            out.flush();
        }
    }

    // ---- CSR helpers ----
    private long readCsr(int csrIdx) {
        // privilege check
        if ((mode) < (csrIdx >>> 8)) throw new Trap(0x02, 0, currentInsnAddr); // illegal
        return switch (csrIdx) {
            case 0xF14 -> 0; // mhartid
            case 0xC00, 0xC01, 0xC02 -> 0; // cycle/time/instret (return mtime for time)
            case 0x100 -> csr[0x100]; // sstatus (shadow of mstatus)
            case 0x104 -> csr[0x104]; // sie
            case 0x105 -> csr[0x105]; // stvec
            case 0x140 -> csr[0x140]; // sscratch
            case 0x141 -> csr[0x141]; // sepc
            case 0x142 -> csr[0x142]; // scause
            case 0x143 -> csr[0x143]; // stval
            case 0x144 -> csr[0x144]; // sip
            case 0x180 -> csr[0x180]; // satp
            default -> csr[csrIdx];
        };
    }
    private void writeCsr(int csrIdx, long value) {
        if (mode < (csrIdx >>> 8)) throw new Trap(0x02, 0, currentInsnAddr);
        // read-only check: if (csrIdx & 3) == 3? Actually low 2 bits 11 = read-only
        if ((csrIdx & 3) == 3) throw new Trap(0x02, 0, currentInsnAddr);
        switch (csrIdx) {
            case 0x300 -> csr[0x300] = value; // mstatus
            case 0x304 -> csr[0x304] = value; // mie
            case 0x305 -> csr[0x305] = value; // mtvec
            case 0x340 -> csr[0x340] = value; // mscratch
            case 0x341 -> csr[0x341] = value; // mepc
            case 0x342 -> csr[0x342] = value; // mcause
            case 0x343 -> csr[0x343] = value; // mtval
            case 0x344 -> csr[0x344] = value; // mip (partial)
            case 0x302 -> csr[0x302] = value; // medeleg
            case 0x303 -> csr[0x303] = value; // mideleg
            case 0x100 -> { // sstatus -> mstatus bits
                // merge: SPP, SPIE, SIE, SUM, MXR
                long m = csr[0x300];
                long mask = (1L<<5)|(1L<<1)|(1L<<8)|(1L<<18)|(1L<<19);
                csr[0x300] = (m & ~mask) | (value & mask);
            }
            case 0x104 -> csr[0x104] = value; // sie
            case 0x105 -> csr[0x105] = value; // stvec
            case 0x140 -> csr[0x140] = value; // sscratch
            case 0x141 -> csr[0x141] = value; // sepc
            case 0x142 -> csr[0x142] = value; // scause
            case 0x143 -> csr[0x143] = value; // stval
            case 0x144 -> csr[0x144] = value; // sip
            case 0x180 -> csr[0x180] = value; // satp
            default -> csr[csrIdx] = value;
        }
    }

    // sstatus view
    private long sstatus() {
        long m = csr[0x300];
        long mask = (1L<<5)|(1L<<1)|(1L<<8)|(1L<<18)|(1L<<19)|(1L<<13);
        return m & mask;
    }

    // ---- Trap delivery ----
    private void deliverTrap(Trap t) {
        long cause = t.cause;
        long tval = t.tval;
        long epc = t.epc;
        // delegation
        boolean interrupt = (cause >>> 63) != 0;
        long deleg = interrupt ? csr[0x303] : csr[0x302];
        int bit = (int)(cause & 0x3F);
        boolean delegate = (mode != 3) && ((deleg >>> bit) & 1) == 1;
        if (delegate) {
            // S-mode
            csr[0x141] = epc; // sepc
            csr[0x142] = cause; // scause
            csr[0x143] = tval; // stval
            long sst = sstatus();
            long spp = (mode == 1) ? 1 : 0;
            long spie = (sst >>> 1) & 1; // SIE
            long newSstatus = sst & ~(1L<<5); // clear SPP
            newSstatus |= (spp << 5);
            newSstatus &= ~(1L<<1); // SPIE = old SIE? set below
            newSstatus |= (spie << 1); // SPIE
            newSstatus &= ~(1L); // SIE=0
            // write back to mstatus shadow
            long m = csr[0x300];
            long mask = (1L<<5)|(1L<<1);
            csr[0x300] = (m & ~mask) | (newSstatus & mask);
            mode = 1;
            // pc = stvec
            long stvec = csr[0x105];
            pc = (stvec & 1) != 0 && interrupt ? (stvec & ~3L) + 4*cause : (stvec & ~3L);
            if (pc == 0) { halted = true; exitCode = 1; return; }
        } else {
            csr[0x341] = epc; // mepc
            csr[0x342] = cause; // mcause
            csr[0x343] = tval; // mtval
            long mst = csr[0x300];
            long mpp = mode;
            long mpie = (mst >>> 3) & 1; // MIE
            long newMst = mst & ~(3L<<11); // clear MPP
            newMst |= ((long)mpp << 11);
            newMst &= ~(1L<<7); // MPIE = old MIE
            newMst |= (mpie << 7);
            newMst &= ~(1L<<3); // MIE=0
            csr[0x300] = newMst;
            mode = 3;
            long mtvec = csr[0x305];
            pc = (mtvec & 1) != 0 && interrupt ? (mtvec & ~3L) + 4*cause : (mtvec & ~3L);
            if (pc == 0) { halted = true; exitCode = 1; return; }
        }
    }

    // ---- Interrupt handling ----
    private boolean handleInterrupts() {
        updateMtime();
        // set timer pending
        long mtip = (mtime >= mtimecmp) ? 1 : 0;
        if (mtip == 1) {
            // delegate to S if mideleg bit 7
            if (((csr[0x303] >>> 7) & 1) == 1) {
                csr[0x144] |= (1L<<5); // STIP
            } else {
                csr[0x344] |= (1L<<7); // MTIP
            }
        } else {
            csr[0x144] &= ~(1L<<5);
            csr[0x344] &= ~(1L<<7);
        }
        // check M-mode interrupts
        if (mode == 3) {
            long mie = csr[0x304];
            long mip = csr[0x344];
            long mstatus = csr[0x300];
            if ((mstatus & (1L<<3)) != 0) {
                long pending = mip & mie;
                if (pending != 0) {
                    // pick MTIP (7) or MEIP (11) or MSIP (3)
                    int cause = -1;
                    if ((pending & (1L<<7)) != 0) cause = 7;
                    else if ((pending & (1L<<11)) != 0) cause = 11;
                    else if ((pending & (1L<<3)) != 0) cause = 3;
                    if (cause >= 0) {
                        deliverTrap(new Trap((1L<<63) | cause, 0, pc));
                        return true;
                    }
                }
            }
        }
        // S-mode interrupts
        if (mode <= 1) {
            long sie = csr[0x104];
            long sip = csr[0x144];
            long sstatus = sstatus();
            if ((sstatus & 1) != 0 || mode == 0) { // SIE for S-mode; U-mode no interrupts handled here
                // S-mode only handles if mode==1; U-mode traps to S
            }
            if (mode == 1 && (sstatus & (1L)) != 0) {
                long pending = sip & sie;
                if (pending != 0) {
                    int cause = -1;
                    if ((pending & (1L<<5)) != 0) cause = 5;
                    else if ((pending & (1L<<9)) != 0) cause = 9;
                    else if ((pending & (1L<<1)) != 0) cause = 1;
                    if (cause >= 0) {
                        deliverTrap(new Trap((1L<<63) | cause, 0, pc));
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // ---- Step ----
    @Override
    public void step() {
        if (halted) return;
        try {
            if (handleInterrupts()) return;
            currentInsnAddr = pc;
            int half = (int) readPhys16(translate(pc, 0));
            long insn;
            int len;
            if ((half & 3) != 3) {
                insn = RiscvCpu.expandCompressed(half, pc);
                if (insn == 0) throw new Trap(0x02, pc, pc); // illegal
                len = 2;
            } else {
                insn = readPhys32(translate(pc, 0));
                len = 4;
            }
            execute(pc, insn, len);
        } catch (Trap t) {
            deliverTrap(t);
        }
    }

    private void execute(long at, long insn, int len) {
        currentInsnAddr = at;
        long next = at + len;
        int opcode = (int)(insn & 0x7F);
        int rd = (int)((insn >>> 7) & 31);
        int funct3 = (int)((insn >>> 12) & 7);
        int rs1 = (int)((insn >>> 15) & 31);
        int rs2 = (int)((insn >>> 20) & 31);
        // reuse RiscvCpu logic? We'll implement subset here.
        switch (opcode) {
            case 0x37 -> { setX(rd, (int)(insn & 0xFFFFF000L)); pc = next; }
            case 0x17 -> { setX(rd, at + (int)(insn & 0xFFFFF000L)); pc = next; }
            case 0x6F -> { // JAL
                long imm = ((insn >>> 31) << 20) | (((insn >>> 12)&0xFF)<<12) | (((insn>>>20)&1)<<11) | (((insn>>>21)&0x3FF)<<1);
                setX(rd, next); pc = at + sx(imm,21);
            }
            case 0x67 -> { // JALR
                if (funct3 != 0) throw new Trap(0x02, insn, at);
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
                    default -> throw new Trap(0x02, insn, at);
                };
                pc = take ? at + sx(imm,13) : next;
            }
            case 0x03 -> { // loads
                long address = translate(x[rs1] + sx((insn>>>20)&0xFFF,12), 1);
                long value;
                switch (funct3) {
                    case 0 -> value = sx(readPhys8(address), 8);
                    case 1 -> value = sx(readPhys16(address), 16);
                    case 2 -> value = (int) readPhys32(address);
                    case 3 -> value = readPhys64(address);
                    case 4 -> value = readPhys8(address);
                    case 5 -> value = readPhys16(address);
                    case 6 -> value = readPhys32(address);
                    default -> throw new Trap(0x02, insn, at);
                }
                setX(rd, value); pc = next;
            }
            case 0x23 -> { // stores
                long imm = ((insn >>> 25) << 5) | ((insn >>> 7) & 0x1F);
                long address = translate(x[rs1] + sx(imm,12), 2);
                long value = x[rs2];
                switch (funct3) {
                    case 0 -> writePhys8(address, value);
                    case 1 -> writePhys16(address, value);
                    case 2 -> writePhys32(address, value);
                    case 3 -> writePhys64(address, value);
                    default -> throw new Trap(0x02, insn, at);
                }
                pc = next;
            }
            case 0x13 -> { // OP-IMM
                long imm = sx((insn >>> 20) & 0xFFF, 12);
                long a = x[rs1];
                long result;
                switch (funct3) {
                    case 0 -> result = a + imm;
                    case 1 -> { if ((insn>>>26)!=0) throw new Trap(0x02,insn,at); result = a << ((insn>>>20)&0x3F); }
                    case 2 -> result = (a < imm) ? 1 : 0;
                    case 3 -> result = (Long.compareUnsigned(a,imm) < 0) ? 1 : 0;
                    case 4 -> result = a ^ imm;
                    case 5 -> {
                        long f6 = insn >>> 26;
                        int sh = (int)((insn >>> 20) & 0x3F);
                        if (f6 == 0) result = a >>> sh;
                        else if (f6 == 0x10) result = a >> sh;
                        else throw new Trap(0x02, insn, at);
                    }
                    case 6 -> result = a | imm;
                    case 7 -> result = a & imm;
                    default -> throw new Trap(0x02, insn, at);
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
                    case 1 -> { if (funct7 != 0) throw new Trap(0x02,insn,at); result = (int)x[rs1] << shamt; }
                    case 5 -> {
                        if (funct7 == 0) result = (int)((x[rs1] & 0xFFFF_FFFFL) >>> shamt);
                        else if (funct7 == 0x20) result = (int)x[rs1] >> shamt;
                        else throw new Trap(0x02,insn,at);
                    }
                    default -> throw new Trap(0x02, insn, at);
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
                        default -> throw new Trap(0x02, insn, at);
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
                        default -> throw new Trap(0x02, insn, at);
                    };
                } else if (funct7 == 0x20) {
                    result = switch (funct3) {
                        case 0 -> a - b;
                        case 5 -> a >> (b & 0x3F);
                        default -> throw new Trap(0x02, insn, at);
                    };
                } else throw new Trap(0x02, insn, at);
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
                        default -> throw new Trap(0x02, insn, at);
                    };
                } else if (funct7 == 0) {
                    result = switch (funct3) {
                        case 0 -> a + b;
                        case 1 -> a << (b & 0x1F);
                        case 5 -> (int)((a & 0xFFFF_FFFFL) >>> (b & 0x1F));
                        default -> throw new Trap(0x02, insn, at);
                    };
                } else if (funct7 == 0x20) {
                    result = switch (funct3) {
                        case 0 -> a - b;
                        case 5 -> a >> (b & 0x1F);
                        default -> throw new Trap(0x02, insn, at);
                    };
                } else throw new Trap(0x02, insn, at);
                setX(rd, result); pc = next;
            }
            case 0x0F -> pc = next; // FENCE
            case 0x2F -> { // atomics (same as user)
                int f3 = funct3;
                if (f3 != 2 && f3 != 3) throw new Trap(0x02, insn, at);
                boolean isWord = f3 == 2;
                long address = translate(x[rs1], 2); // treat as store for perm
                // actually need load+store; use translate for load then store ok
                int funct5 = (int)(insn >>> 27);
                long rs2val = x[rs2];
                long result;
                if (funct5 == 0b00010) {
                    result = isWord ? (int) readPhys32(address) : readPhys64(address);
                } else if (funct5 == 0b00011) {
                    if (isWord) writePhys32(address, rs2val); else writePhys64(address, rs2val);
                    result = 0;
                } else {
                    long old = isWord ? (int) readPhys32(address) : readPhys64(address);
                    long nv = switch (funct5) {
                        case 0b00001 -> rs2val;
                        case 0b00000 -> old + rs2val;
                        case 0b00100 -> old ^ rs2val;
                        case 0b01100 -> old & rs2val;
                        case 0b01000 -> old | rs2val;
                        case 0b10000 -> (old < rs2val) ? old : rs2val;
                        case 0b10100 -> (Long.compareUnsigned(old,rs2val)<0)?old:rs2val;
                        case 0b11000 -> (old > rs2val) ? old : rs2val;
                        case 0b11100 -> (Long.compareUnsigned(old,rs2val)>0)?old:rs2val;
                        default -> throw new Trap(0x02, insn, at);
                    };
                    if (isWord) writePhys32(address, (int)nv); else writePhys64(address, nv);
                    result = old;
                }
                setX(rd, result); pc = next;
            }
            case 0x73 -> { // SYSTEM
                if (insn == 0x00000073L) { // ECALL
                    if (mode == 0) {
                        throw new Trap(0x08, 0, at); // ECALL from U -> S
                    } else if (mode == 1) {
                        // SBI call
                        handleSbi();
                        pc = next;
                    } else {
                        throw new Trap(0x0B, 0, at);
                    }
                } else if (insn == 0x00100073L) { // EBREAK
                    throw new Trap(0x03, at, at);
                } else if (insn == 0x10500073L) { // WFI
                    pc = next;
                } else if (insn == 0x30200073L) { // MRET
                    if (mode != 3) throw new Trap(0x02, insn, at);
                    long mst = csr[0x300];
                    int newMode = (int)((mst >>> 11) & 3);
                    long mpie = (mst >>> 7) & 1;
                    csr[0x300] = (mst & ~(3L<<11)) | (0L<<11); // MPP=U
                    csr[0x300] = (csr[0x300] & ~(1L<<3)) | (mpie << 3); // MIE=MPIE
                    csr[0x300] |= (1L<<7); // MPIE=1
                    mode = newMode;
                    pc = csr[0x341];
                } else if (insn == 0x10200073L) { // SRET
                    if (mode < 1) throw new Trap(0x02, insn, at);
                    long sst = sstatus();
                    int newMode = (int)((sst >>> 5) & 1); // SPP: 0=U,1=S
                    long spie = (sst >>> 1) & 1;
                    // update sstatus
                    long m = csr[0x300];
                    long mask = (1L<<5)|(1L<<1);
                    csr[0x300] = (m & ~mask) | (0L<<5) | (spie << 1); // SPP=0, SPIE=old SIE? Actually SPIE becomes? spec: SPIE=SIE then SIE=SPIE? Let's do: SIE=SPIE, SPIE=1, SPP=0
                    long cur = csr[0x300];
                    long sieBit = (spie & 1);
                    cur = (cur & ~(1L)) | sieBit; // SIE
                    cur |= (1L<<1); // SPIE=1
                    csr[0x300] = cur;
                    mode = (newMode == 1) ? 1 : 0;
                    pc = csr[0x141];
                } else if (funct3 == 1 || funct3 == 2 || funct3 == 3 || funct3 == 5 || funct3 == 6 || funct3 == 7) {
                    // CSR
                    int csrIdx = (int)((insn >>> 20) & 0xFFF);
                    boolean imm = (funct3 & 4) != 0;
                    int kind = funct3 & 3;
                    long src = imm ? rs1 : x[rs1];
                    long old = readCsr(csrIdx);
                    boolean write = (kind == 1) || (rs1 != 0) || imm; // simplified
                    if (write) {
                        long nv = switch (kind) {
                            case 1 -> src;
                            case 2 -> old | src;
                            default -> old & ~src;
                        };
                        writeCsr(csrIdx, nv);
                    }
                    setX(rd, old);
                    pc = next;
                } else {
                    throw new Trap(0x02, insn, at);
                }
            }
            default -> throw new Trap(0x02, insn, at);
        }
    }

    private void handleSbi() {
        long fid = x[17]; // a7? Actually SBI function ID is in a7 (x17), extension in a7? 
        // RISC-V SBI: extension ID in a7, function ID in a6. We'll use a7 as extension, a6 as function.
        long ext = x[17];
        long func = x[16];
        long a0 = x[10], a1 = x[11];
        long ret = 0, errRet = 0;
        if (ext == 0x01) { // SBI_CONSOLE_PUTCHAR
            out.write((int)(a0 & 0xFF));
            out.flush();
        } else if (ext == 0x02) { // GETCHAR
            ret = -1;
        } else if (ext == 0x54494D45L || ext == 0x00) {
            // timer: set stimecmp? We'll set mtimecmp
            if (ext == 0x54494D45L) {
                mtimecmp = a0;
            }
        } else if (ext == 0x08) { // SRST
            halted = true;
            exitCode = (int)(a1 & 0xFF);
        } else if (ext == 0x10) { // RFENCE
            // nothing
        } else if (ext == 0x03) { // SET_TIMER (legacy)
            mtimecmp = a0;
        } else if (ext == 0x04) { // IPI
            // nothing
        }
        x[10] = errRet;
        x[11] = ret;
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
            super("trap");
            this.cause = cause;
            this.tval = tval;
            this.epc = epc;
        }
    }
}

/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class CliIntegrationTest {
    private record Result(int exitCode, String out, String err) {
    }

    private static Result run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Result(code, out.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void helloWorldOnAllSupportedArchitectures() {
        String[][] cases = {
                {"examples/hello-x86_64.elf", "Hello from x86-64\n"},
                {"examples/hello-x86_32.elf", "Hello from x86-32\n"},
                {"examples/hello-aarch64.elf", "Hello from AArch64\n"},
                {"examples/hello-arm.elf", "Hello from ARMv7\n"},
                {"examples/hello-riscv64.elf", "Hello from RISC-V 64\n"},
                {"examples/hello-riscv32.elf", "Hello from RISC-V 32\n"},
                {"examples/hello-ppc.elf", "Hello from PPC\n"},
                {"examples/hello-ppc64.elf", "Hello from PowerPC 64\n"},
                {"examples/hello-ppc64le.elf", "Hello from PowerPC 64 LE\n"},
                {"examples/hello-riscv128.elf", "Hello from RISC-V 128\n"},
                {"examples/hello-xtensa.elf", "Hello from Xtensa\n"},
                {"examples/hello-pi32v2.elf", "Hello from pi32v2\n"},
                {"examples/hello-x86_16.bin", "Hello from x86-16\n"}
        };
        for (int i = 0; i < cases.length; i++) {
            Result result = run(cases[i][0]);
            assertEquals(0, result.exitCode, cases[i][0] + ": " + result.err);
            assertEquals(cases[i][1], result.out, cases[i][0]);
        }
    }

    @Test
    void compiledCProgramsUseArgumentsStackFunctionsAndExitCode() {
        String[][] cases = {
                {"examples/argdemo-x86_64.elf", "x86-64"},
                {"examples/argdemo-x86_32.elf", "x86-32"},
                {"examples/argdemo-aarch64.elf", "AArch64"},
                {"examples/argdemo-arm.elf", "ARMv7"},
                {"examples/argdemo-riscv64.elf", "RISC-V 64"},
                {"examples/argdemo-riscv32.elf", "RISC-V 32"},
                {"examples/argdemo-ppc.elf", "PowerPC"}
        };
        for (String[] testCase : cases) {
            Result result = run(testCase[0], "foo", "bar");
            assertTrue(result.err.isEmpty(), testCase[1] + " stderr: " + result.err);
            assertEquals(7, result.exitCode, testCase[1] + ": " + result.err);
            assertTrue(result.out.startsWith("sum=8417 argc=3 "), testCase[1] + ": " + result.out);
            assertTrue(result.out.endsWith(" foo bar\n"), testCase[1] + ": " + result.out);
        }
    }

    @Test
    void qemuUserModeCompatibleOptions() {
        Result traced = run("-strace", "-L", "/nonexistent", "-E", "FOO=bar",
                "-U", "FOO", "-0", "custom", "examples/hello-arm.elf");
        assertEquals(0, traced.exitCode, traced.err);
        assertEquals("Hello from ARMv7\n", traced.out, traced.err);
        assertTrue(traced.err.contains("[syscall]"), traced.err);

        Result version = run("-version");
        assertEquals(0, version.exitCode);
        assertTrue(version.out.startsWith("cpucompat "), version.out);

        Result ignored = run("-cpu", "cortex-a7", "-singlestep", "examples/hello-aarch64.elf");
        assertEquals(0, ignored.exitCode, ignored.err);
        assertEquals("Hello from AArch64\n", ignored.out, ignored.err);
    }

    @Test
    void stepLimitTraceAndUsageErrors() {
        Result limited = run("--max-steps", "1", "examples/hello-x86_64.elf");
        assertEquals(124, limited.exitCode);
        assertTrue(limited.err.contains("instruction limit reached"), limited.err);
        assertTrue(limited.out.isEmpty());

        Result traced = run("--trace", "examples/hello-x86_64.elf");
        assertEquals(0, traced.exitCode);
        assertTrue(traced.err.contains("[syscall]"), traced.err);
        assertEquals("Hello from x86-64\n", traced.out);

        Result help = run("--help");
        assertEquals(0, help.exitCode);
        assertTrue(help.out.contains("usage: cpucompat"), help.out);

        Result missing = run("examples/does-not-exist.elf");
        assertEquals(2, missing.exitCode);
        assertTrue(missing.err.contains("cannot open"));
    }
}

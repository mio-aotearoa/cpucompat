/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Boots a real Linux kernel in RISC-V full-system mode through the command line entry
 * point. The init program in the initramfs (src/test/native/linux-boot/init.c) checks the
 * guest's user space and powers the machine off. The kernel is not checked in, so the test
 * is skipped until scripts/build-linux-boot-fixture.sh has built it.
 */
class LinuxBootTest {
    private static final Path FIXTURES = Path.of("target/linux-boot");
    private static final String[] CHECKS = {
        "pid 1", "uname", "paging", "fork", "pipe", "sleep", "preemption", "segfault", "procfs"
    };

    @Test
    @Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void bootsLinuxToUserspaceAndPowersOff() {
        Path kernel = FIXTURES.resolve("Image");
        Path initramfs = FIXTURES.resolve("initramfs.gz");
        assumeTrue(Files.exists(kernel) && Files.exists(initramfs),
                "no kernel in " + FIXTURES + "; run scripts/build-linux-boot-fixture.sh");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(new String[]{
                "-kernel", kernel.toString(),
                "-initrd", initramfs.toString(),
                "-m", "64",
                "-append", "console=ttyS0 earlycon panic=-1",
                "--max-steps", "2000000000"},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        String console = out.toString(StandardCharsets.UTF_8).replace("\r", "");
        String log = "exit code " + code + "\n" + err.toString(StandardCharsets.UTF_8) + console;

        assertTrue(console.contains("Linux version 6.12.7-cpucompat"), log);
        assertTrue(console.contains("riscv: base ISA extensions acim"), log);
        assertTrue(console.contains("Run /init as init process"), log);
        assertFalse(console.contains("Kernel panic"), log);
        for (String check : CHECKS) {
            assertTrue(console.contains("cpucompat-init: " + check + ": ok\n"), check + " failed\n" + log);
        }
        assertTrue(console.contains("cpucompat-init: userspace ok\n"), log);
        assertTrue(console.contains("reboot: Power down"), log);
        assertEquals(0, code, log);
    }
}

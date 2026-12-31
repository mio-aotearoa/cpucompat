/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * Runs the official RISC-V ISA tests (riscv-tests rv64ui, rv64um, rv32ui and
 * rv32um) from prebuilt ELF fixtures. A passing test exits with code 0 through
 * the Linux exit system call.
 */
class OfficialRiscvTestsTest {
    private static final Path FIXTURES = Path.of("src/test/resources/riscv-tests");

    @TestFactory
    Stream<DynamicTest> officialRiscvIsaTests() throws IOException {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> stream = Files.list(FIXTURES)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".elf"))
                    .sorted()
                    .forEach(files::add);
        }
        assertTrue(files.size() >= 100,
                "expected the official RISC-V test fixtures in " + FIXTURES);
        return files.stream().map(path -> DynamicTest.dynamicTest(
                path.getFileName().toString(), () -> runOne(path)));
    }

    private static void runOne(Path path) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(new String[]{path.toString()},
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        String message = path.getFileName() + ": " + err.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, message);
        assertEquals("", out.toString(StandardCharsets.UTF_8), message);
    }
}

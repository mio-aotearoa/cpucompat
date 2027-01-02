/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs the programs built by scripts/gen-torture-tests.sh and compares their
 * output with the output recorded under QEMU user mode.
 */
class TortureTest {
    private static final Path DIRECTORY = Path.of("src/test/resources/torture");

    static List<String> programs() throws IOException {
        try (var files = Files.list(DIRECTORY)) {
            List<String> names = files.map(file -> file.getFileName().toString())
                    .filter(name -> name.endsWith(".elf"))
                    .map(name -> name.substring(0, name.length() - 4)).sorted().toList();
            assertFalse(names.isEmpty());
            return names;
        }
    }

    @ParameterizedTest
    @MethodSource("programs")
    void matchesQemu(String name) throws IOException {
        run(name);
    }

    /** Runs hot code as Truffle regions, which the runtime of the tests only interprets. */
    @ParameterizedTest
    @MethodSource("programs")
    void regionsMatchQemu(String name) throws IOException {
        System.setProperty("polyglot.cpucompat.Regions", "true");
        System.setProperty("polyglot.cpucompat.RegionThreshold", "2");
        try {
            run(name);
        } finally {
            System.clearProperty("polyglot.cpucompat.Regions");
            System.clearProperty("polyglot.cpucompat.RegionThreshold");
        }
    }

    private static void run(String name) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(new String[] {"--max-steps", "100000000",
                DIRECTORY.resolve(name + ".elf").toString()}, new PrintStream(out), new PrintStream(err));
        assertEquals(42, code, err.toString());
        byte[] expected = Files.readAllBytes(DIRECTORY.resolve(name + ".expected"));
        if (!name.startsWith("random")) { // the random programs write raw registers
            assertEquals(new String(expected), out.toString());
        }
        assertArrayEquals(expected, out.toByteArray());
    }
}

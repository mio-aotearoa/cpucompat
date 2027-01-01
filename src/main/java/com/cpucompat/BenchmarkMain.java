/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

import java.util.ArrayList;
import java.util.List;

/** Runs repeated guest executions in one JVM so Truffle compilation can warm up. */
public final class BenchmarkMain {
    private BenchmarkMain() {
    }

    public static void main(String[] args) {
        int warmup = 3;
        int runs = 5;
        long maxSteps = 0;
        List<String> guest = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--warmup" -> warmup = Integer.parseInt(args[++i]);
                case "--runs" -> runs = Integer.parseInt(args[++i]);
                case "--max-steps" -> maxSteps = Long.parseLong(args[++i]);
                default -> {
                    guest.add(args[i]);
                    for (i++; i < args.length; i++) guest.add(args[i]);
                }
            }
        }
        if (guest.isEmpty() || warmup < 0 || runs <= 0 || maxSteps < 0) {
            System.err.println("usage: BenchmarkMain [--warmup N] [--runs N] [--max-steps N] program [args...]");
            System.exit(2);
        }
        String[] command = new String[guest.size() + 2];
        command[0] = "--max-steps";
        command[1] = Long.toString(maxSteps);
        for (int i = 0; i < guest.size(); i++) command[i + 2] = guest.get(i);
        for (int i = 0; i < warmup + runs; i++) {
            long start = System.nanoTime();
            int code = Main.run(command, System.out, System.err);
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
            if (code != 0) System.exit(code);
            String phase = i < warmup ? "warmup" : "measured";
            System.err.printf("benchmark phase=%s iteration=%d elapsed_ms=%d%n",
                    phase, i < warmup ? i + 1 : i - warmup + 1, elapsedMillis);
        }
    }
}

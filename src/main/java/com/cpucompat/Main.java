/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

import com.cpucompat.truffle.CpuLanguage;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

/** Command line launcher for static ELF64 guest programs. */
public final class Main {
    private static final String USAGE = """
            usage: cpucompat [options] <elf-file> [guest arguments...]

            Runs a static ELF executable for x86-64, AArch64, RISC-V 64 or RISC-V 32.

            options:
              --max-steps N   stop after N guest instructions (0 = unlimited)
              --trace         write guest system calls to stderr
              -h, --help      show this help
            """;

    private Main() {
    }

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        long maxSteps = 100_000_000L;
        boolean trace = false;
        String path = null;
        List<String> guestArguments = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            if (path == null) {
                if (argument.equals("-h") || argument.equals("--help")) {
                    out.print(USAGE);
                    return 0;
                }
                if (argument.equals("--trace")) {
                    trace = true;
                    continue;
                }
                if (argument.equals("--max-steps")) {
                    if (i + 1 >= args.length) {
                        err.println("cpucompat: --max-steps needs a number");
                        return 2;
                    }
                    try {
                        maxSteps = Long.parseLong(args[++i]);
                    } catch (NumberFormatException e) {
                        err.println("cpucompat: invalid step limit: " + args[i]);
                        return 2;
                    }
                    if (maxSteps < 0) {
                        err.println("cpucompat: step limit must be zero or positive");
                        return 2;
                    }
                    continue;
                }
                if (argument.equals("--")) {
                    if (i + 1 >= args.length) {
                        err.print(USAGE);
                        return 2;
                    }
                    path = args[++i];
                    guestArguments.add(path);
                    for (i++; i < args.length; i++) {
                        guestArguments.add(args[i]);
                    }
                    break;
                }
                if (argument.startsWith("-")) {
                    err.println("cpucompat: unknown option: " + argument);
                    err.print(USAGE);
                    return 2;
                }
                path = argument;
                guestArguments.add(path);
            } else {
                guestArguments.add(argument);
            }
        }
        if (path == null) {
            err.print(USAGE);
            return 2;
        }
        File file = new File(path);
        if (!file.isFile()) {
            err.println("cpucompat: cannot open " + path);
            return 2;
        }

        try (Context context = Context.newBuilder(CpuLanguage.ID)
                .in(System.in)
                .out(out)
                .err(err)
                .allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false")
                .option("cpucompat.MaxSteps", Long.toString(maxSteps))
                .option("cpucompat.Trace", Boolean.toString(trace))
                .arguments(CpuLanguage.ID, guestArguments.toArray(String[]::new))
                .build()) {
            Source source = Source.newBuilder(CpuLanguage.ID, file)
                    .mimeType(CpuLanguage.MIME_TYPE)
                    .build();
            Value result = context.eval(source);
            int code = result.isNumber() ? result.asInt() : 0;
            out.flush();
            err.flush();
            return code;
        } catch (PolyglotException e) {
            if (e.isExit()) {
                return e.getExitStatus();
            }
            err.println("cpucompat: " + e.getMessage());
            return 2;
        } catch (IOException e) {
            err.println("cpucompat: " + e.getMessage());
            return 2;
        }
    }
}

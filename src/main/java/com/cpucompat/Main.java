/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

import com.cpucompat.embedded.EmbeddedRunner;
import com.cpucompat.truffle.CpuLanguage;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

/** Command line launcher for ELF, Mach-O, raw images, WebAssembly and LLVM bitcode. */
public final class Main {
    private static final String USAGE = """
            usage: cpucompat [options] <program> [guest arguments...]

            Runs a static ELF or Mach-O binary, or a raw image, for x86-64, x86-32, x86-16, AArch64, ARMv7,
            RISC-V 64, RISC-V 32, RISC-V 128, PowerPC 32, PowerPC 64, Xtensa,
            RDNA 4, FDS or pi32v2, a WebAssembly module with GraalWasm, or an
            LLVM bitcode file with Sulong.
            QEMU user-mode options are accepted for compatibility.

            options:
              --max-steps N   stop after N guest instructions (0 = unlimited)
              --allow-llvm    allow trusted LLVM bitcode full host access
              --trace         write guest system calls to stderr
              -strace         alias for --trace
              -L PATH         accept a QEMU guest root prefix (not needed for static ELF)
              -E VAR=VALUE    add a guest environment variable
              -U VAR          remove a guest environment variable
              -0 ARGV0        set the guest argv[0]
              -cpu MODEL      accept and ignore a QEMU CPU model
              -singlestep, -one-insn-per-tb
                              accept and ignore QEMU single-step options
              -version        show the version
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
        boolean allowLlvm = false;
        String path = null;
        String argv0 = null;
        Map<String, String> guestEnvironment = new LinkedHashMap<>();
        List<String> guestArguments = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            if (path == null) {
                if (argument.equals("-h") || argument.equals("--help") || argument.equals("-help")) {
                    out.print(USAGE);
                    return 0;
                }
                if (argument.equals("--version") || argument.equals("-version")) {
                    out.println("cpucompat 0.1.0");
                    return 0;
                }
                if (argument.equals("--allow-llvm")) {
                    allowLlvm = true;
                    continue;
                }
                if (argument.equals("--trace") || argument.equals("-strace")) {
                    trace = true;
                    continue;
                }
                if (argument.equals("-0")) {
                    if (i + 1 >= args.length) {
                        err.println("cpucompat: -0 needs an argument");
                        return 2;
                    }
                    argv0 = args[++i];
                    continue;
                }
                if (argument.equals("-E")) {
                    if (i + 1 >= args.length) {
                        err.println("cpucompat: -E needs VAR=VALUE");
                        return 2;
                    }
                    String entry = args[++i];
                    int equals = entry.indexOf('=');
                    if (equals < 0) {
                        guestEnvironment.put(entry, "");
                    } else {
                        guestEnvironment.put(entry.substring(0, equals), entry.substring(equals + 1));
                    }
                    continue;
                }
                if (argument.equals("-U")) {
                    if (i + 1 >= args.length) {
                        err.println("cpucompat: -U needs VAR");
                        return 2;
                    }
                    guestEnvironment.remove(args[++i]);
                    continue;
                }
                if (argument.equals("-L") || argument.equals("-cpu") || argument.equals("-d")
                        || argument.equals("-D") || argument.equals("-B") || argument.equals("-R")
                        || argument.equals("-p") || argument.equals("-g") || argument.equals("-G")) {
                    if (i + 1 >= args.length) {
                        err.println("cpucompat: " + argument + " needs an argument");
                        return 2;
                    }
                    i++;
                    continue;
                }
                if (argument.equals("-singlestep") || argument.equals("-one-insn-per-tb")) {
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
        if (argv0 != null && !guestArguments.isEmpty()) {
            guestArguments.set(0, argv0);
        }
        StringBuilder envText = new StringBuilder();
        for (Map.Entry<String, String> entry : guestEnvironment.entrySet()) {
            if (envText.length() > 0) {
                envText.append('\0');
            }
            envText.append(entry.getKey()).append('=').append(entry.getValue());
        }
        String encodedEnv = envText.length() == 0 ? ""
                : Base64.getEncoder().encodeToString(envText.toString().getBytes(StandardCharsets.UTF_8));
        File file = new File(path);
        if (!file.isFile()) {
            err.println("cpucompat: cannot open " + path);
            return 2;
        }

        try {
            EmbeddedRunner.Kind kind = EmbeddedRunner.detect(file);
            if (kind == EmbeddedRunner.Kind.WASM) {
                return EmbeddedRunner.runWasm(file, guestArguments.toArray(String[]::new), out, err);
            }
            if (kind == EmbeddedRunner.Kind.LLVM) {
                if (!allowLlvm) {
                    err.println("cpucompat: trusted LLVM bitcode requires --allow-llvm (full host access)");
                    return 2;
                }
                return EmbeddedRunner.runLlvm(file, guestArguments.toArray(String[]::new), out, err);
            }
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

        try (Context context = Context.newBuilder(CpuLanguage.ID)
                .in(System.in)
                .out(out)
                .err(err)
                .allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false")
                .option("cpucompat.MaxSteps", Long.toString(maxSteps))
                .option("cpucompat.Trace", Boolean.toString(trace))
                .option("cpucompat.GuestEnv", encodedEnv)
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

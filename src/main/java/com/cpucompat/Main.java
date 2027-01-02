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
              --safe-memory   use managed Java arrays for guest memory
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
        for (String a : args) {
            if (a.equals("-kernel") || a.equals("--system")) {
                return SystemEmulator.run(args, out, err);
            }
        }
        Session session;
        try {
            session = Session.open(args, out, err);
        } catch (ExitSignal exit) {
            return exit.code;
        } catch (IOException e) {
            err.println("cpucompat: " + e.getMessage());
            return 2;
        }
        try (session) {
            return session.run();
        }
    }

    /**
     * Runs a guest several times in one Truffle context so that warm-up runs can compile
     * the guest code for the measured runs.
     */
    static int runBenchmark(String[] args, int warmup, int runs, PrintStream out, PrintStream err) {
        Session session;
        try {
            session = Session.open(args, out, err, true);
        } catch (ExitSignal exit) {
            return exit.code;
        } catch (IOException e) {
            err.println("cpucompat: " + e.getMessage());
            return 2;
        }
        try (session) {
            for (int i = 0; i < warmup + runs; i++) {
                long start = System.nanoTime();
                int code = session.run();
                long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;
                if (code != 0) {
                    return code;
                }
                String phase = i < warmup ? "warmup" : "measured";
                err.printf("benchmark phase=%s iteration=%d elapsed_ms=%d%n",
                        phase, i < warmup ? i + 1 : i - warmup + 1, elapsedMillis);
            }
            return 0;
        }
    }

    private static final class ExitSignal extends Exception {
        final int code;

        ExitSignal(int code) {
            super(null, null, false, false);
            this.code = code;
        }
    }

    private static final class Options {
        long maxSteps = 100_000_000L;
        boolean trace;
        boolean allowLlvm;
        boolean safeMemory;
        String path;
        String rootPrefix = "";
        String encodedEnv = "";
        String[] guestArguments;
    }

    /** One guest execution environment that can run its program more than once. */
    private static final class Session implements AutoCloseable {
        private final EmbeddedRunner.Kind kind;
        private final PrintStream out;
        private final PrintStream err;
        private final Context context;
        private final Source source;

        private Session(Options options, EmbeddedRunner.Kind kind, File file,
                        PrintStream out, PrintStream err, boolean synchronousCompilation) throws IOException {
            this.kind = kind;
            this.out = out;
            this.err = err;
            // Build the source first, so a read error cannot leak a context.
            source = switch (kind) {
                case WASM -> EmbeddedRunner.wasmSource(file);
                case LLVM -> EmbeddedRunner.llvmSource(file);
                default -> Source.newBuilder(CpuLanguage.ID, file)
                        .mimeType(CpuLanguage.MIME_TYPE)
                        .build();
            };
            context = switch (kind) {
                case WASM -> EmbeddedRunner.newWasmContext(options.guestArguments, out, err);
                case LLVM -> EmbeddedRunner.newLlvmContext(options.guestArguments, out, err);
                default -> {
                    Context.Builder builder = Context.newBuilder(CpuLanguage.ID)
                            .in(System.in)
                            .out(out)
                            .err(err)
                            .allowAllAccess(false)
                            .option("engine.WarnInterpreterOnly", "false")
                            .option("cpucompat.MaxSteps", Long.toString(options.maxSteps))
                            .option("cpucompat.Trace", Boolean.toString(options.trace))
                            .option("cpucompat.SafeMemory", Boolean.toString(options.safeMemory))
                            .option("cpucompat.GuestEnv", options.encodedEnv)
                            .option("cpucompat.RootPrefix", options.rootPrefix)
                            .arguments(CpuLanguage.ID, options.guestArguments);
                    if (synchronousCompilation) {
                        // Benchmark warm-up runs must wait for Truffle compilations to finish.
                        builder.allowExperimentalOptions(true)
                                .option("engine.BackgroundCompilation", "false");
                    }
                    yield builder.build();
                }
            };
        }

        private static Session open(String[] args, PrintStream out, PrintStream err)
                throws ExitSignal, IOException {
            return open(args, out, err, false);
        }

        private static Session open(String[] args, PrintStream out, PrintStream err,
                                    boolean synchronousCompilation)
                throws ExitSignal, IOException {
            Options options = parse(args, out, err);
            File file = new File(options.path);
            if (!file.isFile()) {
                err.println("cpucompat: cannot open " + options.path);
                throw new ExitSignal(2);
            }
            EmbeddedRunner.Kind kind = EmbeddedRunner.detect(file);
            if (kind == EmbeddedRunner.Kind.LLVM && !options.allowLlvm) {
                err.println("cpucompat: trusted LLVM bitcode requires --allow-llvm (full host access)");
                throw new ExitSignal(2);
            }
            return new Session(options, kind, file, out, err, synchronousCompilation);
        }

        private static Options parse(String[] args, PrintStream out, PrintStream err) throws ExitSignal {
            Options options = new Options();
            boolean trace = false;
            boolean allowLlvm = false;
            boolean safeMemory = false;
            String path = null;
            String argv0 = null;
            Map<String, String> guestEnvironment = new LinkedHashMap<>();
            List<String> guestArguments = new ArrayList<>();

            for (int i = 0; i < args.length; i++) {
                String argument = args[i];
                if (path == null) {
                    if (argument.equals("-h") || argument.equals("--help") || argument.equals("-help")) {
                        out.print(USAGE);
                        throw new ExitSignal(0);
                    }
                    if (argument.equals("--version") || argument.equals("-version")) {
                        out.println("cpucompat 0.1.0");
                        throw new ExitSignal(0);
                    }
                    if (argument.equals("--allow-llvm")) {
                        allowLlvm = true;
                        continue;
                    }
                    if (argument.equals("--safe-memory")) {
                        safeMemory = true;
                        continue;
                    }
                    if (argument.equals("--trace") || argument.equals("-strace")) {
                        trace = true;
                        continue;
                    }
                    if (argument.equals("-0")) {
                        if (i + 1 >= args.length) {
                            err.println("cpucompat: -0 needs an argument");
                            throw new ExitSignal(2);
                        }
                        argv0 = args[++i];
                        continue;
                    }
                    if (argument.equals("-E")) {
                        if (i + 1 >= args.length) {
                            err.println("cpucompat: -E needs VAR=VALUE");
                            throw new ExitSignal(2);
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
                            throw new ExitSignal(2);
                        }
                        guestEnvironment.remove(args[++i]);
                        continue;
                    }
                    if (argument.equals("-L")) {
                        if (i + 1 >= args.length) {
                            err.println("cpucompat: -L needs an argument");
                            throw new ExitSignal(2);
                        }
                        options.rootPrefix = args[++i];
                        continue;
                    }
                    if (argument.equals("-cpu") || argument.equals("-d")
                            || argument.equals("-D") || argument.equals("-B") || argument.equals("-R")
                            || argument.equals("-p") || argument.equals("-g") || argument.equals("-G")) {
                        if (i + 1 >= args.length) {
                            err.println("cpucompat: " + argument + " needs an argument");
                            throw new ExitSignal(2);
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
                            throw new ExitSignal(2);
                        }
                        try {
                            options.maxSteps = Long.parseLong(args[++i]);
                        } catch (NumberFormatException e) {
                            err.println("cpucompat: invalid step limit: " + args[i]);
                            throw new ExitSignal(2);
                        }
                        if (options.maxSteps < 0) {
                            err.println("cpucompat: step limit must be zero or positive");
                            throw new ExitSignal(2);
                        }
                        continue;
                    }
                    if (argument.equals("--")) {
                        if (i + 1 >= args.length) {
                            err.print(USAGE);
                            throw new ExitSignal(2);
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
                        throw new ExitSignal(2);
                    }
                    path = argument;
                    guestArguments.add(path);
                } else {
                    guestArguments.add(argument);
                }
            }
            if (path == null) {
                err.print(USAGE);
                throw new ExitSignal(2);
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
            options.trace = trace;
            options.allowLlvm = allowLlvm;
            options.safeMemory = safeMemory;
            options.path = path;
            options.guestArguments = guestArguments.toArray(String[]::new);
            options.encodedEnv = envText.length() == 0 ? ""
                    : Base64.getEncoder().encodeToString(envText.toString().getBytes(StandardCharsets.UTF_8));
            return options;
        }

        private int run() {
            try {
                return switch (kind) {
                    case WASM -> EmbeddedRunner.executeWasm(context, source, out, err);
                    case LLVM -> EmbeddedRunner.executeLlvm(context, source, out, err);
                    default -> {
                        Value result = context.eval(source);
                        int code = result.isNumber() ? result.asInt() : 0;
                        out.flush();
                        err.flush();
                        yield code;
                    }
                };
            } catch (PolyglotException e) {
                if (e.isExit()) {
                    return e.getExitStatus();
                }
                err.println("cpucompat: " + e.getMessage());
                return 2;
            }
        }

        @Override
        public void close() {
            context.close();
        }
    }
}

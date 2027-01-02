/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.embedded;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

/**
 * Runs WebAssembly modules with GraalWasm and LLVM bitcode with Sulong.
 *
 * <p>These inputs do not use the {@code cpucompat} Truffle language. The CLI
 * detects them by magic bytes (or by {@code .wasm}/{@code .bc} extension) and
 * delegates to the embedded GraalVM languages through the Polyglot API.
 */
public final class EmbeddedRunner {
    public enum Kind {
        NONE,
        WASM,
        LLVM
    }

    private static final byte[] WASM_MAGIC = {0x00, 0x61, 0x73, 0x6D};
    private static final byte[] LLVM_BITCODE_MAGIC = {'B', 'C', (byte) 0xC0, (byte) 0xDE};
    private static final byte[] LLVM_WRAPPER_MAGIC = {(byte) 0xDE, (byte) 0xC0, 0x17, 0x0B};

    private EmbeddedRunner() {
    }

    public static Kind detect(File file) throws IOException {
        byte[] header = new byte[4];
        int length = 0;
        try (InputStream in = Files.newInputStream(file.toPath())) {
            while (length < header.length) {
                int count = in.read(header, length, header.length - length);
                if (count < 0) {
                    break;
                }
                length += count;
            }
        }
        if (length == header.length) {
            if (matches(header, WASM_MAGIC)) {
                return Kind.WASM;
            }
            if (matches(header, LLVM_BITCODE_MAGIC) || matches(header, LLVM_WRAPPER_MAGIC)) {
                return Kind.LLVM;
            }
        }
        String name = file.getName().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".wasm")) {
            return Kind.WASM;
        }
        if (name.endsWith(".bc")) {
            return Kind.LLVM;
        }
        return Kind.NONE;
    }

    private static boolean matches(byte[] bytes, byte[] magic) {
        for (int i = 0; i < magic.length; i++) {
            if (bytes[i] != magic[i]) {
                return false;
            }
        }
        return true;
    }

    /** Builds a GraalWasm context that can execute the same source several times. */
    public static Context newWasmContext(String[] arguments, PrintStream out, PrintStream err) {
        return Context.newBuilder("wasm")
                .in(System.in)
                .out(out)
                .err(err)
                .allowAllAccess(false)
                .option("engine.WarnInterpreterOnly", "false")
                .option("wasm.Builtins", "wasi_snapshot_preview1")
                .arguments("wasm", arguments)
                .build();
    }

    public static Source wasmSource(File file) throws IOException {
        return Source.newBuilder("wasm", file)
                .mimeType("application/wasm")
                .build();
    }

    public static int executeWasm(Context context, Source source, PrintStream out, PrintStream err) {
        Value module = context.eval(source);
        Value instance = module.newInstance();
        Value exports = instance.getMember("exports");
        if (exports == null) {
            exports = instance;
        }
        Value entry = exports.getMember("_start");
        if (entry != null && entry.canExecute()) {
            entry.execute();
        } else {
            entry = exports.getMember("main");
            if (entry == null || !entry.canExecute()) {
                err.println("cpucompat: WebAssembly module has no _start or main export");
                return 2;
            }
            Value result = entry.execute();
            out.flush();
            err.flush();
            return result != null && result.isNumber() ? result.asInt() & 0xFF : 0;
        }
        out.flush();
        err.flush();
        return 0;
    }

    public static int runWasm(File file, String[] arguments, PrintStream out, PrintStream err)
            throws IOException {
        try (Context context = newWasmContext(arguments, out, err)) {
            Source source = wasmSource(file);
            return executeWasm(context, source, out, err);
        }
    }

    /** Builds a Sulong context that can execute the same source several times. */
    public static Context newLlvmContext(String[] arguments, PrintStream out, PrintStream err) {
        return Context.newBuilder("llvm")
                .in(System.in)
                .out(out)
                .err(err)
                .allowAllAccess(true)
                .option("engine.WarnInterpreterOnly", "false")
                .arguments("llvm", arguments)
                .build();
    }

    public static Source llvmSource(File file) throws IOException {
        return Source.newBuilder("llvm", file)
                .mimeType("application/x-llvm-ir-bitcode")
                .build();
    }

    public static int executeLlvm(Context context, Source source, PrintStream out, PrintStream err) {
        Value program = context.eval(source);
        Value result = program;
        if (program.canExecute()) {
            result = program.execute();
        }
        out.flush();
        err.flush();
        return result != null && result.isNumber() ? result.asInt() & 0xFF : 0;
    }

    public static int runLlvm(File file, String[] arguments, PrintStream out, PrintStream err)
            throws IOException {
        try (Context context = newLlvmContext(arguments, out, err)) {
            Source source = llvmSource(file);
            return executeLlvm(context, source, out, err);
        }
    }
}

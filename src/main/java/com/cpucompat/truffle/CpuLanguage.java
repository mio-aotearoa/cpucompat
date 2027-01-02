/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat.truffle;

import com.cpucompat.cpu.CpuException;
import com.cpucompat.elf.ElfException;
import com.cpucompat.memory.GuestMemoryLimitException;
import com.cpucompat.memory.MemoryFault;
import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.Option;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.TruffleLanguage.ContextReference;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.source.Source;
import java.util.Locale;
import org.graalvm.options.OptionCategory;
import org.graalvm.options.OptionKey;
import org.graalvm.options.OptionStability;

/**
 * Truffle language entry point. A source is a static ELF or Mach-O executable. One
 * root call target runs the whole guest program on an interpreter instance.
 */
@TruffleLanguage.Registration(
        id = CpuLanguage.ID,
        name = "cpucompat",
        version = "0.1.0",
        defaultMimeType = CpuLanguage.MIME_TYPE,
        byteMimeTypes = {CpuLanguage.MIME_TYPE})
public final class CpuLanguage extends TruffleLanguage<CpuContext> {
    private static final ContextReference<CpuContext> CONTEXT = ContextReference.create(CpuLanguage.class);
    public static final String ID = "cpucompat";
    public static final String MIME_TYPE = "application/x-cpucompat-elf";

    @Option(name = "MaxSteps",
            help = "Maximum number of guest instructions to execute (0 means no limit).",
            category = OptionCategory.USER,
            stability = OptionStability.STABLE)
    public static final OptionKey<Long> MaxSteps = new OptionKey<>(100_000_000L);

    @Option(name = "Trace",
            help = "Write each guest system call to standard error.",
            category = OptionCategory.USER,
            stability = OptionStability.STABLE)
    public static final OptionKey<Boolean> Trace = new OptionKey<>(false);

    @Option(name = "SafeMemory",
            help = "Use managed Java arrays for guest memory instead of off-heap native memory.",
            category = OptionCategory.USER,
            stability = OptionStability.STABLE)
    public static final OptionKey<Boolean> SafeMemory = new OptionKey<>(false);

    @Option(name = "GuestEnv",
            help = "Base64-encoded NUL-separated guest environment entries (internal).",
            category = OptionCategory.INTERNAL,
            stability = OptionStability.STABLE)
    public static final OptionKey<String> GuestEnv = new OptionKey<>("");

    @Option(name = "RootPrefix",
            help = "Root directory for dynamic loader files (internal).",
            category = OptionCategory.INTERNAL,
            stability = OptionStability.STABLE)
    public static final OptionKey<String> RootPrefix = new OptionKey<>("");

    /** Values of the option {@code cpucompat.Regions}. */
    public enum RegionMode {
        AUTO, TRUE, FALSE;

        @Override
        public String toString() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    @Option(name = "Regions",
            help = "Compile hot guest code with Truffle: auto (if the runtime can compile), true or false.",
            category = OptionCategory.EXPERT,
            stability = OptionStability.STABLE)
    public static final OptionKey<RegionMode> Regions = new OptionKey<>(RegionMode.AUTO);

    @Option(name = "RegionThreshold",
            help = "Backward jumps to an address before the code there is recorded as a region.",
            category = OptionCategory.EXPERT,
            stability = OptionStability.STABLE)
    public static final OptionKey<Integer> RegionThreshold = new OptionKey<>(200);

    public CpuLanguage() {
    }

    static CpuContext currentContext(Node node) {
        return CONTEXT.get(node);
    }

    @Override
    protected org.graalvm.options.OptionDescriptors getOptionDescriptors() {
        return new CpuLanguageOptionDescriptors();
    }

    @Override
    protected CpuContext createContext(Env env) {
        return new CpuContext(this, env);
    }

    @Override
    protected void disposeContext(CpuContext context) {
        context.close();
    }

    @Override
    protected CallTarget parse(ParsingRequest request) {
        Source source = request.getSource();
        byte[] image = source.getBytes().toByteArray();
        return new CpuRootNode(this, image).getCallTarget();
    }

    private static final class CpuRootNode extends RootNode {
        private final byte[] image;

        CpuRootNode(CpuLanguage language, byte[] image) {
            super(language);
            this.image = image;
        }

        @Override
        public Object execute(VirtualFrame frame) {
            return run(CpuLanguage.currentContext(this));
        }

        private int run(CpuContext context) {
            try {
                return context.runProgram(image);
            } catch (CpuException | ElfException | MemoryFault | GuestMemoryLimitException e) {
                throw new GuestException(e, this);
            }
        }

        @Override
        public String getName() {
            return "cpucompat-program";
        }

        @Override
        public String toString() {
            return "cpucompat-program";
        }
    }
}

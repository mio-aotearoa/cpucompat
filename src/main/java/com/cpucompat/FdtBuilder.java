/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */
package com.cpucompat;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class FdtBuilder {
    private final ByteArrayOutputStream struct = new ByteArrayOutputStream();
    private final ByteArrayOutputStream strings = new ByteArrayOutputStream();
    private final Map<String,Integer> strOffsets = new HashMap<>();
    private final List<Integer> memReserve = new ArrayList<>();

    private void align4(ByteArrayOutputStream os) {
        while (os.size() % 4 != 0) os.write(0);
    }

    private int internString(String s) {
        Integer off = strOffsets.get(s);
        if (off != null) return off;
        off = strings.size();
        strings.write(s.getBytes(StandardCharsets.UTF_8), 0, s.length());
        strings.write(0);
        strOffsets.put(s, off);
        return off;
    }

    private void put32(ByteArrayOutputStream os, int v) {
        os.write((v >>> 24) & 0xFF);
        os.write((v >>> 16) & 0xFF);
        os.write((v >>> 8) & 0xFF);
        os.write(v & 0xFF);
    }
    private void put64(ByteArrayOutputStream os, long v) {
        put32(os, (int)(v >>> 32));
        put32(os, (int)(v));
    }

    public void beginNode(String name) {
        put32(struct, 1); // FDT_BEGIN_NODE
        byte[] nb = (name == null ? "" : name).getBytes(StandardCharsets.UTF_8);
        struct.write(nb, 0, nb.length);
        struct.write(0);
        align4(struct);
    }
    public void endNode() {
        put32(struct, 2); // FDT_END_NODE
    }
    public void propEmpty(String name) {
        int no = internString(name);
        put32(struct, 3); // FDT_PROP
        put32(struct, 0); // len
        put32(struct, no); // nameoff
        align4(struct);
    }
    public void propU32(String name, int value) {
        int no = internString(name);
        put32(struct, 3);
        put32(struct, 4);
        put32(struct, no);
        put32(struct, value);
    }
    public void propU64(String name, long value) {
        int no = internString(name);
        put32(struct, 3);
        put32(struct, 8);
        put32(struct, no);
        put64(struct, value);
    }
    public void propString(String name, String value) {
        if (value == null) return;
        int no = internString(name);
        byte[] vb = (value + "\0").getBytes(StandardCharsets.UTF_8);
        put32(struct, 3);
        put32(struct, vb.length);
        put32(struct, no);
        struct.write(vb, 0, vb.length);
        align4(struct);
    }
    public void propStringList(String name, String... values) {
        propString(name, String.join("\0", values));
    }
    public void propU32Array(String name, int[] values) {
        int no = internString(name);
        put32(struct, 3);
        put32(struct, values.length * 4);
        put32(struct, no);
        for (int v : values) put32(struct, v);
        align4(struct);
    }

    public byte[] finish() {
        // Build header
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int offMemRsvmap = 40; // after header (no reserved map entries except terminator)
        // mem reserve map: 16 bytes (0,0)
        put32(struct, 9); // FDT_END
        int offStruct = offMemRsvmap + 16;
        int offStrings = offStruct + struct.size();
        int totalSize = offStrings + strings.size();
        // align total to 4
        // header
        put32(out, 0xd00dfeed); // magic
        put32(out, totalSize);
        put32(out, offStruct);
        put32(out, offStrings);
        put32(out, offMemRsvmap);
        put32(out, 17); // version
        put32(out, 16); // last_comp_version
        put32(out, 0); // boot_cpuid_phys
        put32(out, strings.size()); // size_dt_strings
        put32(out, struct.size()); // size_dt_struct
        // mem reserve map
        put64(out, 0); put64(out, 0);
        // struct
        out.write(struct.toByteArray(), 0, struct.size());
        // strings
        out.write(strings.toByteArray(), 0, strings.size());
        // end token already? Need FDT_END (9) at end of struct. Add before finish.
        return out.toByteArray();
    }
}

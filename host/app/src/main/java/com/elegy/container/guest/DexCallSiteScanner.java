package com.elegy.container.guest;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/** Cheap DEX type-id prefilter. Exact method and instruction matching happens in the rewriter. */
final class DexCallSiteScanner {
    private DexCallSiteScanner() {}

    static int version(ByteBuffer dex) {
        if (dex.remaining() < 0x70 || dex.get(0) != 'd' || dex.get(1) != 'e'
                || dex.get(2) != 'x' || dex.get(3) != '\n' || dex.get(7) != 0) {
            throw new IllegalArgumentException("invalid DEX header");
        }
        int version = 0;
        for (int i = 4; i < 7; i++) {
            int digit = dex.get(i) - '0';
            if (digit < 0 || digit > 9) throw new IllegalArgumentException("invalid DEX version");
            version = version * 10 + digit;
        }
        return version;
    }

    static boolean referencesOwner(ByteBuffer input, Set<String> owners) {
        if (owners.isEmpty()) return false;
        ByteBuffer dex = input.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int types = dex.getInt(0x40);
        int typeOff = dex.getInt(0x44);
        int strings = dex.getInt(0x38);
        int stringOff = dex.getInt(0x3c);
        if (dex.getInt(0x28) != 0x12345678 || types > 0xffff
                || !inBounds(dex, typeOff, types, 4) || !inBounds(dex, stringOff, strings, 4)) {
            throw new IllegalArgumentException("invalid DEX id tables");
        }

        byte[][] descriptors = owners.stream().map(s -> s.getBytes(StandardCharsets.US_ASCII))
                .toArray(byte[][]::new);
        for (int i = 0; i < types; i++) {
            int idx = dex.getInt(typeOff + i * 4);
            if (idx < 0 || idx >= strings) throw new IllegalArgumentException("invalid descriptor_idx");
            int off = dex.getInt(stringOff + idx * 4);
            if (off <= 0 || off >= dex.limit()) throw new IllegalArgumentException("invalid string_data_off");
            // Rules use short ASCII owner descriptors, so the MUTF-8 length is a single ULEB byte.
            int length = dex.get(off) & 0xff;
            for (byte[] descriptor : descriptors) {
                if (length != descriptor.length || length >= dex.limit() - off - 1
                        || dex.get(off + length + 1) != 0) continue;
                int n = 0;
                while (n < length && dex.get(off + n + 1) == descriptor[n]) n++;
                if (n == length) return true;
            }
        }
        return false;
    }

    private static boolean inBounds(ByteBuffer dex, int off, int size, int width) {
        return off >= 0 && size >= 0 && off + (long) size * width <= dex.limit();
    }
}

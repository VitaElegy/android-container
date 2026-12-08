package com.elegy.container.guest;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 加载期 DEX 调用点发现（L4 适配的第一步）：解析 string/type/method id，
 * 判断客体是否引用标准 SensorManager.registerListener 调用点。
 */
public final class DexCallSiteScanner {

    private DexCallSiteScanner() {
    }

    private static int u4(ByteBuffer b, int off) {
        return b.getInt(off);
    }

    private static String string(ByteBuffer b, int stringIdsOff, int idx) {
        int dataOff = u4(b, stringIdsOff + idx * 4);
        int p = dataOff;
        int len = 0;
        int shift = 0;
        while (true) {
            int v = b.get(p++) & 0xff;
            len |= (v & 0x7f) << shift;
            if ((v & 0x80) == 0) break;
            shift += 7;
        }
        StringBuilder sb = new StringBuilder(len);
        while (sb.length() < len) {
            int v = b.get(p++) & 0xff;
            sb.append((char) v);
        }
        return sb.toString();
    }

    private static String type(ByteBuffer b, int typeIdsOff, int idx) {
        int stringIdx = u4(b, typeIdsOff + idx * 4);
        return string(b, u4(b, 0x3c), stringIdx);
    }

    /** 返回发现的调用点数量（按 method name+class 精确匹配）。 */
    public static int countSensorCalls(ByteBuffer dex) {
        try {
            ByteBuffer b = dex.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            if (b.get(0) != 'd' || b.get(1) != 'e' || b.get(2) != 'x') return -1;
            int stringIdsSize = u4(b, 0x38);
            int typeIdsSize = u4(b, 0x40);
            int typeIdsOff = u4(b, 0x44);
            int methodIdsSize = u4(b, 0x58);
            int methodIdsOff = u4(b, 0x5c);
            if (stringIdsSize <= 0 || typeIdsSize <= 0 || methodIdsSize <= 0) return 0;
            int found = 0;
            for (int i = 0; i < methodIdsSize; i++) {
                int p = methodIdsOff + i * 8;
                int classIdx = b.getShort(p) & 0xffff;
                int protoIdx = b.getShort(p + 2) & 0xffff;
                int nameIdx = u4(b, p + 4);
                if (classIdx >= typeIdsSize) continue;
                String cls = type(b, typeIdsOff, classIdx);
                if (!"Landroid/hardware/SensorManager;".equals(cls)) continue;
                String name = string(b, u4(b, 0x3c), nameIdx);
                if ("registerListener".equals(name)) found++;
            }
            return found;
        } catch (Throwable t) {
            return -2;
        }
    }
}

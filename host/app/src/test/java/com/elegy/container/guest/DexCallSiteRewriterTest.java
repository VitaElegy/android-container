package com.elegy.container.guest;

import static org.junit.Assert.*;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c;
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.Adler32;
import org.junit.Test;

public class DexCallSiteRewriterTest {
    private static final String MANAGER = "Landroid/hardware/SensorManager;";
    private static final String LISTENER = "Landroid/hardware/SensorEventListener;";
    private static final String SENSOR = "Landroid/hardware/Sensor;";
    private static final String HANDLER = "Landroid/os/Handler;";
    private static final String LEGACY = "Landroid/hardware/SensorListener;";
    private static final String BRIDGE = "Lcom/elegy/container/guest/GuestSensorBridge;";

    @Test public void rewritesAllExactOverloadsAndKeepsOperandsAndUnrelatedCalls() throws Exception {
        byte[] bytes = fixture(true, false);
        ByteBuffer original = ByteBuffer.allocateDirect(bytes.length);
        original.put(bytes).flip();
        DexCallSiteRewriter.Result result = SensorDexRules.REWRITER.rewrite(original);
        assertEquals(6, result.sites);
        assertTrue(result.buffer.isDirect());
        assertArrayEquals(bytes, read(original)); // never mutate the verified input
        byte[] output = read(result.buffer);
        verifyTablesAndDigests(output);

        DexBackedDexFile before = new DexBackedDexFile(null, bytes);
        assertFalse(before.getTypeSection().contains(BRIDGE));
        DexBackedDexFile after = new DexBackedDexFile(null, output);
        assertTrue(after.getTypeSection().contains(BRIDGE));
        MethodImplementation oldCode = code(before);
        MethodImplementation newCode = code(after);
        assertEquals(oldCode.getRegisterCount(), newCode.getRegisterCount());
        List<Instruction> oldCalls = calls(oldCode);
        List<Instruction> newCalls = calls(newCode);
        assertEquals(8, newCalls.size());
        for (int i = 0; i < oldCalls.size(); i++) {
            Instruction beforeCall = oldCalls.get(i);
            Instruction afterCall = newCalls.get(i);
            assertEquals(beforeCall.getCodeUnits(), afterCall.getCodeUnits());
            MethodReference virtual = reference(beforeCall);
            MethodReference rewritten = reference(afterCall);
            assertEquals(virtual.getName(), rewritten.getName());
            assertEquals(virtual.getReturnType(), rewritten.getReturnType());
            if (i < 6) {
                assertEquals(BRIDGE, rewritten.getDefiningClass());
                List<CharSequence> params = new ArrayList<>();
                params.add(MANAGER);
                params.addAll(virtual.getParameterTypes());
                assertEquals(params, rewritten.getParameterTypes());
                assertEquals(beforeCall instanceof Instruction3rc ? Opcode.INVOKE_STATIC_RANGE
                        : Opcode.INVOKE_STATIC, afterCall.getOpcode());
            } else {
                assertEquals(virtual, rewritten);
                assertEquals(Opcode.INVOKE_VIRTUAL, afterCall.getOpcode());
            }
            if (beforeCall instanceof Instruction35c) {
                Instruction35c a = (Instruction35c) beforeCall;
                Instruction35c b = (Instruction35c) afterCall;
                assertArrayEquals(registers(a), registers(b));
            } else {
                Instruction3rc a = (Instruction3rc) beforeCall;
                Instruction3rc b = (Instruction3rc) afterCall;
                assertEquals(a.getRegisterCount(), b.getRegisterCount());
                assertEquals(a.getStartRegister(), b.getStartRegister());
            }
        }
        assertSame(result.buffer, SensorDexRules.REWRITER.rewrite(result.buffer).buffer);
    }

    @Test public void noExactInvokeReturnsOriginalBuffer() throws Exception {
        // Keep exact method_id entries but do not invoke them. The prefilter alone is not a site.
        ByteBuffer input = ByteBuffer.wrap(fixture(false, true)).asReadOnlyBuffer();
        assertTrue(new DexBackedDexFile(null, read(input)).getMethodSection().stream()
                .anyMatch(m -> m.getName().equals("unregisterListener")));
        DexCallSiteRewriter.Result result = SensorDexRules.REWRITER.rewrite(input);
        assertSame(input, result.buffer);
        assertEquals(0, result.sites);
    }

    @Test public void retains040MagicAndUtf16OrderedStrings() throws Exception {
        byte[] input = fixture(true, false);
        input[5] = '4';
        input[6] = '0'; // The version bytes are outside both digests.
        byte[] output = read(SensorDexRules.REWRITER.rewrite(ByteBuffer.wrap(input)).buffer);
        assertEquals('4', output[5]);
        assertEquals('0', output[6]);
        verifyTablesAndDigests(output);
    }

    private static List<Instruction> calls(MethodImplementation code) {
        List<Instruction> list = new ArrayList<>();
        for (Instruction insn : code.getInstructions()) {
            if (insn instanceof ReferenceInstruction) list.add(insn);
        }
        return list;
    }

    private static MethodReference reference(Instruction call) {
        return (MethodReference) ((ReferenceInstruction) call).getReference();
    }

    private static MethodImplementation code(DexBackedDexFile file) {
        return file.getClasses().iterator().next().getMethods().iterator().next()
                .getImplementation();
    }

    private static int[] registers(Instruction35c i) {
        return new int[]{i.getRegisterCount(), i.getRegisterC(), i.getRegisterD(),
                i.getRegisterE(), i.getRegisterF(), i.getRegisterG()};
    }

    private static ImmutableMethodReference ref(String name, String result, String... params) {
        return new ImmutableMethodReference(MANAGER, name, List.of(params), result);
    }

    private static byte[] fixture(boolean sites, boolean unusedRef) throws Exception {
        String owner = "Lfixture/Calls;";
        List<Instruction> code = new ArrayList<>();
        if (sites) {
            code.add(new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 4, 0, 1, 2, 3, 0,
                    ref("registerListener", "Z", LISTENER, SENSOR, "I")));
            code.add(new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 5, 0, 1, 2, 3, 4,
                    ref("registerListener", "Z", LISTENER, SENSOR, "I", "I")));
            code.add(new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 5, 0, 1, 2, 3, 5,
                    ref("registerListener", "Z", LISTENER, SENSOR, "I", HANDLER)));
            code.add(new ImmutableInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, 0, 6,
                    ref("registerListener", "Z", LISTENER, SENSOR, "I", "I", HANDLER)));
            code.add(new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 1, 0, 0, 0,
                    ref("unregisterListener", "V", LISTENER)));
            code.add(new ImmutableInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, 0, 3,
                    ref("unregisterListener", "V", LISTENER, SENSOR)));
        }
        code.add(new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 3, 0, 0, 0,
                ref("getDefaultSensor", SENSOR, "I")));
        code.add(new ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 3, 0, 6, 3, 0, 0,
                ref("registerListener", "Z", LEGACY, "I")));
        code.add(new ImmutableInstruction10x(Opcode.RETURN_VOID));
        List<ImmutableMethodParameter> parameters = new ArrayList<>();
        for (String type : List.of(MANAGER, LISTENER, SENSOR, "I", "I", HANDLER, LEGACY)) {
            parameters.add(new ImmutableMethodParameter(type, Set.of(), null));
        }
        ImmutableMethod method = new ImmutableMethod(owner, "check", parameters, "V", 0x9,
                Set.of(), Set.of(), new ImmutableMethodImplementation(7, code, List.of(), List.of()));
        DexPool pool = new DexPool(Opcodes.forDexVersion(39));
        pool.internClass(new ImmutableClassDef(owner, 0x1, "Ljava/lang/Object;", List.of(),
                "探针😀.java", Set.of(), List.of(), List.of(method)));
        if (unusedRef) pool.methodSection.intern(ref("unregisterListener", "V", LISTENER));
        MemoryDataStore data = new MemoryDataStore();
        pool.writeTo(data);
        return data.getData();
    }

    private static byte[] read(ByteBuffer input) {
        ByteBuffer view = input.duplicate();
        byte[] bytes = new byte[view.remaining()];
        view.get(bytes);
        return bytes;
    }

    /** Independent little-endian checks, not the writer's view of its own intern tables. */
    private static void verifyTablesAndDigests(byte[] bytes) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(bytes.length, b.getInt(32));
        assertEquals(0x70, b.getInt(36));
        assertEquals(0x12345678, b.getInt(40));
        byte[] signature = MessageDigest.getInstance("SHA-1")
                .digest(Arrays.copyOfRange(bytes, 32, bytes.length));
        assertArrayEquals(signature, Arrays.copyOfRange(bytes, 12, 32));
        Adler32 sum = new Adler32();
        sum.update(bytes, 12, bytes.length - 12);
        assertEquals((int) sum.getValue(), b.getInt(8));

        int data = b.getInt(108), map = b.getInt(52);
        assertEquals(bytes.length, data + b.getInt(104));
        assertTrue(data <= map && (map & 3) == 0);
        int items = b.getInt(map);
        assertTrue(map + 4L + 12L * items <= bytes.length);
        int lastOffset = -1;
        Set<Integer> sectionTypes = new HashSet<>();
        for (int i = 0; i < items; i++) {
            int item = map + 4 + 12 * i;
            int tag = b.getShort(item) & 0xffff;
            assertTrue(sectionTypes.add(tag));
            assertEquals(0, b.getShort(item + 2));
            int count = b.getInt(item + 4), off = b.getInt(item + 8);
            assertTrue(count > 0 && off > lastOffset && off < bytes.length);
            if (tag >= 1 && tag <= 6) {
                assertEquals(b.getInt(48 + 8 * tag), count);
                assertEquals(b.getInt(52 + 8 * tag), off);
                assertTrue((off & 3) == 0 && off < data);
            }
            lastOffset = off;
        }

        int strings = b.getInt(56), stringIds = b.getInt(60);
        String last = null;
        for (int i = 0; i < strings; i++) {
            int p = b.getInt(stringIds + 4 * i);
            assertTrue(p >= data && p < bytes.length);
            int units = 0, shift = 0, next;
            do {
                assertTrue(shift < 32);
                next = bytes[p++] & 0xff;
                units |= (next & 127) << shift;
                shift += 7;
            } while ((next & 128) != 0);
            int end = p;
            while (bytes[end] != 0) end++;
            byte[] utf = new byte[end - p + 2]; // DataInputStream reads Java's MUTF-8.
            utf[0] = (byte) ((end - p) >>> 8);
            utf[1] = (byte) (end - p);
            System.arraycopy(bytes, p, utf, 2, end - p);
            String value = new DataInputStream(new ByteArrayInputStream(utf)).readUTF();
            assertEquals(units, value.length());
            if (last != null) assertTrue(last.compareTo(value) < 0);
            last = value;
        }

        int types = b.getInt(64), typeIds = b.getInt(68), lastString = -1;
        for (int i = 0; i < types; i++) {
            int idx = b.getInt(typeIds + 4 * i);
            assertTrue(idx > lastString && idx < strings);
            lastString = idx;
        }
        int protos = b.getInt(72), protoIds = b.getInt(76);
        int[] previous = null;
        for (int i = 0; i < protos; i++) {
            int p = protoIds + 12 * i, ret = b.getInt(p + 4), params = b.getInt(p + 8);
            assertTrue(b.getInt(p) >= 0 && b.getInt(p) < strings && ret >= 0 && ret < types);
            if (params != 0) assertTrue(params >= data && (params & 3) == 0);
            int argc = params == 0 ? 0 : b.getInt(params);
            assertTrue(argc >= 0 && (params == 0 || params + 4L + 2L * argc <= bytes.length));
            int[] key = new int[argc + 1];
            key[0] = ret;
            for (int j = 0; j < argc; j++) {
                key[j + 1] = b.getShort(params + 4 + 2 * j) & 0xffff;
                assertTrue(key[j + 1] < types);
            }
            if (previous != null) assertTrue(Arrays.compare(previous, key) < 0);
            previous = key;
        }
        previous = null;
        int methods = b.getInt(88), methodIds = b.getInt(92);
        for (int i = 0; i < methods; i++) {
            int p = methodIds + 8 * i;
            int[] key = {b.getShort(p) & 0xffff, b.getInt(p + 4), b.getShort(p + 2) & 0xffff};
            assertTrue(key[0] < types && key[1] >= 0 && key[1] < strings && key[2] < protos);
            if (previous != null) assertTrue(Arrays.compare(previous, key) < 0);
            previous = key;
        }
    }
}

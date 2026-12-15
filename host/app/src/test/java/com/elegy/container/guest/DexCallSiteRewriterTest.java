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
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference;
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.lang.invoke.MethodType;
import java.lang.reflect.Modifier;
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

    @Test public void allAdapterPassesComposeWithVerifierCompatibleBridgeSignatures()
            throws Exception {
        String audio = "Landroid/media/AudioRecord;";
        String builder = "Landroid/media/AudioRecord$Builder;";
        String recorder = "Landroid/media/MediaRecorder;";
        String buffer = "Ljava/nio/ByteBuffer;";
        String audioFixture = "Lfixture/AudioCalls;";
        List<MethodReference> targets = List.of(
                media(builder, "build", audio),
                media(audio, "startRecording", "V"),
                media(audio, "startRecording", "V", "Landroid/media/MediaSyncEvent;"),
                media(audio, "stop", "V"), media(audio, "release", "V"),
                media(audio, "getRecordingState", "I"), media(audio, "getState", "I"),
                media(audio, "getBufferSizeInFrames", "I"),
                media(audio, "read", "I", "[S", "I", "I"),
                media(audio, "read", "I", "[B", "I", "I"),
                media(audio, "read", "I", "[S", "I", "I", "I"),
                media(audio, "read", "I", "[B", "I", "I", "I"),
                media(audio, "read", "I", "[F", "I", "I", "I"),
                media(audio, "read", "I", buffer, "I"), media(audio, "read", "I", buffer, "I", "I"),
                media(recorder, "setAudioSource", "V", "I"), media(recorder, "setOutputFormat", "V", "I"),
                media(recorder, "setAudioEncoder", "V", "I"),
                media(recorder, "setAudioSamplingRate", "V", "I"), media(recorder, "setAudioChannels", "V", "I"),
                media(recorder, "setAudioEncodingBitRate", "V", "I"),
                media(recorder, "setOutputFile", "V", "Ljava/lang/String;"),
                media(recorder, "setOutputFile", "V", "Ljava/io/File;"),
                media(recorder, "setOutputFile", "V", "Ljava/io/FileDescriptor;"),
                media(recorder, "prepare", "V"), media(recorder, "start", "V"),
                media(recorder, "stop", "V"), media(recorder, "reset", "V"),
                media(recorder, "release", "V"));
        List<BridgeCall> calls = new ArrayList<>();
        for (MethodReference ref : targets) {
            calls.add(new BridgeCall(ref, Opcode.INVOKE_VIRTUAL, AudioDexRules.BRIDGE_CLASS));
        }
        String cameraFixture = "Lfixture/CameraCalls;";
        ClassLoader loader = getClass().getClassLoader();
        Class<?> cameraBridge = Class.forName(CameraDexRules.BRIDGE_CLASS, false, loader);
        for (var method : cameraBridge.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers())) continue;
            List<Class<?>> params = new ArrayList<>(List.of(method.getParameterTypes()));
            boolean staticCall = switch (method.getName()) {
                case "open", "getNumberOfCameras", "getCameraInfo" -> true;
                default -> false;
            };
            Class<?> owner = staticCall ? android.hardware.Camera.class : params.remove(0);
            var platform = owner.getMethod(method.getName(), params.toArray(Class<?>[]::new));
            assertEquals(method.getReturnType(), platform.getReturnType());
            assertEquals(staticCall, Modifier.isStatic(platform.getModifiers()));
            MethodReference ref = new ImmutableMethodReference(owner.descriptorString(),
                    method.getName(), params.stream().map(Class::descriptorString).toList(),
                    method.getReturnType().descriptorString());
            Opcode opcode = staticCall ? Opcode.INVOKE_STATIC
                    : owner.isInterface() ? Opcode.INVOKE_INTERFACE : Opcode.INVOKE_VIRTUAL;
            calls.add(new BridgeCall(ref, opcode, CameraDexRules.BRIDGE_CLASS));
        }
        assertEquals(32, calls.size() - targets.size());
        calls.add(new BridgeCall(media("Landroidx/core/content/PermissionChecker;",
                "checkSelfPermission", "I", "Landroid/content/Context;", "Ljava/lang/String;"),
                Opcode.INVOKE_STATIC, StorageDexRules.BRIDGE_CLASS));
        DexPool pool = new DexPool(Opcodes.forDexVersion(39));
        new DexBackedDexFile(null, fixture(true, false)).getClasses().forEach(pool::internClass);
        List<ImmutableMethod> methods = new ArrayList<>();
        List<ImmutableMethod> cameraMethods = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            BridgeCall call = calls.get(i);
            MethodReference target = call.source();
            List<CharSequence> args = call.operands();
            List<Instruction> code = new ArrayList<>();
            boolean range = call.range(i);
            Opcode rangeOpcode = switch (call.opcode()) {
                case INVOKE_STATIC -> Opcode.INVOKE_STATIC_RANGE;
                case INVOKE_INTERFACE -> Opcode.INVOKE_INTERFACE_RANGE;
                default -> Opcode.INVOKE_VIRTUAL_RANGE;
            };
            code.add(range ? new ImmutableInstruction3rc(rangeOpcode, 1, args.size(), target)
                    : new ImmutableInstruction35c(call.opcode(), args.size(), args.size() == 0 ? 0 : 1,
                            2, 3, 4, 5, target));
            if (!"V".equals(target.getReturnType())) {
                code.add(new ImmutableInstruction11x(resultOpcode(target), 0));
            }
            code.add(new ImmutableInstruction10x(Opcode.RETURN_VOID));
            boolean camera = CameraDexRules.BRIDGE_CLASS.equals(call.bridge());
            (camera ? cameraMethods : methods).add(fixtureMethod(
                    camera ? cameraFixture : audioFixture, "call" + i, args, code));
        }
        MethodReference constructor = media(audio, "<init>", "V", "I", "I", "I", "I", "I");
        methods.add(fixtureMethod(audioFixture, "legacy", constructor.getParameterTypes(), List.of(
                new ImmutableInstruction21c(Opcode.NEW_INSTANCE, 0, new ImmutableTypeReference(audio)),
                new ImmutableInstruction3rc(Opcode.INVOKE_DIRECT_RANGE, 0, 6, constructor),
                new ImmutableInstruction10x(Opcode.RETURN_VOID))));
        pool.internClass(new ImmutableClassDef(audioFixture, 1, "Ljava/lang/Object;", List.of(),
                "Audio.java", Set.of(), List.of(), methods));
        pool.internClass(new ImmutableClassDef(cameraFixture, 1, "Ljava/lang/Object;", List.of(),
                "Camera.java", Set.of(), List.of(), cameraMethods));
        String policyIdentityFixture = "Lfixture/PolicyIdentity;";
        List<BridgeCall> newCalls = policyIdentityCalls(policyIdentityFixture);
        List<ImmutableMethod> policyIdentityMethods = new ArrayList<>();
        for (int i = 0; i < newCalls.size(); i++) {
            BridgeCall call = newCalls.get(i);
            List<CharSequence> args = call.operands();
            int words = argumentWords(args);
            MethodReference target = call.source();
            List<Instruction> code = new ArrayList<>();
            code.add(new ImmutableInstruction3rc(rangeOpcode(call.opcode()), 2, words, target));
            if (!"V".equals(target.getReturnType())) code.add(new ImmutableInstruction11x(resultOpcode(target), 0));
            code.add(new ImmutableInstruction10x(Opcode.RETURN_VOID));
            var params = args.stream().map(arg -> new ImmutableMethodParameter(arg.toString(), Set.of(), null)).toList();
            policyIdentityMethods.add(new ImmutableMethod(policyIdentityFixture, "case" + i, params, "V",
                    0x9, Set.of(), Set.of(), new ImmutableMethodImplementation(2 + words, code, List.of(), List.of())));
        }
        policyIdentityMethods.add(new ImmutableMethod(policyIdentityFixture, "internal", List.of(), "V",
                0x2, Set.of(), Set.of(), new ImmutableMethodImplementation(1,
                        List.of(new ImmutableInstruction10x(Opcode.RETURN_VOID)), List.of(), List.of())));
        pool.internClass(new ImmutableClassDef(policyIdentityFixture, 1, "Ljava/lang/Object;",
                List.of(), "PolicyIdentity.java", Set.of(), List.of(), policyIdentityMethods));
        DexCallSiteRewriter policy = PolicyDexRules.create(
                "policyMethod=static,fixture.Calculator,convert,void,long[];"
                + "policyMethod=interface,fixture.CalculatorApi,display,java.lang.String,int;"
                + "policyMethod=direct,fixture.PolicyIdentity,internal,void", true);
        MemoryDataStore data = new MemoryDataStore();
        pool.writeTo(data);
        ByteBuffer original = ByteBuffer.wrap(data.getData());
        ByteBuffer adapted = original;
        for (GuestDexAdapters.Adapter adapter : GuestDexAdapters.ADAPTERS) {
            DexCallSiteRewriter pass = adapter.name().equals("policy") ? policy : adapter.rewriter();
            DexCallSiteRewriter.Result result = pass.rewrite(adapted);
            assertEquals(switch (adapter.name()) {
                case "sensor" -> 6;
                case "storage" -> 1;
                case "audio" -> targets.size();
                case "camera" -> cameraMethods.size();
                case "policy" -> 6;
                case "identity" -> 4;
                default -> throw new AssertionError(adapter.name());
            }, result.sites);
            adapted = result.buffer;
        }
        byte[] output = read(adapted);
        verifyTablesAndDigests(output);
        DexBackedDexFile dex = new DexBackedDexFile(null, output);
        assertTrue(dex.getTypeSection().contains(BRIDGE));

        for (var cls : dex.getClasses()) {
            if (!audioFixture.equals(cls.getType()) && !cameraFixture.equals(cls.getType())) continue;
            for (var method : cls.getMethods()) {
                MethodImplementation code = method.getImplementation();
                List<Instruction> ops = new ArrayList<>();
                code.getInstructions().forEach(ops::add);
                if (method.getName().equals("legacy")) {
                    assertEquals(Opcode.NEW_INSTANCE, ops.get(0).getOpcode());
                    assertEquals(Opcode.INVOKE_DIRECT_RANGE, ops.get(1).getOpcode());
                    assertEquals(constructor, reference(ops.get(1)));
                    continue;
                }
                int i = Integer.parseInt(method.getName().substring(4));
                BridgeCall expected = calls.get(i);
                MethodReference source = expected.source();
                Class<?> bridge = Class.forName(expected.bridge(), false, loader);
                Instruction call = ops.get(0);
                MethodReference target = reference(call);
                assertEquals(bridge.descriptorString(), target.getDefiningClass());
                assertEquals(source.getName(), target.getName());
                assertEquals(source.getReturnType(), target.getReturnType());
                List<CharSequence> params = expected.operands();
                assertEquals(params, target.getParameterTypes());
                assertEquals(1 + params.size(), code.getRegisterCount());
                assertEquals(3, call.getCodeUnits());
                if (expected.range(i)) {
                    assertEquals(Opcode.INVOKE_STATIC_RANGE, call.getOpcode());
                    assertEquals(1, ((Instruction3rc) call).getStartRegister());
                    assertEquals(params.size(), ((Instruction3rc) call).getRegisterCount());
                } else {
                    assertEquals(Opcode.INVOKE_STATIC, call.getOpcode());
                    int[] operands = registers((Instruction35c) call);
                    assertEquals(params.size(), operands[0]);
                    for (int r = 1; r <= params.size(); r++) assertEquals(r, operands[r]);
                }
                assertEquals(resultOpcode(target), ops.get(1).getOpcode());
                String descriptor = "(" + String.join("", params) + ")" + target.getReturnType();
                MethodType type = MethodType.fromMethodDescriptorString(descriptor, loader);
                var javaMethod = bridge.getDeclaredMethod(target.getName(), type.parameterArray());
                assertEquals(type.returnType(), javaMethod.getReturnType());
                assertTrue(Modifier.isPublic(javaMethod.getModifiers()) && Modifier.isStatic(javaMethod.getModifiers()));
            }
        }
        verifyPolicyIdentityCalls(dex, policyIdentityFixture, newCalls, loader);
        for (GuestDexAdapters.Adapter adapter : GuestDexAdapters.ADAPTERS) {
            DexCallSiteRewriter pass = adapter.name().equals("policy") ? policy : adapter.rewriter();
            assertSame(adapted, pass.rewrite(adapted).buffer);
        }
    }

    @Test public void mediaDrmIdIsStableAndSeparatesPackagesAndContainers() throws Exception {
        byte[] seed = new byte[32];
        byte[] otherSeed = seed.clone();
        otherSeed[0] = 1;
        byte[] id = GuestIdentityBridge.deriveId(seed, "fixture.one");
        assertEquals(32, id.length);
        assertArrayEquals(id, GuestIdentityBridge.deriveId(seed.clone(), "fixture.one"));
        assertFalse(Arrays.equals(id, GuestIdentityBridge.deriveId(seed, "fixture.two")));
        assertFalse(Arrays.equals(id, GuestIdentityBridge.deriveId(otherSeed, "fixture.one")));
    }

    private static List<BridgeCall> policyIdentityCalls(String caller) {
        String string = "Ljava/lang/String;";
        String object = "Ljava/lang/Object;";
        String props = "Landroid/os/SystemProperties;";
        String drm = "Landroid/media/MediaDrm;";
        return List.of(
                policyCall("Lcom/elegy/guestapp/PolicyIdentityCallSite$Fare;", "price", "J", Opcode.INVOKE_VIRTUAL, "J", "I"),
                policyCall(caller, "internal", "V", Opcode.INVOKE_DIRECT),
                policyCall("Lfixture/Calculator;", "convert", "V", Opcode.INVOKE_STATIC, "[J"),
                policyCall("Lfixture/CalculatorApi;", "display", string, Opcode.INVOKE_INTERFACE, "I"),
                policyCall("Landroid/location/Geocoder;", "getFromLocation", "Ljava/util/List;",
                        Opcode.INVOKE_VIRTUAL, "D", "D", "I"),
                policyCall("Ljava/lang/reflect/Method;", "invoke", object, Opcode.INVOKE_VIRTUAL, object, "[" + object),
                identityCall(props, "get", string, Opcode.INVOKE_STATIC, string),
                identityCall(props, "get", string, Opcode.INVOKE_STATIC, string, string),
                identityCall(drm, "getPropertyByteArray", "[B", Opcode.INVOKE_VIRTUAL, string),
                identityCall(drm, "getPropertyString", string, Opcode.INVOKE_VIRTUAL, string));
    }

    private static BridgeCall policyCall(String owner, String name, String result, Opcode opcode, String... params) {
        return new BridgeCall(new ImmutableMethodReference(owner, name, List.of(params), result),
                opcode, PolicyDexRules.BRIDGE_CLASS);
    }

    private static BridgeCall identityCall(String owner, String name, String result, Opcode opcode, String... params) {
        return new BridgeCall(new ImmutableMethodReference(owner, name, List.of(params), result),
                opcode, RuntimeIdentityDexRules.BRIDGE_CLASS);
    }

    private static Opcode rangeOpcode(Opcode opcode) {
        return switch (opcode) {
            case INVOKE_STATIC -> Opcode.INVOKE_STATIC_RANGE;
            case INVOKE_INTERFACE -> Opcode.INVOKE_INTERFACE_RANGE;
            case INVOKE_DIRECT -> Opcode.INVOKE_DIRECT_RANGE;
            default -> Opcode.INVOKE_VIRTUAL_RANGE;
        };
    }

    private static int argumentWords(List<? extends CharSequence> args) {
        return args.stream().mapToInt(type -> type.equals("J") || type.equals("D") ? 2 : 1).sum();
    }

    private static void verifyPolicyIdentityCalls(DexBackedDexFile dex, String owner, List<BridgeCall> calls,
                                                  ClassLoader loader) throws Exception {
        var cls = dex.getClasses().stream().filter(c -> c.getType().equals(owner)).findFirst().orElseThrow();
        List<com.android.tools.smali.dexlib2.iface.Method> methods = new ArrayList<>();
        cls.getMethods().forEach(methods::add);
        for (var method : methods) {
            if (!method.getName().startsWith("case")) continue;
            BridgeCall expected = calls.get(Integer.parseInt(method.getName().substring(4)));
            var site = (Instruction3rc) method.getImplementation().getInstructions().iterator().next();
            MethodReference target = reference(site);
            assertEquals(Opcode.INVOKE_STATIC_RANGE, site.getOpcode());
            assertEquals(2, site.getStartRegister());
            assertEquals(argumentWords(expected.operands()), site.getRegisterCount());
            assertEquals(expected.operands(), target.getParameterTypes());
            assertEquals(expected.source().getReturnType(), target.getReturnType());
            Class<?> bridge = Class.forName(expected.bridge(), false, loader);
            if (expected.bridge().equals(PolicyDexRules.BRIDGE_CLASS)) {
                assertEquals(owner, target.getDefiningClass());
                var thunk = methods.stream().filter(target::equals).findFirst().orElseThrow();
                assertTrue(PolicyDexRules.isThunk(thunk));
                Instruction fallback = null;
                for (Instruction insn : thunk.getImplementation().getInstructions()) {
                    if (insn instanceof ReferenceInstruction ref && expected.source().equals(ref.getReference())) {
                        fallback = insn;
                    }
                    if (insn instanceof ReferenceInstruction ref && ref.getReference() instanceof MethodReference m
                            && bridge.descriptorString().equals(m.getDefiningClass())) {
                        assertBridgeSignature(bridge, m, loader);
                    }
                }
                assertNotNull(fallback);
                assertEquals(rangeOpcode(expected.opcode()), fallback.getOpcode());
                assertEquals(site.getRegisterCount(), ((Instruction3rc) fallback).getRegisterCount());
            } else {
                assertEquals(bridge.descriptorString(), target.getDefiningClass());
                assertBridgeSignature(bridge, target, loader);
            }
        }
    }

    private static void assertBridgeSignature(Class<?> bridge, MethodReference target, ClassLoader loader)
            throws Exception {
        String descriptor = "(" + String.join("", target.getParameterTypes()) + ")" + target.getReturnType();
        MethodType type = MethodType.fromMethodDescriptorString(descriptor, loader);
        var javaMethod = bridge.getDeclaredMethod(target.getName(), type.parameterArray());
        assertEquals(type.returnType(), javaMethod.getReturnType());
        assertTrue(Modifier.isPublic(javaMethod.getModifiers()) && Modifier.isStatic(javaMethod.getModifiers()));
    }

    private record BridgeCall(MethodReference source, Opcode opcode, String bridge) {
        List<CharSequence> operands() {
            List<CharSequence> types = new ArrayList<>();
            if (opcode != Opcode.INVOKE_STATIC) types.add(source.getDefiningClass());
            types.addAll(source.getParameterTypes());
            return types;
        }

        boolean range(int index) {
            // Both DEX forms for indexed Camera.open and interface close are significant.
            if (opcode == Opcode.INVOKE_INTERFACE
                    || (opcode == Opcode.INVOKE_STATIC && !source.getParameterTypes().isEmpty())) return true;
            return opcode != Opcode.INVOKE_STATIC && (index & 1) != 0;
        }
    }

    private static Opcode resultOpcode(MethodReference method) {
        return switch (method.getReturnType()) {
            case "V" -> Opcode.RETURN_VOID;
            case "I", "Z" -> Opcode.MOVE_RESULT;
            default -> Opcode.MOVE_RESULT_OBJECT;
        };
    }

    private static MethodReference media(String owner, String name, String result, String... params) {
        return new ImmutableMethodReference(owner, name, List.of(params), result);
    }

    private static ImmutableMethod fixtureMethod(String owner, String name, List<? extends CharSequence> args,
            List<Instruction> code) {
        List<ImmutableMethodParameter> params = new ArrayList<>();
        for (CharSequence type : args) {
            params.add(new ImmutableMethodParameter(type.toString(), Set.of(), null));
        }
        return new ImmutableMethod(owner, name, params, "V", 0x9, Set.of(), Set.of(),
                new ImmutableMethodImplementation(args.size() + 1, code, List.of(), List.of()));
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

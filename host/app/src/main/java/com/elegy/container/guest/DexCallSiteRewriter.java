package com.elegy.container.guest;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction35c;
import com.android.tools.smali.dexlib2.iface.instruction.formats.Instruction3rc;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.rewriter.DexRewriter;
import com.android.tools.smali.dexlib2.rewriter.Rewriter;
import com.android.tools.smali.dexlib2.rewriter.RewriterModule;
import com.android.tools.smali.dexlib2.rewriter.Rewriters;
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Same-width invoke adaptation. One logical APK DEX in, one logical DEX out. */
final class DexCallSiteRewriter {
    private final Map<MethodReference, Rule> redirects;
    private final Set<String> owners;
    private final boolean generatesThunks;

    DexCallSiteRewriter(List<Rule> rules) {
        Map<MethodReference, Rule> methods = new HashMap<>();
        Set<String> types = new HashSet<>();
        for (Rule rule : rules) {
            if (methods.put(rule.source, rule) != null) {
                throw new IllegalArgumentException("duplicate DEX invoke rule " + rule.source);
            }
            types.add(rule.source.getDefiningClass());
        }
        redirects = Map.copyOf(methods);
        owners = Set.copyOf(types);
        generatesThunks = rules.stream().anyMatch(rule -> rule.target == null);
    }

    static final class Rule {
        final MethodReference source;
        private final MethodReference target;
        final Opcode opcode;

        Rule(String owner, String name, List<String> parameters, String result,
                String bridge, String bridgeName) {
            this(owner, name, parameters, result, bridge, bridgeName, Opcode.INVOKE_VIRTUAL);
        }

        Rule(String owner, String name, List<String> parameters, String result,
                String bridge, String bridgeName, Opcode opcode) {
            this.opcode = opcode;
            // Keep the receiver in the first operand for instance calls.
            if (!owner.matches("L[!-~]{1,125};")) {
                throw new IllegalArgumentException("source owner must be a short ASCII descriptor");
            }
            source = new ImmutableMethodReference(owner, name, parameters, result);
            List<String> staticParams = new ArrayList<>(parameters.size() + 1);
            if (opcode != Opcode.INVOKE_STATIC) staticParams.add(owner);
            staticParams.addAll(parameters);
            target = bridge == null ? null
                    : new ImmutableMethodReference(bridge, bridgeName, staticParams, result);
        }
    }

    static final class Result {
        final ByteBuffer buffer;
        final int sites;
        final int unsupportedVersion;

        Result(ByteBuffer buffer, int sites, int unsupportedVersion) {
            this.buffer = buffer;
            this.sites = sites;
            this.unsupportedVersion = unsupportedVersion;
        }
    }

    Result rewrite(ByteBuffer input) throws IOException {
        ByteBuffer view = input.slice();
        int version = DexCallSiteScanner.version(view);
        if (version != 35 && version != 37 && version != 38 && version != 39 && version != 40) {
            // 041 is an experimental multi-DEX container, not a standalone APK DEX.
            return new Result(input, 0, version);
        }
        if (!DexCallSiteScanner.referencesOwner(view, owners)) return new Result(input, 0, 0);
        byte[] bytes = new byte[view.remaining()];
        view.get(bytes);
        // 040 only extends identifier characters. dexlib2 3.0.3 parses the same
        // layout/opcodes as 039, and we restore the input magic on written output.
        if (version == 40) {
            bytes[5] = '3';
            bytes[6] = '9';
        }
        DexBackedDexFile source = new DexBackedDexFile(null, bytes);
        boolean candidate = false;
        for (MethodReference ref : source.getMethodSection()) {
            if (redirects.containsKey(ref)) {
                candidate = true;
                break;
            }
        }
        if (!candidate) return new Result(input, 0, 0);

        int sites = 0;
        Set<String> affected = new HashSet<>();
        for (ClassDef cls : source.getClasses()) {
            int previous = sites;
            for (Method method : cls.getMethods()) {
                if (generatesThunks && PolicyDexRules.isThunk(method)) continue;
                MethodImplementation code = method.getImplementation();
                if (code == null) continue;
                for (Instruction insn : code.getInstructions()) {
                    if (rule(insn) != null) sites++;
                }
            }
            if (sites != previous) affected.add(cls.getType());
        }
        if (sites == 0) return new Result(input, 0, 0);

        DexPool pool = new DexPool(source.getOpcodes());
        for (ClassDef cls : source.getClasses()) {
            pool.internClass(affected.contains(cls.getType()) ? rewriteClass(cls) : cls);
        }
        if (pool.hasOverflowed() || pool.typeSection.getItemCount() > 0xffff
                || pool.protoSection.getItemCount() > 0xffff) {
            throw new IOException("DEX invoke adaptation exceeds id limits");
        }
        MemoryDataStore data = new MemoryDataStore();
        pool.writeTo(data);
        byte[] output = data.getBuffer();
        if (version == 40) {
            // Neither the SHA-1 (offset 32 onwards) nor Adler32 (offset 12 onwards) covers the magic.
            output[5] = '4';
            output[6] = '0';
        }
        ByteBuffer rewritten = ByteBuffer.allocateDirect(data.getSize());
        rewritten.put(output, 0, data.getSize()).flip();
        return new Result(rewritten, sites, 0);
    }

    private ClassDef rewriteClass(ClassDef cls) {
        Map<Rule, Method> thunks = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        DexRewriter rewriter = new DexRewriter(new RewriterModule() {
            @Override public Rewriter<Instruction> getInstructionRewriter(Rewriters unused) {
                return insn -> {
                    Rule rule = rule(insn);
                    if (rule == null) return insn;
                    MethodReference target = rule.target;
                    if (target == null) {
                        target = thunks.computeIfAbsent(rule,
                                key -> PolicyDexRules.thunk(cls, names, key));
                    }
                    return rewriteInstruction(insn, target);
                };
            }
        });
        if (!generatesThunks) {
            return rewriter.getClassDefRewriter().rewrite(cls);
        }
        for (Method method : cls.getMethods()) names.add(method.getName());
        List<Method> methods = new ArrayList<>();
        for (Method method : cls.getMethods()) {
            // Materialize the lazy instruction rewrite before appending newly generated methods.
            methods.add(PolicyDexRules.isThunk(method) ? method
                    : ImmutableMethod.of(rewriter.getMethodRewriter().rewrite(method)));
        }
        methods.addAll(thunks.values());
        return new ImmutableClassDef(cls.getType(), cls.getAccessFlags(), cls.getSuperclass(),
                cls.getInterfaces(), cls.getSourceFile(), cls.getAnnotations(), cls.getFields(), methods);
    }

    private Rule rule(Instruction insn) {
        Opcode opcode = switch (insn.getOpcode()) {
            case INVOKE_VIRTUAL, INVOKE_VIRTUAL_RANGE -> Opcode.INVOKE_VIRTUAL;
            case INVOKE_STATIC, INVOKE_STATIC_RANGE -> Opcode.INVOKE_STATIC;
            case INVOKE_INTERFACE, INVOKE_INTERFACE_RANGE -> Opcode.INVOKE_INTERFACE;
            case INVOKE_DIRECT, INVOKE_DIRECT_RANGE -> Opcode.INVOKE_DIRECT;
            default -> null;
        };
        if (opcode == null) return null;
        var reference = ((ReferenceInstruction) insn).getReference();
        Rule rule = redirects.get(reference);
        return rule != null && rule.opcode == opcode ? rule : null;
    }

    private static Instruction rewriteInstruction(Instruction insn, MethodReference target) {
        if (insn instanceof Instruction35c call) {
            return new ImmutableInstruction35c(Opcode.INVOKE_STATIC, call.getRegisterCount(),
                    call.getRegisterC(), call.getRegisterD(), call.getRegisterE(),
                    call.getRegisterF(), call.getRegisterG(), target);
        }
        Instruction3rc call = (Instruction3rc) insn;
        return new ImmutableInstruction3rc(Opcode.INVOKE_STATIC_RANGE, call.getStartRegister(),
                call.getRegisterCount(), target);
    }
}

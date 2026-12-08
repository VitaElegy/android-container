package com.elegy.container.guest;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.formatter.DexFormatter;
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
import com.android.tools.smali.dexlib2.writer.io.FileDataStore;
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Same-width invoke adaptation. One logical APK DEX in, one logical DEX out. */
final class DexCallSiteRewriter {
    private final Map<MethodReference, Rule> redirects;
    private final Map<Rule, String> ruleTags;
    private final Set<String> owners;
    private final boolean generatesThunks;

    DexCallSiteRewriter(List<Rule> rules) {
        this(rules, Collections.emptyMap());
    }

    DexCallSiteRewriter(List<Rule> rules, Map<Rule, String> tags) {
        Map<MethodReference, Rule> methods = new HashMap<>();
        Set<String> types = new HashSet<>();
        for (Rule rule : rules) {
            if (methods.put(rule.source, rule) != null) {
                throw new IllegalArgumentException("duplicate DEX invoke rule " + rule.source);
            }
            types.add(rule.source.getDefiningClass());
        }
        redirects = Map.copyOf(methods);
        ruleTags = tags == null || tags.isEmpty() ? Collections.emptyMap() : Map.copyOf(tags);
        owners = Set.copyOf(types);
        generatesThunks = rules.stream().anyMatch(rule -> rule.target == null);
    }

    List<Rule> rules() {
        return List.copyOf(redirects.values());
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

        String cacheIdentity() {
            DexFormatter formatter = DexFormatter.INSTANCE;
            return formatter.getMethodDescriptor(source) + "\n" + opcode.name() + "\n"
                    + (target == null ? "caller-local-thunk" : formatter.getMethodDescriptor(target));
        }
    }

    static final class Result {
        final ByteBuffer buffer;
        final int sites;
        final int unsupportedVersion;
        final boolean overflowed;
        final Map<String, Integer> sitesByTag;

        Result(ByteBuffer buffer, int sites, int unsupportedVersion) {
            this(buffer, sites, unsupportedVersion, false, Collections.emptyMap());
        }

        Result(ByteBuffer buffer, int sites, int unsupportedVersion, boolean overflowed,
               Map<String, Integer> sitesByTag) {
            this.buffer = buffer;
            this.sites = sites;
            this.unsupportedVersion = unsupportedVersion;
            this.overflowed = overflowed;
            this.sitesByTag = sitesByTag;
        }
    }

    Result rewrite(ByteBuffer input) throws IOException {
        return rewrite(input, null);
    }

    Result rewrite(ByteBuffer input, File tempDir) throws IOException {
        if (redirects.isEmpty()) return new Result(input, 0, 0);
        ByteBuffer view = input.slice();
        int version = DexCallSiteScanner.version(view);
        if (!supportsVersion(version)) {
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
        Map<String, Integer> tagCounts = ruleTags.isEmpty() ? Collections.emptyMap() : new HashMap<>();
        Set<String> affected = new HashSet<>();
        for (ClassDef cls : source.getClasses()) {
            int previous = sites;
            for (Method method : cls.getMethods()) {
                if (generatesThunks && PolicyDexRules.isThunk(method)) continue;
                MethodImplementation code = method.getImplementation();
                if (code == null) continue;
                for (Instruction insn : code.getInstructions()) {
                    Rule matched = rule(insn);
                    if (matched != null) {
                        sites++;
                        if (!ruleTags.isEmpty()) {
                            String tag = ruleTags.get(matched);
                            if (tag != null) tagCounts.merge(tag, 1, Integer::sum);
                        }
                    }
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
            return new Result(input, 0, 0, true, Collections.emptyMap());
        }
        // Release source/input references before serializing to minimize peak Dalvik heap.
        source = null;
        bytes = null;
        ByteBuffer rewritten;
        if (tempDir != null) {
            File tmp = File.createTempFile("dex_adapt_", ".dex", tempDir);
            try {
                FileDataStore store = new FileDataStore(tmp);
                try {
                    pool.writeTo(store);
                } finally {
                    store.close();
                }
                pool = null;
                long size = tmp.length();
                if (size <= 0 || size > Integer.MAX_VALUE) {
                    throw new IOException("invalid rewritten DEX size " + size);
                }
                rewritten = ByteBuffer.allocateDirect((int) size);
                try (FileChannel ch = FileChannel.open(tmp.toPath(), StandardOpenOption.READ)) {
                    while (rewritten.hasRemaining()) {
                        if (ch.read(rewritten) < 0) break;
                    }
                }
                if (rewritten.hasRemaining()) {
                    throw new IOException("truncated rewritten DEX");
                }
                if (version == 40) {
                    // Neither the SHA-1 (offset 32 onwards) nor Adler32 (offset 12 onwards) covers the magic.
                    rewritten.put(5, (byte) '4');
                    rewritten.put(6, (byte) '0');
                }
                rewritten.flip();
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } else {
            MemoryDataStore data = new MemoryDataStore();
            pool.writeTo(data);
            pool = null;
            byte[] output = data.getBuffer();
            if (version == 40) {
                output[5] = '4';
                output[6] = '0';
            }
            rewritten = ByteBuffer.allocateDirect(data.getSize());
            rewritten.put(output, 0, data.getSize()).flip();
        }
        return new Result(rewritten, sites, 0, false, tagCounts);
    }

    static boolean supportsVersion(int version) {
        return version == 35 || version == 37 || version == 38 || version == 39 || version == 40;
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

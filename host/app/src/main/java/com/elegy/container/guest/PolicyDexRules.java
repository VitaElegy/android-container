package com.elegy.container.guest;

import static com.android.tools.smali.dexlib2.Opcode.*;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.builder.MethodImplementationBuilder;
import com.android.tools.smali.dexlib2.builder.instruction.*;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class PolicyDexRules {
    static final String BRIDGE_CLASS = "com.elegy.container.guest.GuestPolicyBridge";
    private static final String BRIDGE = "Lcom/elegy/container/guest/GuestPolicyBridge;";
    private static final String DECISION = "Lcom/elegy/container/guest/GuestPolicyBridge$Decision;";
    private static final String OBJECT = "Ljava/lang/Object;";
    private static final String OBJECTS = "[Ljava/lang/Object;";
    private static final String CLASS = "Ljava/lang/Class;";
    private static final String STRING = "Ljava/lang/String;";
    private static final String METHOD = "Ljava/lang/reflect/Method;";
    private static final String GEOCODER = "Landroid/location/Geocoder;";
    private static final String THUNK = "$container$policy";
    private static final DexCallSiteRewriter.Rule REFLECT =
            rule(INVOKE_VIRTUAL, METHOD, "invoke", OBJECT, OBJECT, OBJECTS);
    private static final DexCallSiteRewriter.Rule GEOCODE =
            rule(INVOKE_VIRTUAL, GEOCODER, "getFromLocation", "Ljava/util/List;", "D", "D", "I");
    private static final DexCallSiteRewriter.Rule PROBE = rule(INVOKE_VIRTUAL,
            "Lcom/elegy/guestapp/PolicyIdentityCallSite$Fare;", "price", "J", "J", "I");
    static final String GEOCODE_KEY = key(GEOCODE.source);
    static final String PROBE_KEY = key(PROBE.source);
    static final DexCallSiteRewriter REWRITER = create("", true);

    private PolicyDexRules() {}

    // policyMethod=virtual,com.example.Fare,price,long,long,int (repeat to add more rules).
    static DexCallSiteRewriter create(String payload, boolean probe) {
        Map<String, DexCallSiteRewriter.Rule> rules = new LinkedHashMap<>();
        for (var rule : probe ? List.of(REFLECT, GEOCODE, PROBE) : List.of(REFLECT, GEOCODE)) {
            rules.put(key(rule.source), rule);
        }
        for (String entry : payload.split(";")) {
            if (!entry.startsWith("policyMethod=")) continue;
            String[] fields = entry.substring("policyMethod=".length()).split(",", -1);
            if (fields.length < 4) throw new IllegalArgumentException("invalid policyMethod");
            Opcode opcode = switch (fields[0].trim()) {
                case "static" -> INVOKE_STATIC;
                case "virtual" -> INVOKE_VIRTUAL;
                case "interface" -> INVOKE_INTERFACE;
                case "direct" -> INVOKE_DIRECT;
                default -> throw new IllegalArgumentException("invalid policyMethod invoke kind");
            };
            List<String> params = new ArrayList<>();
            for (int i = 4; i < fields.length; i++) params.add(descriptor(fields[i], false));
            String owner = descriptor(fields[1], false);
            String name = fields[2].trim();
            if (!owner.startsWith("L") || !name.matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*")) {
                throw new IllegalArgumentException("invalid policyMethod owner or name");
            }
            var rule = rule(opcode, owner, name, descriptor(fields[3], true),
                    params.toArray(new String[0]));
            if (rules.putIfAbsent(key(rule.source), rule) != null) {
                throw new IllegalArgumentException("duplicate policyMethod " + key(rule.source));
            }
        }
        return new DexCallSiteRewriter(List.copyOf(rules.values()));
    }

    private static String descriptor(String raw, boolean allowVoid) {
        String name = raw.trim();
        if (name.endsWith("[]")) return "[" + descriptor(name.substring(0, name.length() - 2), false);
        return switch (name) {
            case "boolean" -> "Z";
            case "byte" -> "B";
            case "char" -> "C";
            case "short" -> "S";
            case "int" -> "I";
            case "long" -> "J";
            case "float" -> "F";
            case "double" -> "D";
            case "void" -> {
                if (!allowVoid) throw new IllegalArgumentException("void parameter in policyMethod");
                yield "V";
            }
            default -> {
                if (!name.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) {
                    throw new IllegalArgumentException("invalid policyMethod type");
                }
                yield "L" + name.replace('.', '/') + ";";
            }
        };
    }

    private static DexCallSiteRewriter.Rule rule(Opcode opcode, String owner, String name,
                                                 String result, String... params) {
        return new DexCallSiteRewriter.Rule(owner, name, List.of(params), result, null, null, opcode);
    }

    private static String key(MethodReference method) {
        return method.getDefiningClass() + "->" + method.getName() + "("
                + String.join("", method.getParameterTypes()) + ")" + method.getReturnType();
    }

    static boolean isThunk(Method method) {
        return (method.getAccessFlags() & 0x1008) == 0x1008 && method.getName().startsWith(THUNK);
    }

    static Method thunk(ClassDef caller, Set<String> names, DexCallSiteRewriter.Rule rule) {
        String name = THUNK;
        for (int i = 0; !names.add(name); i++) name = THUNK + "$" + i;
        MethodReference source = rule.source;
        boolean isStatic = rule.opcode == INVOKE_STATIC;
        List<ImmutableMethodParameter> params = new ArrayList<>();
        if (!isStatic) params.add(param(source.getDefiningClass()));
        for (CharSequence type : source.getParameterTypes()) params.add(param(type.toString()));
        int words = params.stream().mapToInt(p -> width(p.getType())).sum();
        // v0-v4 form the bridge argument list, v5-v6 are scratch, and the inputs start at v7.
        int first = 7;
        MethodImplementationBuilder code = new MethodImplementationBuilder(first + words);
        if (!isStatic) {
            code.addInstruction(new BuilderInstruction21t(IF_EQZ, first, code.getLabel("original")));
        }
        code.addInstruction(new BuilderInstruction21c(CONST_CLASS, 0,
                new ImmutableTypeReference(caller.getType())));
        if (rule == REFLECT) {
            code.addInstruction(new BuilderInstruction35c(INVOKE_STATIC, 4, 0, first, first + 1,
                    first + 2, 0, ref(BRIDGE, "dispatchReflection", DECISION, CLASS, METHOD, OBJECT, OBJECTS)));
        } else {
            code.addInstruction(new BuilderInstruction31c(CONST_STRING_JUMBO, 1,
                    new ImmutableStringReference(key(source))));
            if (isStatic) code.addInstruction(new BuilderInstruction11n(CONST_4, 2, 0));
            else code.addInstruction(new BuilderInstruction12x(MOVE_OBJECT, 2, first));
            packArguments(code, source, first + (isStatic ? 0 : 1));
            code.addInstruction(new BuilderInstruction35c(INVOKE_STATIC, 4, 0, 1, 2, 3, 0,
                    ref(BRIDGE, "dispatch", DECISION, CLASS, STRING, OBJECT, OBJECTS)));
        }
        code.addInstruction(new BuilderInstruction11x(MOVE_RESULT_OBJECT, 0));
        code.addInstruction(new BuilderInstruction21t(IF_EQZ, 0, code.getLabel("original")));
        String result = source.getReturnType();
        if (!result.equals("V")) {
            code.addInstruction(new BuilderInstruction35c(INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0,
                    ref(DECISION, "value", OBJECT)));
            code.addInstruction(new BuilderInstruction11x(MOVE_RESULT_OBJECT, 0));
            String cast = wrapper(result);
            code.addInstruction(new BuilderInstruction21c(CHECK_CAST, 0,
                    new ImmutableTypeReference(cast)));
            if (!cast.equals(result)) {
                code.addInstruction(new BuilderInstruction35c(INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0,
                        ref(cast, primitiveName(result) + "Value", result)));
                code.addInstruction(new BuilderInstruction11x(moveResult(result), 0));
            }
        }
        addReturn(code, result);
        code.addLabel("original");
        Opcode range = switch (rule.opcode) {
            case INVOKE_STATIC -> INVOKE_STATIC_RANGE;
            case INVOKE_INTERFACE -> INVOKE_INTERFACE_RANGE;
            case INVOKE_DIRECT -> INVOKE_DIRECT_RANGE;
            default -> INVOKE_VIRTUAL_RANGE;
        };
        code.addInstruction(new BuilderInstruction3rc(range, words == 0 ? 0 : first, words, source));
        if (!result.equals("V")) code.addInstruction(new BuilderInstruction11x(moveResult(result), 0));
        addReturn(code, result);
        int access = 0x1008 | ((caller.getAccessFlags() & 0x200) == 0 ? 0x2 : 0x1);
        return new ImmutableMethod(caller.getType(), name, params, result, access,
                Set.of(), Set.of(), code.getMethodImplementation());
    }

    private static void packArguments(MethodImplementationBuilder code, MethodReference method, int input) {
        var params = method.getParameterTypes();
        code.addInstruction(new BuilderInstruction21s(CONST_16, 4, params.size()));
        code.addInstruction(new BuilderInstruction22c(NEW_ARRAY, 3, 4, new ImmutableTypeReference(OBJECTS)));
        for (int i = 0; i < params.size(); i++) {
            String type = params.get(i).toString();
            int width = width(type);
            if (reference(type)) {
                code.addInstruction(new BuilderInstruction22x(MOVE_OBJECT_FROM16, 5, input));
            } else {
                String box = wrapper(type);
                code.addInstruction(new BuilderInstruction3rc(INVOKE_STATIC_RANGE, input, width,
                        ref(box, "valueOf", box, type)));
                code.addInstruction(new BuilderInstruction11x(MOVE_RESULT_OBJECT, 5));
            }
            code.addInstruction(new BuilderInstruction21s(CONST_16, 4, i));
            code.addInstruction(new BuilderInstruction23x(APUT_OBJECT, 5, 3, 4));
            input += width;
        }
    }

    private static boolean reference(String type) {
        return type.startsWith("L") || type.startsWith("[");
    }

    private static int width(String type) {
        return type.equals("J") || type.equals("D") ? 2 : 1;
    }

    private static String wrapper(String type) {
        if (reference(type)) return type;
        String name = switch (type) {
            case "I" -> "Integer";
            case "C" -> "Character";
            default -> {
                String primitive = primitiveName(type);
                yield Character.toUpperCase(primitive.charAt(0)) + primitive.substring(1);
            }
        };
        return "Ljava/lang/" + name + ";";
    }

    private static String primitiveName(String type) {
        return switch (type) {
            case "Z" -> "boolean";
            case "B" -> "byte";
            case "C" -> "char";
            case "S" -> "short";
            case "I" -> "int";
            case "J" -> "long";
            case "F" -> "float";
            case "D" -> "double";
            default -> throw new IllegalArgumentException("unsupported DEX type " + type);
        };
    }

    private static Opcode moveResult(String type) {
        return reference(type) ? MOVE_RESULT_OBJECT : width(type) == 2 ? MOVE_RESULT_WIDE : MOVE_RESULT;
    }

    private static void addReturn(MethodImplementationBuilder code, String type) {
        if (type.equals("V")) {
            code.addInstruction(new BuilderInstruction10x(RETURN_VOID));
        } else {
            Opcode opcode = reference(type) ? RETURN_OBJECT : width(type) == 2 ? RETURN_WIDE : RETURN;
            code.addInstruction(new BuilderInstruction11x(opcode, 0));
        }
    }

    private static ImmutableMethodParameter param(String type) {
        return new ImmutableMethodParameter(type, Set.of(), null);
    }

    private static ImmutableMethodReference ref(String owner, String name, String result, String... params) {
        return new ImmutableMethodReference(owner, name, List.of(params), result);
    }
}

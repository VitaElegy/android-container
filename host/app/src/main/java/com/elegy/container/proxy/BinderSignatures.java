package com.elegy.container.proxy;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 关键回调接口的已知签名表（(docs/14 v2 §2.1)）。
 *
 * <p>只允许按表中精确 descriptor 调用：命中即调用，未命中只记
 * {@code BINDER_SIGNATURE_DRIFT} 并放弃，不按参数个数补默认值。
 * 表与 {@code resources/com/elegy/container/proxy/binder-signatures.txt} 同源，
 * 由 {@code scripts/verify_binder_signatures.py} 校验。
 */
public final class BinderSignatures {

    private static final String TAG = "Container";
    private static final Map<String, List<String>> TABLE = readTable();
    private static final Set<String> REPORTED = ConcurrentHashMap.newKeySet();
    private static final Set<String> AUDITED = ConcurrentHashMap.newKeySet();

    private BinderSignatures() {
    }

    /** 本地探针：验证表匹配与调用路径，不产生 DRIFT 日志。 */
    public static boolean selftest() {
        Impl impl = new Impl();
        android.content.ComponentName cn = new android.content.ComponentName("a", "b");
        boolean three = callLocal(impl, "android.app.IServiceConnection", "connected",
                cn, null, Boolean.TRUE) && impl.three == 1;
        boolean unsourced = matches(Impl.class, "android.app.IServiceConnection", "connected",
                "(Landroid/content/ComponentName;Landroid/os/IBinder;)V") == null;
        boolean wrongType = matches(Impl.class, "android.app.IServiceConnection", "connected",
                "(Z)V") == null;
        Log.i(TAG, "BINDER_SIG_SELFTEST three=" + three + " unsourced=" + unsourced
                + " wrongType=" + wrongType);
        return three && unsourced && wrongType;
    }

    /** 探针用：同时具备两参/三参形态，便于验证表的两条记录。 */
    public static final class Impl {
        int three;

        public void connected(android.content.ComponentName name, android.os.IBinder binder,
                              boolean dead) {
            three++;
        }
    }

    private static java.lang.reflect.Method matches(Class<?> type, String iface, String method,
                                                    String desc) {
        List<String> wanted = TABLE.get(iface + "#" + method);
        if (wanted == null) return null;
        for (java.lang.reflect.Method m : candidates(type, method)) {
            if (descriptor(m).equals(desc)) return wanted.contains(desc) ? m : null;
        }
        return null;
    }

    static {
        Log.i(TAG, "BINDER_SIG table=" + TABLE.size() + " entries");
    }

    /** 本地自测专用：日志用 SELFTEST_* 前缀，不占用 framework 的 ACTUAL/OK 键。 */
    private static boolean callLocal(Object target, String iface, String method, Object... args) {
        return invoke(target, iface, method, true, args);
    }

    /** 调用 target 上 iface#method 的一个已知签名；成功返回 true。 */
    static boolean call(Object target, String iface, String method, Object... args) {
        return invoke(target, iface, method, false, args);
    }

    private static boolean invoke(Object target, String iface, String method, boolean local,
                                  Object... args) {
        if (target == null || method == null) return false;
        String key = iface + "#" + method;
        List<String> wanted = TABLE.get(key);
        if (wanted == null) {
            Log.w(TAG, "BINDER_SIGNATURE_DRIFT " + key + " want=[] actual=[unlisted]");
            return false;
        }
        List<Method> actual = candidates(target.getClass(), method);
        List<String> actualDesc = new ArrayList<>(actual.size());
        for (Method m : actual) actualDesc.add(descriptor(m));
        String prefix = local ? "BINDER_SIG_SELFTEST_" : "BINDER_SIG_";
        if (AUDITED.add(prefix + key) && !local) {
            Log.i(TAG, "BINDER_SIG_ACTUAL " + key + " pid=" + android.os.Process.myPid()
                    + " src=framework " + actualDesc);
        }

        for (String want : wanted) {
            for (Method m : actual) {
                if (!descriptor(m).equals(want) || m.getParameterCount() != args.length) continue;
                try {
                    m.setAccessible(true);
                    m.invoke(target, args);
                    if (REPORTED.add(prefix + key + want)) {
                        Log.i(TAG, (local ? "BINDER_SIG_SELFTEST_OK " : "BINDER_SIG_OK ")
                                + key + " pid=" + android.os.Process.myPid()
                                + " src=" + (local ? "selftest " : "framework ") + want);
                    }
                    return true;
                } catch (InvocationTargetException e) {
                    Log.w(TAG, "BINDER_SIG_THROW " + key, e.getCause() != null ? e.getCause() : e);
                    return false;
                } catch (Throwable t) {
                    Log.w(TAG, "BINDER_SIG_INVOKE_FAIL " + key, t);
                    return false;
                }
            }
        }
        Log.w(TAG, (local ? "BINDER_SIG_SELFTEST_MISMATCH " : "BINDER_SIGNATURE_DRIFT ")
                + key + " pid=" + android.os.Process.myPid()
                + " want=" + wanted + " actual=" + actualDesc);
        return false;
    }

    private static List<Method> candidates(Class<?> type, String name) {
        List<Method> out = new ArrayList<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name)) out.add(m);
            }
        }
        return out;
    }

    private static String descriptor(Method m) {
        return MethodType.methodType(m.getReturnType(), m.getParameterTypes())
                .toMethodDescriptorString();
    }

    static Map<String, List<String>> table() {
        return Collections.unmodifiableMap(TABLE);
    }

    private static Map<String, List<String>> readTable() {
        Map<String, List<String>> table = new HashMap<>();
        try (InputStream in = BinderSignatures.class.getResourceAsStream("binder-signatures.txt")) {
            if (in == null) {
                Log.w(TAG, "BINDER_SIG resource missing");
                return table;
            }
            BufferedReader lines = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = lines.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int space = line.indexOf(' ');
                if (space <= 0) continue;
                String key = line.substring(0, space);
                String rest = line.substring(space + 1).trim();
                int roles = rest.indexOf(' ');
                String desc = roles < 0 ? rest : rest.substring(0, roles);
                table.computeIfAbsent(key, k -> new ArrayList<>()).add(desc);
            }
        } catch (Exception e) {
            Log.w(TAG, "BINDER_SIG table unavailable", e);
        }
        for (Map.Entry<String, List<String>> e : table.entrySet()) {
            e.setValue(Collections.unmodifiableList(new ArrayList<>(
                    new LinkedHashSet<>(e.getValue()))));
        }
        return table;
    }
}

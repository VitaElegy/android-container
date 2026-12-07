package com.elegy.container.manifest;

import android.content.Intent;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * AndroidManifest.xml（AXML）解析器。
 *
 * 只依赖文件字节，不需要 PackageManager，用于从 APK 里拿 PackageInfo 不暴露的
 * intent-filter / authorities / 进程名等，供 :hs 台账与 IPackageManager 代理使用。
 */
public final class BinaryManifest {
    private static final int MAX_XML_BYTES = 8 * 1024 * 1024;
    private static final int MAX_NODES = 32768;
    private static final int MAX_ATTRS = 256;
    private static final int MAX_STRINGS = 65536;

    private static final String TAG = "Container";

    private static final int RES_STRING_POOL = 0x0001;
    private static final int RES_XML = 0x0003;
    private static final int RES_XML_START_ELEMENT = 0x0102;
    private static final int RES_XML_END_ELEMENT = 0x0103;

    private static final int TYPE_STRING = 0x03;
    private static final int TYPE_INT_DEC = 0x10;
    private static final int TYPE_INT_HEX = 0x11;
    private static final int TYPE_INT_BOOLEAN = 0x12;
    private static final int TYPE_REFERENCE = 0x01;

    private BinaryManifest() {
    }

    // ------------------------------------------------------------ 模型

    public static final class Component {
        public String type;          // activity / service / receiver / provider
        public String name;
        public boolean exported;
        public String process;
        public String authorities;
        public boolean processReference;
        public boolean authoritiesReference;
        public int launchMode;
        public int initOrder;
        public String permission;
        public String targetActivity;
        public final List<Filter> filters = new ArrayList<>();

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("type", type);
            o.put("name", name);
            o.put("exported", exported);
            o.put("process", process == null ? "" : process);
            if (authorities != null) {
                o.put("authorities", authorities);
            }
            if (launchMode != 0) {
                o.put("launchMode", launchMode);
            }
            if (permission != null) {
                o.put("permission", permission);
            }
            JSONArray fs = new JSONArray();
            for (Filter f : filters) {
                fs.put(f.toJson());
            }
            o.put("filters", fs);
            return o;
        }
    }

    public static final class Filter {
        public final List<String> actions = new ArrayList<>();
        public final List<String> categories = new ArrayList<>();
        public final List<Data> data = new ArrayList<>();

        public JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("actions", new JSONArray(actions));
            o.put("categories", new JSONArray(categories));
            JSONArray ds = new JSONArray();
            for (Data d : data) {
                ds.put(d.toJson());
            }
            o.put("data", ds);
            return o;
        }
    }

    public static final class Data {
        public String scheme;
        public String host;
        public String port;
        public String path;
        public String pathPrefix;
        public String pathPattern;
        public String mimeType;

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            if (scheme != null) o.put("scheme", scheme);
            if (host != null) o.put("host", host);
            if (port != null) o.put("port", port);
            if (path != null) o.put("path", path);
            if (pathPrefix != null) o.put("pathPrefix", pathPrefix);
            if (pathPattern != null) o.put("pathPattern", pathPattern);
            if (mimeType != null) o.put("mimeType", mimeType);
            return o;
        }
    }

    public static final class Manifest {
        public String packageName;
        public String applicationName;
        public String applicationLabel;
        public String process;
        public boolean processReference;
        public final List<Component> components = new ArrayList<>();
        public final List<String> usesPermissions = new ArrayList<>();

        public Component find(String type, String className) {
            for (Component c : components) {
                if (type.equals(c.type) && c.name.equals(className)) {
                    return c;
                }
            }
            return null;
        }

        public String toJson() {
            try {
                JSONObject root = new JSONObject();
                root.put("package", packageName);
                root.put("application", applicationName == null ? "" : applicationName);
                root.put("process", process == null ? "" : process);
                JSONArray arr = new JSONArray();
                for (Component c : components) {
                    arr.put(c.toJson());
                }
                root.put("components", arr);
                root.put("usesPermissions", new JSONArray(usesPermissions));
                return root.toString();
            } catch (Throwable t) {
                Log.w(TAG, "BINARY_MANIFEST toJson failed", t);
                return "{}";
            }
        }

        public List<Component> ofType(String type) {
            List<Component> out = new ArrayList<>();
            for (Component c : components) {
                if (type.equals(c.type)) {
                    out.add(c);
                }
            }
            return out;
        }
    }

    // ------------------------------------------------------------ 入口

    public static Manifest parseApk(String apkPath) throws Exception {
        java.io.File f = new java.io.File(apkPath);
        if (f.length() <= 0 || f.length() > MAX_XML_BYTES) {
            throw new IllegalArgumentException("AXML size out of range: " + f.length());
        }
        try (ZipFile zip = new ZipFile(new File(apkPath))) {
            ZipEntry entry = zip.getEntry("AndroidManifest.xml");
            if (entry == null) {
                throw new IllegalStateException("no AndroidManifest.xml in " + apkPath);
            }
            byte[] data;
            try (InputStream in = zip.getInputStream(entry)) {
                data = readAll(in);
            }
            return parse(data);
        }
    }

    /**
     * 从已固定的只读 FD 解析 APK 的 AndroidManifest.xml。
     *
     * dup 之后归零偏移，全程只读这个 FD，绝不按 apkPath 重开（P0-04）。
     */
    public static Manifest parseApkFd(android.os.ParcelFileDescriptor pfd) throws Exception {
        if (pfd == null) {
            throw new IllegalArgumentException("pfd == null");
        }
        android.os.ParcelFileDescriptor dup =
                android.os.ParcelFileDescriptor.dup(pfd.getFileDescriptor());
        try {
            android.system.Os.lseek(dup.getFileDescriptor(), 0,
                    android.system.OsConstants.SEEK_SET);
            try (InputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(dup);
                 java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(in)) {
                ZipEntry e;
                while ((e = zis.getNextEntry()) != null) {
                    if (!"AndroidManifest.xml".equals(e.getName())) {
                        continue;
                    }
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int r;
                    while ((r = zis.read(buf)) > 0) {
                        if (bos.size() + r > MAX_XML_BYTES) {
                            throw new IllegalStateException("AndroidManifest.xml too large");
                        }
                        bos.write(buf, 0, r);
                    }
                    return parse(bos.toByteArray());
                }
            }
            throw new IllegalStateException("no AndroidManifest.xml in fixed FD");
        } finally {
            try {
                dup.close();
            } catch (Throwable ignored) {
            }
        }
    }

    public static Manifest parse(byte[] data) throws Exception {
        if (data.length > MAX_XML_BYTES) {
            throw new IllegalArgumentException("AXML too large: " + data.length);
        }
        if (data.length < 8) {
            throw new IllegalStateException("axml too small");
        }
        int type = u16(data, 0);
        if (type != RES_XML) {
            throw new IllegalStateException("not axml: 0x" + Integer.toHexString(type));
        }
        int fileSize = (int) u32(data, 4);
        int end = Math.min(data.length, fileSize > 0 ? fileSize : data.length);

        StringPool pool = null;
        int nodeCount = 0;
        Node root = null;
        Node current = null;

        int off = 8;
        while (off + 8 <= end) {
            int chunkType = u16(data, off);
            int headerSize = u16(data, off + 2);
            long chunkSize = u32(data, off + 4);
            if (chunkSize < 8 || off + chunkSize > end) {
                break;
            }
            if (chunkType == RES_STRING_POOL) {
                pool = StringPool.parse(data, off);
            } else if (chunkType == RES_XML_START_ELEMENT && pool != null) {
                if (++nodeCount > MAX_NODES) {
                    throw new IllegalArgumentException("too many AXML nodes");
                }
                Node node = parseElement(data, off, headerSize, pool);
                if (current == null) {
                    root = node;
                } else {
                    node.parent = current;
                    current.children.add(node);
                }
                current = node;
            } else if (chunkType == RES_XML_END_ELEMENT) {
                if (current != null) {
                    current = current.parent;
                }
            }
            off += chunkSize;
        }
        if (root == null) {
            throw new IllegalStateException("empty axml");
        }
        return extract(root);
    }

    // ------------------------------------------------------------ 解析

    private static Node parseElement(byte[] d, int chunkOff, int headerSize, StringPool pool) {
        int nodeHeader = 16; // ResXMLTree_node
        int ns = (int) u32(d, chunkOff + nodeHeader);
        int nameIdx = (int) u32(d, chunkOff + nodeHeader + 4);
        int attributeStart = u16(d, chunkOff + nodeHeader + 8);
        int attributeSize = u16(d, chunkOff + nodeHeader + 10);
        int attributeCount = u16(d, chunkOff + nodeHeader + 12);

        Node node = new Node(pool.get(nameIdx));
        int attrsOff = chunkOff + nodeHeader + attributeStart;
        if (attributeSize <= 0) {
            attributeSize = 20;
        }
        for (int i = 0; i < attributeCount; i++) {
            int a = attrsOff + i * attributeSize;
            if (a + 20 > d.length) {
                break;
            }
            int attrNameIdx = (int) u32(d, a + 4);
            int rawValue = (int) u32(d, a + 8);
            int dataType = d[a + 15] & 0xff;
            int value = (int) u32(d, a + 16);
            String attrName = pool.get(attrNameIdx);
            String attrValue = rawValue >= 0 ? pool.get(rawValue)
                    : typedValue(pool, dataType, value);
            node.attrs.add(new Node.Attr(attrName, attrValue, dataType));
        }
        return node;
    }

    private static String typedValue(StringPool pool, int type, int data) {
        switch (type) {
            case TYPE_STRING:
                return pool.get(data);
            case TYPE_INT_BOOLEAN:
                return data != 0 ? "true" : "false";
            case TYPE_INT_HEX:
                return "0x" + Integer.toHexString(data);
            case TYPE_INT_DEC:
                return Integer.toString(data);
            case TYPE_REFERENCE:
                return "@0x" + Integer.toHexString(data);
            default:
                return null;
        }
    }

    private static String normalizeClassName(String pkg, String name) {
        if (name == null || pkg == null || name.isEmpty()) {
            return name;
        }
        if (name.startsWith(".")) {
            return pkg + name;
        }
        if (!name.contains(".")) {
            return pkg + "." + name;
        }
        return name;
    }

    private static Manifest extract(Node root) {
        Manifest m = new Manifest();
        m.packageName = root.attr("package");

        Node app = root.child("application");
        if (app != null) {
            m.applicationName = normalizeClassName(m.packageName, app.attr("name"));
            m.applicationLabel = app.attr("label");
            m.process = app.attr("process");
            m.processReference = app.hasReference("process");
        }
        for (Node n : root.children) {
            if ("uses-permission".equals(n.name)) {
                String p = n.attr("name");
                if (p != null) {
                    m.usesPermissions.add(p);
                }
            }
        }
        if (app == null) {
            return m;
        }
        for (Node n : app.children) {
            String type = n.name;
            if ("activity".equals(type) || "activity-alias".equals(type)
                    || "service".equals(type) || "receiver".equals(type)
                    || "provider".equals(type)) {
                Component c = new Component();
                c.type = "activity-alias".equals(type) ? "activity" : type;
                c.name = normalizeClassName(m.packageName, n.attr("name"));
                c.exported = "true".equals(n.attr("exported"));
                c.process = n.attr("process");
                c.authorities = n.attr("authorities");
                c.processReference = n.hasReference("process");
                c.authoritiesReference = n.hasReference("authorities");
                c.permission = n.attr("permission");
                c.targetActivity = n.attr("targetActivity");
                c.launchMode = parseInt(n.attr("launchMode"), 0);
                c.initOrder = parseInt(n.attr("initOrder"), 0);
                parseChildren(n, c);
                if (c.name != null) {
                    m.components.add(c);
                }
            }
        }
        return m;
    }

    private static void parseChildren(Node node, Component c) {
        for (Node n : node.children) {
            if (!"intent-filter".equals(n.name)) {
                continue;
            }
            Filter f = new Filter();
            for (Node a : n.children) {
                if ("action".equals(a.name)) {
                    String v = a.attr("name");
                    if (v != null) {
                        f.actions.add(v);
                    }
                } else if ("category".equals(a.name)) {
                    String v = a.attr("name");
                    if (v != null) {
                        f.categories.add(v);
                    }
                } else if ("data".equals(a.name)) {
                    Data d = new Data();
                    d.scheme = a.attr("scheme");
                    d.host = a.attr("host");
                    d.port = a.attr("port");
                    d.path = a.attr("path");
                    d.pathPrefix = a.attr("pathPrefix");
                    d.pathPattern = a.attr("pathPattern");
                    d.mimeType = a.attr("mimeType");
                    f.data.add(d);
                }
            }
            c.filters.add(f);
        }
    }

    // ------------------------------------------------------------ 匹配

    /** 粗匹配：action/category/data scheme/host；够代理层回答 resolveIntent 用。 */
    public static boolean matches(Filter f, Intent intent) {
        if (!f.actions.isEmpty()) {
            String action = intent.getAction();
            if (action == null || !f.actions.contains(action)) {
                return false;
            }
        }
        java.util.Set<String> cats = intent.getCategories();
        if (cats != null && !cats.isEmpty() && !f.categories.containsAll(cats)) {
            return false;
        }
        if (!f.data.isEmpty()) {
            Uri uri = intent.getData();
            if (uri == null) {
                // 只声明 mimeType 的 filter 允许 intent 只带 type
                boolean onlyMime = true;
                for (Data d : f.data) {
                    if (d.scheme != null || d.host != null || d.path != null) {
                        onlyMime = false;
                        break;
                    }
                }
                if (!onlyMime) {
                    return false;
                }
            } else {
                boolean any = false;
                for (Data d : f.data) {
                    if (d.scheme != null && !d.scheme.equalsIgnoreCase(uri.getScheme())) {
                        continue;
                    }
                    if (d.host != null && !d.host.equalsIgnoreCase(uri.getHost())) {
                        continue;
                    }
                    any = true;
                    break;
                }
                if (!any) {
                    return false;
                }
            }
        }
        return true;
    }

    // ------------------------------------------------------------ 工具

    private static final class Node {
        record Attr(String name, String value, int type) {}
        final String name;
        final List<Attr> attrs = new ArrayList<>();
        final List<Node> children = new ArrayList<>();
        Node parent;

        Node(String name) {
            this.name = name;
        }

        void addChild(Node n) {
            n.parent = this;
            children.add(n);
        }

        String attr(String key) {
            for (Attr a : attrs) {
                if (key.equals(a.name())) {
                    return a.value();
                }
            }
            return null;
        }

        boolean hasReference(String key) {
            for (Attr a : attrs) {
                if (key.equals(a.name())) return a.type() == TYPE_REFERENCE
                        || a.type() == 0x07 /* TYPE_DYNAMIC_REFERENCE */;
            }
            return false;
        }

        Node child(String n) {
            for (Node c : children) {
                if (n.equals(c.name)) {
                    return c;
                }
            }
            return null;
        }
    }

    private static final class StringPool {
        byte[] data;
        int stringsStart;
        int[] offsets;
        boolean utf8;

        static StringPool parse(byte[] d, int off) {
            StringPool p = new StringPool();
            p.data = d;
            int count = (int) u32(d, off + 8);
            int flags = (int) u32(d, off + 16);
            p.stringsStart = (int) u32(d, off + 20);
            p.utf8 = (flags & (1 << 8)) != 0;
            p.offsets = new int[count];
            int base = off + 28; // sizeof ResStringPool_header
            for (int i = 0; i < count; i++) {
                p.offsets[i] = (int) u32(d, base + i * 4);
            }
            p.start = off;
            return p;
        }

        int start;

        String get(int idx) {
            if (idx < 0 || idx >= offsets.length) {
                return null;
            }
            int off = start + stringsStart + offsets[idx];
            try {
                if (utf8) {
                    // UTF-8 string pool: utf16 length, then utf8 byte length, then bytes
                    int p = off;
                    int b = data[p++] & 0xff;
                    if ((b & 0x80) != 0) {
                        p++;
                    }
                    int len = data[p++] & 0xff;
                    if ((len & 0x80) != 0) {
                        len = ((len & 0x7f) << 8) | (data[p++] & 0xff);
                    }
                    return new String(data, p, len, java.nio.charset.StandardCharsets.UTF_8);
                }
                int len = (data[off] & 0xff) | ((data[off + 1] & 0xff) << 8);
                int p = off + 2;
                if ((len & 0x8000) != 0) {
                    len = ((len & 0x7fff) << 16)
                            | ((data[p] & 0xff) | ((data[p + 1] & 0xff) << 8));
                    p += 2;
                }
                return new String(data, p, len * 2, java.nio.charset.StandardCharsets.UTF_16LE);
            } catch (Throwable t) {
                return null;
            }
        }
    }

    private static int u16(byte[] d, int off) {
        return (d[off] & 0xff) | ((d[off + 1] & 0xff) << 8);
    }

    private static long u32(byte[] d, int off) {
        return (d[off] & 0xffL) | ((d[off + 1] & 0xffL) << 8)
                | ((d[off + 2] & 0xffL) << 16) | ((d[off + 3] & 0xffL) << 24);
    }

    private static int parseInt(String s, int def) {
        if (s == null) {
            return def;
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }
}

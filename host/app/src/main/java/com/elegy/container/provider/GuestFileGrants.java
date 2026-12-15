package com.elegy.container.provider;

import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.content.res.XmlResourceParser;
import android.net.Uri;
import android.provider.MediaStore;

import com.elegy.container.ContainerApp;
import com.elegy.container.guest.GuestRuntime;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.function.Predicate;

/** Translates only the calling guest's declared file-provider aliases. */
public final class GuestFileGrants {
    private static final String PATHS = "android.support.FILE_PROVIDER_PATHS";
    private GuestFileGrants() {}

    private static String root(String tag) {
        switch (tag) {
            case "files-path": return "files";
            case "cache-path": return "cache";
            case "external-files-path": return "external-files";
            case "external-cache-path": return "external-cache";
            default: return null;
        }
    }

    public static Uri translate(GuestRuntime rt, Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme())) return uri;
        List<String> path = uri.getPathSegments();
        String authority = uri.getAuthority();
        if ((rt.hostPkg + ".guestfile").equals(authority)) {
            if (path.isEmpty() || !rt.pkg.equals(path.get(0))) throw new SecurityException("Foreign guest grant");
            GuestFileProvider.resolve(ContainerApp.get(), uri);
            return uri;
        }
        ProviderInfo info = rt.declaredProvider(authority);
        if (info == null) return uri;
        int xml = info.metaData == null ? 0 : info.metaData.getInt(PATHS);
        if (xml == 0 && !fileProviderClass(rt, info.name)) return uri;
        if (path.size() < 2) throw new SecurityException("File grant requires a relative path");
        String alias = path.get(0);
        String tag = null;
        List<String> relative = new ArrayList<>();
        if (xml != 0) {
            try (XmlResourceParser parser = rt.appContext.getResources().getXml(xml)) {
                while (parser.next() != XmlResourceParser.END_DOCUMENT) {
                    if (parser.getEventType() != XmlResourceParser.START_TAG || parser.getDepth() != 2
                            || !alias.equals(parser.getAttributeValue(null, "name"))) continue;
                    tag = parser.getName();
                    String prefix = parser.getAttributeValue(null, "path");
                    if (prefix != null) {
                        if (prefix.startsWith("/") && !"root-path".equals(tag)) throw new SecurityException("Absolute path");
                        for (String part : prefix.split("/")) {
                            if (part.isEmpty() || ".".equals(part)) continue;
                            GuestFileProvider.segment(part);
                            relative.add(part);
                        }
                    }
                    break;
                }
            } catch (Exception e) {
                throw new SecurityException("Invalid guest provider paths", e);
            }
        } else {
            String standard = alias.replace('_', '-');
            tag = standard.endsWith("-path") ? standard : standard + "-path";
        }
        relative.addAll(path.subList(1, path.size()));
        for (String part : relative) GuestFileProvider.segment(part);
        String type = tag == null ? null : root(tag);
        if ("external-path".equals(tag) || "root-path".equals(tag)) {
            return scopedFile(rt, tag, relative);
        }
        if (type == null) throw new SecurityException("Unsupported guest file root");
        return GuestFileProvider.checkedUri(ContainerApp.get(), rt.pkg, type, relative);
    }

    // A broad XML root is a guest-side naming convention. Export only the four sandbox
    // subdirectories, including the physical layout used by the scoped storage I/O hooks.
    private static Uri scopedFile(GuestRuntime rt, String tag, List<String> parts) {
        File storage = android.os.Environment.getExternalStorageDirectory();
        File path = "external-path".equals(tag) ? storage : new File("/");
        for (String part : parts) path = new File(path, part);
        File data = new File(rt.ai.dataDir);
        File external = new File(storage, "Android/data/" + rt.pkg);
        File legacyData = new File("/data/data", rt.pkg);
        File userData = new File("/data/user/0", rt.pkg);
        File hostExternal = ContainerApp.get().getExternalFilesDir(null);
        for (String dir : new String[]{"files", "cache"}) {
            File[] roots = {new File(data, dir), new File(new File(data, "ext"), dir),
                    new File(external, dir), new File("/sdcard/Android/data/" + rt.pkg, dir),
                    hostExternal == null ? null : new File(hostExternal, "guests/" + rt.pkg + "/" + dir),
                    new File(legacyData, dir), rt.isCurrentUser(0) ? new File(userData, dir) : null};
            String[] types = {dir, "external-" + dir, "external-" + dir, "external-" + dir,
                    "host-external-" + dir, dir, dir};
            for (int i = 0; i < roots.length; i++) {
                if (roots[i] == null || !path.toPath().startsWith(roots[i].toPath()) || path.equals(roots[i])) continue;
                List<String> relative = new ArrayList<>();
                for (java.nio.file.Path part : roots[i].toPath().relativize(path.toPath())) relative.add(part.toString());
                return GuestFileProvider.checkedUri(ContainerApp.get(), rt.pkg, types[i], relative);
            }
        }
        throw new SecurityException("File outside guest share directories");
    }

    private static boolean fileProviderClass(GuestRuntime rt, String name) {
        try {
            for (Class<?> c = Class.forName(name, false, rt.cl); c != null; c = c.getSuperclass()) {
                if (c.getName().endsWith("FileProvider")) return true;
            }
        } catch (ClassNotFoundException | LinkageError ignored) {}
        return false;
    }

    public static Intent outbound(GuestRuntime rt, Intent intent, Predicate<Intent> internal) {
        return outbound(rt, intent, internal, 0);
    }

    private static Intent outbound(GuestRuntime rt, Intent intent, Predicate<Intent> internal, int depth) {
        if (intent == null || (intent.getData() == null && intent.getClipData() == null
                && !intent.hasExtra(MediaStore.EXTRA_OUTPUT) && !intent.hasExtra(Intent.EXTRA_STREAM)
                && !Intent.ACTION_CHOOSER.equals(intent.getAction())) || internal.test(intent)) return intent;
        if (depth > 12) throw new SecurityException("Nested grant depth exceeded");
        Intent copy = new Intent(intent);
        Uri data = translate(rt, intent.getData());
        boolean changed = data != intent.getData();
        if (changed) copy.setDataAndType(data, intent.getType());
        String action = intent.getAction();
        boolean send = Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action);
        boolean camera = MediaStore.ACTION_IMAGE_CAPTURE.equals(action)
                || MediaStore.ACTION_IMAGE_CAPTURE_SECURE.equals(action)
                || MediaStore.ACTION_VIDEO_CAPTURE.equals(action);
        Uri output = null;
        LinkedHashSet<Uri> grants = new LinkedHashSet<>();
        for (String key : new String[]{MediaStore.EXTRA_OUTPUT, Intent.EXTRA_STREAM}) {
            if (!intent.hasExtra(key)) continue;
            Object value = intent.getExtras().get(key);
            if (value instanceof Uri) {
                Uri mapped = translate(rt, (Uri) value);
                if (mapped != value) {
                    copy.putExtra(key, mapped);
                    changed = true;
                }
                if (camera && MediaStore.EXTRA_OUTPUT.equals(key)) output = mapped;
                if (mapped != value || ((camera || send) && "content".equals(mapped.getScheme()))) {
                    grants.add(mapped);
                }
            } else if (value instanceof ArrayList<?> && Intent.EXTRA_STREAM.equals(key)) {
                ArrayList<?> values = (ArrayList<?>) value;
                if (values.stream().anyMatch(item -> !(item instanceof Uri))) continue;
                ArrayList<Uri> streams = new ArrayList<>(values.size());
                boolean streamChanged = false;
                for (Object item : values) {
                    Uri mapped = translate(rt, (Uri) item);
                    streams.add(mapped);
                    streamChanged |= mapped != item;
                    if (mapped != item || (send && "content".equals(mapped.getScheme()))) grants.add(mapped);
                }
                if (streamChanged) {
                    copy.putParcelableArrayListExtra(key, streams);
                    changed = true;
                }
            }
        }
        int access = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        boolean hasContent = (data != null && "content".equals(data.getScheme())) || !grants.isEmpty();
        // A flag applies to the entire intent. Never add write access to unrelated attachments.
        boolean onlyOutput = output != null && "content".equals(output.getScheme())
                && (data == null || output.equals(data)) && grants.size() == 1;
        ClipData clip = intent.getClipData();
        ClipData translated = null;
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                ClipData.Item item = clip.getItemAt(i);
                Uri mapped = translate(rt, item.getUri());
                Intent nested = outbound(rt, item.getIntent(), internal, depth + 1);
                if (mapped != item.getUri() || nested != item.getIntent()) {
                    if (translated == null && i > 0) {
                        translated = new ClipData(clip.getDescription(), clip.getItemAt(0));
                        for (int j = 1; j < i; j++) translated.addItem(clip.getItemAt(j));
                    }
                    item = new ClipData.Item(item.getText(), item.getHtmlText(), nested, mapped);
                    if (translated == null) translated = new ClipData(clip.getDescription(), item);
                    else translated.addItem(item);
                } else if (translated != null) {
                    translated.addItem(item);
                }
                hasContent |= mapped != null && "content".equals(mapped.getScheme());
                onlyOutput &= nested == null && (mapped == null || mapped.equals(output));
                grants.remove(mapped);
            }
        }
        for (Uri grant : grants) {
            if (translated == null && clip != null) translated = new ClipData(clip);
            if (translated == null) translated = ClipData.newRawUri(null, grant);
            else translated.addItem(new ClipData.Item(grant));
        }
        if (translated != null) {
            copy.setClipData(translated);
            changed = true;
        }
        if (send && hasContent) copy.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (onlyOutput) copy.addFlags(access);
        if (Intent.ACTION_CHOOSER.equals(action)) {
            Intent target = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            Intent mapped = outbound(rt, target, internal, depth + 1);
            if (mapped != target) {
                copy.putExtra(Intent.EXTRA_INTENT, mapped);
                changed = true;
            }
            if (mapped != null && mapped.getClipData() != null) {
                ClipData outer = copy.getClipData();
                ClipData inner = mapped.getClipData();
                if (outer == null || outer == target.getClipData()) {
                    copy.setClipData(inner);
                    copy.addFlags(mapped.getFlags() & access);
                    changed = true;
                } else {
                    // A chooser may already carry a partial copy of the target clip.
                    LinkedHashSet<Uri> missing = new LinkedHashSet<>();
                    for (int i = 0; i < inner.getItemCount(); i++) {
                        Uri uri = inner.getItemAt(i).getUri();
                        if (uri != null) missing.add(uri);
                    }
                    boolean sameTargets = true;
                    for (int i = 0; i < outer.getItemCount(); i++) {
                        ClipData.Item item = outer.getItemAt(i);
                        if (item.getIntent() != null || (item.getUri() != null
                                && !missing.remove(item.getUri()))) sameTargets = false;
                    }
                    if (!missing.isEmpty()) {
                        ClipData merged = new ClipData(outer);
                        for (Uri uri : missing) merged.addItem(new ClipData.Item(uri));
                        copy.setClipData(merged);
                        changed = true;
                    }
                    copy.addFlags(mapped.getFlags() & (sameTargets ? access : Intent.FLAG_GRANT_READ_URI_PERMISSION));
                }
            }
        }
        return changed || copy.getFlags() != intent.getFlags() ? copy : intent;
    }

    public static Object[] grantArguments(GuestRuntime rt, java.lang.reflect.Method method, Object[] args) {
        if (args == null) return null;
        boolean internal = false;
        switch (method.getName()) {
            case "grantUriPermission":
            case "revokeUriPermission":
                internal = args.length >= 2 && rt.pkg.equals(args[1]);
                break;
            case "grantUriPermissionFromOwner":
                internal = args.length >= 3 && rt.pkg.equals(args[2]);
                break;
            case "takePersistableUriPermission":
            case "releasePersistableUriPermission":
                break;
            default: return args;
        }
        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof Uri) {
                Uri original = (Uri) args[i];
                if (internal && !(rt.hostPkg + ".guestfile").equals(original.getAuthority())) continue;
                Uri uri = translate(rt, original);
                if (uri != args[i]) {
                    args = args.clone();
                    args[i] = uri;
                }
            }
        }
        return args;
    }
}

package com.elegy.container.proxy;

import static android.Manifest.permission.*;
import static android.content.pm.PackageManager.*;
import static org.junit.Assert.*;

import android.content.AttributionSource;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Binder;
import android.os.Process;
import android.provider.MediaStore;

import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.provider.GuestFileGrants;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class LegacyStorageTest {
    private static final String NAMES = "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES";
    private static final String RESULTS = "android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS";
    private static final String WHO = "@android:requestPermissions:";
    private static final String READ = READ_EXTERNAL_STORAGE;
    private static final String WRITE = WRITE_EXTERNAL_STORAGE;
    private GuestRuntime rt;
    private Set<String> granted = Set.of();

    @Before public void setUp() {
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = "example.guest";
        ai.targetSdkVersion = 31;
        PackageInfo pi = new PackageInfo();
        pi.applicationInfo = ai;
        pi.requestedPermissions = new String[]{READ, WRITE, CAMERA};
        ContextWrapper context = new ContextWrapper(RuntimeEnvironment.getApplication()) {
            @Override public int checkSelfPermission(String name) {
                return granted.contains(name) ? PERMISSION_GRANTED : PERMISSION_DENIED;
            }
        };
        rt = new GuestRuntime("example.host", null, 1, 1, ai, pi, null,
                getClass().getClassLoader(), null, context, null);
    }

    private Object[] request(String... names) {
        Intent intent = new Intent("android.content.pm.action.REQUEST_PERMISSIONS").putExtra(NAMES, names);
        Object[] args = {intent, null, new Binder(), WHO + "fragment", 42};
        assertFalse(LegacyStoragePermissions.request(rt, args, 0));
        assertArrayEquals(names, intent.getStringArrayExtra(NAMES));
        return args;
    }

    static class Result {
        String mResultWho;
        Intent mData;
        Result(Object[] args, int... results) {
            mResultWho = (String) args[3];
            mData = new Intent((Intent) args[0]).putExtra(RESULTS, results);
        }
    }

    @Test public void identicalControllerRequestsRestoreIndependentlyAndPreserveDenials() throws Exception {
        granted = Set.of(READ_MEDIA_VISUAL_USER_SELECTED);
        Result first = new Result(request(CAMERA, READ, WRITE), -1);
        Result second = new Result(request(WRITE, CAMERA), -1);
        assertArrayEquals(new String[]{CAMERA}, first.mData.getStringArrayExtra(NAMES));
        LegacyStoragePermissions.restore(rt, second);
        LegacyStoragePermissions.restore(rt, first);
        assertEquals(WHO + "fragment", first.mResultWho);
        assertArrayEquals(new String[]{CAMERA, READ, WRITE}, first.mData.getStringArrayExtra(NAMES));
        assertArrayEquals(new int[]{-1, 0, 0}, first.mData.getIntArrayExtra(RESULTS));
        assertArrayEquals(new int[]{0, -1}, second.mData.getIntArrayExtra(RESULTS));
        assertFalse(LegacyStoragePermissions.mapUidCheck(rt, WRITE, Process.myUid() + 1));
        rt.ai.targetSdkVersion = 36;
        assertFalse(LegacyStoragePermissions.mapUidCheck(rt, WRITE, Process.myUid()));
    }

    @Test public void videoAloneDoesNotGrantPhotoReadAndCancellationRestoresWho() throws Exception {
        granted = Set.of(READ_MEDIA_VIDEO);
        Result result = new Result(request(CAMERA, READ, WRITE), 0, -1, 0, -1);
        assertArrayEquals(new String[]{CAMERA, READ_MEDIA_IMAGES, READ_MEDIA_VIDEO,
                READ_MEDIA_VISUAL_USER_SELECTED}, result.mData.getStringArrayExtra(NAMES));
        LegacyStoragePermissions.restore(rt, result);
        assertArrayEquals(new int[]{0, -1, 0}, result.mData.getIntArrayExtra(RESULTS));
        Result canceled = new Result(request(READ));
        canceled.mData = null;
        LegacyStoragePermissions.restore(rt, canceled);
        assertEquals(WHO + "fragment", canceled.mResultWho);
        assertNull(canceled.mData);
    }

    @Test @Config(sdk = {31, 32})
    public void android12RequestsRealReadOnly() {
        Object[] args = request(READ, WRITE);
        assertArrayEquals(new String[]{READ}, ((Intent) args[0]).getStringArrayExtra(NAMES));
        assertFalse(LegacyStoragePermissions.mapUidCheck(rt, READ, Process.myUid()));
    }

    @Test @Config(sdk = 33)
    public void android13OmitsSelectedAccess() {
        Object[] args = request(READ, WRITE);
        assertArrayEquals(new String[]{READ_MEDIA_IMAGES, READ_MEDIA_VIDEO},
                ((Intent) args[0]).getStringArrayExtra(NAMES));
    }

    @Test @Config(sdk = {35, 36})
    public void permissionManagerMapsOnlyGuestAndCurrentUser() throws Exception {
        String descriptor = "android.permission.IPermissionManager";
        Class<?> type = Class.forName(descriptor);
        Object delegate = ProxySupport.newProxy(descriptor, (p, method, args) -> {
            if (method.getReturnType() == boolean.class) {
                return rt.hostPkg.equals(args[0]) && READ_MEDIA_IMAGES.equals(args[1]);
            }
            return -1;
        });
        Object proxy = LegacyStoragePermissions.permissionService(rt, delegate);
        var check = type.getMethod("checkPermission", String.class, String.class, String.class, int.class);
        var rationale = type.getMethod("shouldShowRequestPermissionRationale", String.class,
                String.class, int.class, int.class);
        assertEquals(true, rationale.invoke(proxy, rt.pkg, READ, 0, 0));
        assertEquals(false, rationale.invoke(proxy, rt.pkg, WRITE, 0, 0));
        assertEquals(0, check.invoke(proxy, rt.pkg, WRITE, "default:0", 0));
        assertEquals(-1, check.invoke(proxy, rt.pkg, WRITE, "default:0", 1));
        assertEquals(-1, check.invoke(proxy, "other.app", WRITE, "default:0", 0));
        if (android.os.Build.VERSION.SDK_INT >= 36) {
            var state = type.getMethod("getPermissionRequestState", String.class, String.class, int.class);
            assertEquals(1, state.invoke(proxy, rt.hostPkg, READ, 0));
            assertEquals(0, state.invoke(proxy, rt.hostPkg, WRITE, 0));
        }
        granted = Set.of(READ_MEDIA_VISUAL_USER_SELECTED);
        assertEquals(false, rationale.invoke(proxy, rt.pkg, READ, 0, 0));
        assertEquals(0, check.invoke(proxy, rt.pkg, READ, "default:0", 0));
    }

    @Test @Config(sdk = {31, 32, 33, 34, 35, 36})
    public void providerCallerSlotsMatchFrameworkOverloads() throws Exception {
        Set<String> expected = Set.of("insert", "bulkInsert", "update", "query", "openFile",
                "openAssetFile", "call");
        Set<String> found = new java.util.HashSet<>();
        AttributionSource source = new AttributionSource.Builder(Process.myUid())
                .setPackageName(rt.pkg).build();
        for (var method : Class.forName("android.content.IContentProvider").getMethods()) {
            if (!expected.contains(method.getName())) continue;
            found.add(method.getName());
            Object[] args = new Object[method.getParameterCount()];
            boolean legacy = method.getParameterTypes()[0] == String.class;
            args[0] = legacy ? rt.pkg : source;
            Object[] copy = ActivityManagerProxy.providerArguments(rt, method, args);
            assertEquals(rt.hostPkg, legacy ? copy[0] : ((AttributionSource) copy[0]).getPackageName());
            assertSame(legacy ? rt.pkg : source, args[0]);
        }
        assertEquals(expected, found);
    }

    public void insert() {}
    public void bulkInsert() {}
    public void update() {}

    @Test public void mediaValuesCopiedOnlyForPublicPaths() throws Exception {
        ContentValues[] rows = new ContentValues[6];
        String[] paths = {"/sdcard/DCIM/Camera/a.jpg", "/storage/emulated/10/Pictures/WeiXin/a.jpg",
                "/storage/self/primary/Download/a.jpg", "/storage/emulated/0/Pictures/a.jpg",
                "/data/private/DCIM/a.jpg", "/sdcard/Pictures/../a.jpg"};
        for (int i = 0; i < rows.length; i++) {
            rows[i] = new ContentValues();
            rows[i].put("_data", paths[i]);
            rows[i].put("mime_type", "image/jpeg");
            rows[i].put("is_pending", 1);
        }
        Object[] args = {rt.pkg, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, rows};
        var bulk = getClass().getMethod("bulkInsert");
        ContentValues[] copy = (ContentValues[]) MediaStoreArgs.normalize(bulk, args)[2];
        assertEquals("DCIM/Camera/", copy[0].getAsString("relative_path"));
        assertEquals("Pictures/WeiXin/", copy[1].getAsString("relative_path"));
        assertEquals("Download/", copy[2].getAsString("relative_path"));
        assertEquals("Pictures/", copy[3].getAsString("relative_path"));
        assertEquals("a.jpg", copy[1].getAsString("_display_name"));
        assertEquals("image/jpeg", copy[1].getAsString("mime_type"));
        assertEquals(Integer.valueOf(1), copy[1].getAsInteger("is_pending"));
        assertFalse(copy[1].containsKey("_data"));
        assertEquals(paths[1], rows[1].getAsString("_data"));
        assertSame(rows[4], copy[4]);
        assertSame(rows[5], copy[5]);
        args[2] = rows[2];
        Object[] download = MediaStoreArgs.normalize(getClass().getMethod("insert"), args);
        assertEquals(MediaStore.Downloads.EXTERNAL_CONTENT_URI, download[1]);
        args[2] = rows[0];
        rows[0].put("_display_name", "explicit.jpg");
        var update = getClass().getMethod("update");
        ContentValues row = (ContentValues) MediaStoreArgs.normalize(update, args)[2];
        assertEquals("explicit.jpg", row.getAsString("_display_name"));
        args[1] = Uri.parse("content://example.other/external/images/media");
        assertSame(args, MediaStoreArgs.normalize(update, args));
    }

    @Test public void shareCompletesClipAndCameraCompletesAccessWithoutMutatingInputs() {
        Uri a = Uri.parse("content://media/external/images/media/1");
        Uri b = Uri.parse("content://media/external/images/media/2");
        Intent send = new Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(List.of(a, b)));
        send.setClipData(ClipData.newRawUri(null, a));
        Intent out = GuestFileGrants.outbound(rt, send, i -> false);
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, out.getFlags());
        assertEquals(2, out.getClipData().getItemCount());
        assertEquals(b, out.getClipData().getItemAt(1).getUri());
        assertEquals(1, send.getClipData().getItemCount());
        Intent chooser = new Intent(Intent.ACTION_CHOOSER).putExtra(Intent.EXTRA_INTENT, send);
        chooser.setClipData(new ClipData(send.getClipData()));
        Intent outer = GuestFileGrants.outbound(rt, chooser, i -> false);
        assertEquals(2, outer.getClipData().getItemCount());
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, outer.getFlags());
        Intent camera = new Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra(MediaStore.EXTRA_OUTPUT, a);
        Intent mapped = GuestFileGrants.outbound(rt, camera, i -> false);
        assertEquals(3, mapped.getFlags() & 3);
        assertEquals(a, mapped.getClipData().getItemAt(0).getUri());
        assertNull(camera.getClipData());
    }
}

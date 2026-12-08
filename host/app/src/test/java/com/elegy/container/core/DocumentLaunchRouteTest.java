package com.elegy.container.core;

import static org.junit.Assert.*;

import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.net.Uri;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 36)
public class DocumentLaunchRouteTest {
    private static final int DOC = Intent.FLAG_ACTIVITY_NEW_DOCUMENT;
    private static final int MULTI = Intent.FLAG_ACTIVITY_MULTIPLE_TASK;
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private final ComponentName SHELL = new ComponentName("host.pkg", "host.pkg.Slot");
    private final ComponentName GUEST = new ComponentName("guest.pkg", "guest.pkg.Doc");

    @Test public void mapsEachManifestModeWithoutConsumingUnrelatedFlags() {
        assertEquals(DOC | MULTI | READ, DocumentLaunchRoute.flags(ActivityInfo.DOCUMENT_LAUNCH_ALWAYS, READ));
        assertEquals(DOC | READ, DocumentLaunchRoute.flags(ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING, READ));
        assertEquals(DOC | MULTI | READ,
                DocumentLaunchRoute.flags(ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING, READ | MULTI));
        assertEquals(READ, DocumentLaunchRoute.flags(ActivityInfo.DOCUMENT_LAUNCH_NEVER, DOC | MULTI | READ));
        assertEquals(DOC | READ, DocumentLaunchRoute.flags(ActivityInfo.DOCUMENT_LAUNCH_NONE, DOC | READ));
    }

    @Test public void documentKeySeparatesComponentsDataAndGenerations() {
        Uri data = Uri.parse("example://document/a?x=y");
        assertEquals(key(GUEST, data, 1, 123), key(GUEST, data, 1, 123));
        assertNotEquals(key(GUEST, data, 1, 123), key(new ComponentName("guest.pkg", "guest.pkg.Other"), data, 1, 123));
        assertNotEquals(key(GUEST, data, 1, 123), key(GUEST, data, 2, 123));
        assertNotEquals(key(GUEST, data, 1, 123), key(GUEST, data, 1, 124));
        assertNotEquals(key(GUEST, data, 1, 123), key(GUEST, null, 1, 123));
    }

    private Uri key(ComponentName guest, Uri data, int gen, int pid) {
        Intent shell = new Intent().setComponent(SHELL).setData(data).addFlags(DOC);
        DocumentLaunchRoute.encode(shell, guest, gen, pid);
        assertEquals(data, DocumentLaunchRoute.data(shell));
        assertNull(DocumentLaunchRoute.clip(shell));
        return shell.getData();
    }

    @Test public void documentDataIsStillVisibleToSystemGrantCheckAndGuestClipUnchanged() {
        Uri data = Uri.parse("content://media/picker/a");
        Uri other = Uri.parse("content://external.provider/b");
        ClipData clip = ClipData.newRawUri(null, other);
        Intent shell = new Intent().setComponent(SHELL).setDataAndType(data, "image/png")
                .addFlags(DOC | READ);
        shell.setClipData(clip);
        DocumentLaunchRoute.encode(shell, GUEST, 3, 42);
        assertEquals(2, shell.getClipData().getItemCount());
        assertEquals(data, shell.getClipData().getItemAt(1).getUri());
        assertEquals(1, clip.getItemCount());
        assertEquals(other, DocumentLaunchRoute.clip(shell).getItemAt(0).getUri());
        assertEquals(data, DocumentLaunchRoute.data(shell));
        assertEquals("image/png", shell.getType());
        assertEquals(DOC | READ, shell.getFlags());
    }

    @Test public void ordinaryIntentKeepsItsDataAndNeverInventsGrantFlags() {
        Uri data = Uri.parse("content://external.provider/item");
        Intent shell = new Intent().setComponent(SHELL).setData(data);
        DocumentLaunchRoute.encode(shell, GUEST, 3, 42);
        assertEquals(data, shell.getData());
        assertEquals(data, DocumentLaunchRoute.data(shell));
        assertEquals(0, shell.getFlags());
        shell.addFlags(DOC);
        DocumentLaunchRoute.encode(shell, GUEST, 3, 42);
        assertNull(shell.getClipData());
        assertEquals(DOC, shell.getFlags());
    }
}

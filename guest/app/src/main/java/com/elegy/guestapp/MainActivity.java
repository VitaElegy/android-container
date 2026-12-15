package com.elegy.guestapp;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

public class MainActivity extends Activity {
    private L1L5Probe finishingProbe;
    private boolean policyIdentityProbe;
    private boolean policyIdentityStarted;

    @Override
    protected void onPostResume() {
        super.onPostResume();
        if (finishingProbe != null) finishingProbe.resume();
        if (policyIdentityProbe && !policyIdentityStarted) {
            policyIdentityStarted = true;
            new Thread(() -> PolicyIdentityCallSite.run(this), "l3l5-probe").start();
        }
    }

    @Override
    protected void onPause() {
        if (finishingProbe != null) finishingProbe.pause();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (finishingProbe != null) finishingProbe.permissionResult(request, permissions, grants);
    }

    @Override
    protected void onActivityResult(int request, int code, android.content.Intent data) {
        super.onActivityResult(request, code, data);
        if (finishingProbe != null) finishingProbe.result(request, code, data);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (runL2NativeProbe()) return;
        finishingProbe = L1L5Probe.create(this);
        if (finishingProbe != null) {
            TextView view = new TextView(this);
            view.setText("L1/L5 finishing probe");
            setContentView(view);
            return;
        }
        policyIdentityProbe = PolicyIdentityCallSite.enabled();
        if (policyIdentityProbe) {
            TextView probeView = new TextView(this);
            probeView.setText("L3/L5 API probe");
            setContentView(probeView);
            return;
        }
        if (getApplicationInfo().targetSdkVersion <= 32) {
            String mode = storageProbeMode();
            if ("1".equals(mode) || "mixed".equals(mode) || "write".equals(mode)) {
                TextView status = new TextView(this);
                status.setText("Storage probe (" + mode + ") • See GuestApp in logcat");
                setContentView(status);
                if (savedInstanceState == null) {
                    startActivity(new android.content.Intent(this, PermProbeActivity.class)
                            .putExtra("mode", mode));
                }
                return;
            }
        }
        DirectoryProbe.run(this);
        String marker;
        try {
            marker = getString(R.string.guest_marker);
        } catch (Throwable t) {
            marker = "FAIL(" + t + ")";
        }
        Log.i("GuestApp", "GUEST_RES_DIAG marker=" + marker
                + " res=" + getResources()
                + " assets=" + getResources().getAssets()
                + " id=" + getResources().getIdentifier("guest_marker", "string", getPackageName())
                + " hostId=" + getResources().getIdentifier("app_name", "string", "com.elegy.container")
                + " src=" + getApplicationInfo().sourceDir
                + " pkg=" + getPackageName());
        // P0-04 证据：Activity 资源里的客体 ApkAssets 必须全部来自固定 FD
        // （FD 加载的 ApkAssets 没有 assetPath，只剩 friendly debugName）。
        Log.i("GuestApp", "GUEST_RES_ASSETS " + assetsProof(getResources()));
        try {
            String npkg = getPackageName();
            int fd = NativeProbe.openSelf("/data/data/" + npkg + "/native_probe.txt");
            Log.i("GuestApp", "GUEST_NATIVE open=" + fd);
            if (fd >= 0) {
                android.os.ParcelFileDescriptor.adoptFd(fd).close();
            }
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_NATIVE_FAIL", t);
        }
        try {
            String npkg = getPackageName();
            String probe = "/data/data/" + npkg + "/dlopen_probe.so";
            Log.i("GuestApp", "GUEST_NATIVE_CTOR_RECHECK_RESULT "
                    + NativeProbe.ctorRecheck());
            Log.i("GuestApp", "GUEST_NATIVE_DLOPEN_FD_RESULT "
                    + NativeProbe.dlopenFdProbe(probe));
            Log.i("GuestApp", "GUEST_NATIVE_DLOPEN_NS_RESULT "
                    + NativeProbe.dlopenNsProbe(probe));
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_NATIVE_DLOPEN_EXT_FAIL", t);
        }
        try {
            android.app.AppOpsManager checker =
                    getSystemService(android.app.AppOpsManager.class);
            java.lang.reflect.Method check = android.app.AppOpsManager.class
                    .getDeclaredMethod("checkPackage", int.class, String.class);
            check.setAccessible(true);
            check.invoke(checker, android.os.Process.myUid(), getPackageName());
            Log.i("GuestApp", "GUEST_APPOP_CHECK ok");
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_APPOP_CHECK_FAIL", t);
        }
        try {
            Class<?> asCls = Class.forName("android.content.AttributionSource");
            java.lang.reflect.Constructor<?> leafCtor =
                    asCls.getConstructor(int.class, String.class, String.class);
            Object leaf = leafCtor.newInstance(android.os.Process.myUid(),
                    getPackageName(), null);
            java.lang.reflect.Constructor<?> chainCtor = asCls.getConstructor(
                    int.class, String.class, String.class, java.util.Set.class, asCls);
            Object head = chainCtor.newInstance(android.os.Process.myUid(),
                    getPackageName(), null, null, leaf);
            android.app.AppOpsManager aom2 = getSystemService(android.app.AppOpsManager.class);
            java.lang.reflect.Method strOp = android.app.AppOpsManager.class
                    .getDeclaredMethod("strOpToOp", String.class);
            strOp.setAccessible(true);
            int op = (int) strOp.invoke(null, "android:vibrate");
            java.lang.reflect.Method m = android.app.AppOpsManager.class
                    .getDeclaredMethod("noteProxyOpNoThrow", int.class, asCls,
                            String.class, boolean.class);
            m.setAccessible(true);
            int r = (int) m.invoke(aom2, op, head, null, false);
            Log.i("GuestApp", "GUEST_ATTR_CHAIN result=" + r);
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_ATTR_CHAIN_FAIL", t);
        }
        try {
            android.content.res.Configuration fr =
                    new android.content.res.Configuration(getResources().getConfiguration());
            fr.setLocale(java.util.Locale.FRENCH);
            android.content.Context frCtx = createConfigurationContext(fr);
            Log.i("GuestApp", "GUEST_SPLIT_RES value="
                    + frCtx.getString(R.string.guest_locale_marker));
            // P0-04 证据：配置上下文（法语 Locale 命中 split）同样必须走固定 FD 资产。
            Log.i("GuestApp", "GUEST_SPLIT_RES_ASSETS " + assetsProof(frCtx.getResources()));
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_SPLIT_RES_FAIL", t);
        }
        try {
            android.content.Intent remote = new android.content.Intent();
            remote.setClassName(getPackageName(), "com.elegy.guestapp.RemoteActivity");
            remote.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            remote.putExtra("remote_extra", "hello");
            remote.addCategory("com.elegy.guestapp.REMOTE_CAT");
            startActivity(remote);
            Log.i("GuestApp", "GUEST_START_REMOTE " + remote);
            // 必现回归：等 :remote 进程重新解压/装载同一 .so 后再调一次 open，
            // 旧实现会因 O_TRUNC 驱逐本进程 COW GOT 页而崩在 0x4760。
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                try {
                    String after = "/data/data/" + getPackageName()
                            + "/native_probe_after_remote.txt";
                    int afd = NativeProbe.openSelf(after);
                    Log.i("GuestApp", "GUEST_NATIVE_AFTER_REMOTE pkg="
                            + getPackageName() + " open=" + afd);
                    if (afd >= 0) {
                        android.os.ParcelFileDescriptor.adoptFd(afd).close();
                    }
                } catch (Throwable t) {
                    android.util.Log.e("GuestApp", "GUEST_NATIVE_AFTER_REMOTE_FAIL", t);
                }
            }, 1500);
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_START_REMOTE_FAIL", t);
        }
        try {
            Class<?> split = Class.forName("com.elegy.guestapp.SplitOnly", true,
                    getClassLoader());
            Object v = split.getMethod("value").invoke(null);
            Log.i("GuestApp", "GUEST_SPLIT_DEX value=" + v);
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_SPLIT_DEX_FAIL", t);
        }
        try {
            android.database.Cursor c = getContentResolver().query(
                    android.net.Uri.parse("content://com.elegy.guestapp.provider/x"),
                    null, null, null, null);
            int n = c != null ? c.getCount() : -1;
            Log.i("GuestApp", "GUEST_CP_QUERY count=" + n);
            if (c != null) {
                c.close();
            }
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_CP_QUERY_FAIL", t);
        }
        try {
            android.content.Intent implicit = new android.content.Intent(
                    "com.elegy.guestapp.ACTION_IMPLICIT");
            implicit.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(implicit);
            Log.i("GuestApp", "GUEST_IMPLICIT_SENT");
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_IMPLICIT_FAIL", t);
        }
        try {
            android.content.Intent neg = new android.content.Intent(
                    "com.elegy.guestapp.ACTION_IMPLICIT");
            neg.addCategory("com.elegy.guestapp.UNDECLARED");
            neg.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(neg);
            Log.i("GuestApp", "GUEST_IMPLICIT_NEG ok=false");
        } catch (android.content.ActivityNotFoundException e) {
            Log.i("GuestApp", "GUEST_IMPLICIT_NEG ok=true");
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_IMPLICIT_NEG_FAIL", t);
        }
        try {
            String probe = "/data/data/" + getPackageName() + "/dlopen_probe.so";
            int v = NativeProbe.dlopenGuestPath(probe);
            Log.i("GuestApp", "GUEST_NATIVE_DLOPEN value=" + v + " path=" + probe);
            Log.i("GuestApp", "GUEST_NATIVE_DLOPEN_INFO "
                    + NativeProbe.dlopenGuestPathInfo(probe));
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_NATIVE_DLOPEN_FAIL", t);
        }
        try {
            android.content.Intent bc = new android.content.Intent(
                    "com.elegy.guestapp.ACTION_RECEIVER");
            sendBroadcast(bc);
            Log.i("GuestApp", "GUEST_SEND_BROADCAST " + bc.getAction());
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_SEND_BROADCAST_FAIL", t);
        }
        try {
            // WebView 探针：主进程 + :web 进程各自初始化，Cookie 用于跨客体重启校验。
            for (int i = 0; i < 17; i++) {
                try {
                    android.content.Intent ai = new android.content.Intent();
                    ai.setClassName(getPackageName(), "com.elegy.guestapp.AffinityActivity" + i);
                    ai.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(ai);
                    Thread.sleep(400);
                } catch (Throwable t) {
                    android.util.Log.e("GuestApp", "GUEST_AFFINITY_FAIL " + i, t);
                }
            }
            try {
                HookTarget ht = new HookTarget();
                int before = ht.value();
                boolean inst = HookTarget.installHooks();
                int during = ht.value();
                boolean rem = HookTarget.removeHooks();
                int after = ht.value();
                Log.i("GuestApp", "GUEST_HOOK before=" + before + " install=" + inst
                        + " during=" + during + " remove=" + rem + " after=" + after);
            } catch (Throwable t) {
                Log.e("GuestApp", "GUEST_HOOK_FAIL", t);
            }
            try {
                VirtualSensor.run();
            } catch (Throwable t) {
                Log.e("GuestApp", "GUEST_SENSOR_FAIL", t);
            }
            try {
                android.content.Intent doc = new android.content.Intent();
                doc.setClassName(getPackageName(), "com.elegy.guestapp.SecondActivity");
                doc.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                        | android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                startActivity(doc);
                Log.i("GuestApp", "GUEST_DOC_LAUNCH flags=" + doc.getFlags());
            } catch (Throwable t) {
                Log.e("GuestApp", "GUEST_DOC_FAIL", t);
            }
            try {
                android.content.Intent docA = new android.content.Intent();
                docA.setClassName(getPackageName(), "com.elegy.guestapp.DocActivity");
                startActivity(docA);
                Log.i("GuestApp", "GUEST_DOC_ALWAYS_LAUNCH flags=" + docA.getFlags());
            } catch (Throwable t) {
                Log.e("GuestApp", "GUEST_DOC_ALWAYS_FAIL", t);
            }
            SysPropProbe.run();
            PkgSigProbe.run(this);
            MediaProbe.run(this, "GUEST_MEDIA");
            WebViewProbe.run(this, "GUEST_WEBVIEW_MAIN");
            WebViewProbe.concurrent(this, "GUEST_WEBVIEW_MAIN", 8);
            try {
                startService(new android.content.Intent(this, GuestWebService.class));
            } catch (Throwable t) {
                android.util.Log.e("GuestApp", "GUEST_WEBVIEW_SVC_FAIL", t);
            }
            final android.content.Intent si = new android.content.Intent();
            si.setClassName(getPackageName(), "com.elegy.guestapp.GuestService");
            si.putExtra("svc_extra", "start");
            startService(si);
            final android.content.Intent bi = new android.content.Intent(si);
            bi.putExtra("svc_extra", "bind");
            final android.content.ServiceConnection conn =
                    new android.content.ServiceConnection() {
                @Override
                public void onServiceConnected(android.content.ComponentName name,
                                               android.os.IBinder service) {
                    Log.i("GuestApp", "GUEST_SERVICE_CONNECTED name=" + name
                            + " pid=" + android.os.Process.myPid()
                            + " alive=" + (service != null && service.isBinderAlive()));
                    unbindService(this);
                    stopService(si);
                }

                @Override
                public void onServiceDisconnected(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_SERVICE_DISCONNECTED");
                }

                @Override
                public void onNullBinding(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_SERVICE_NULLBIND");
                }
            };
            boolean bindRet = bindService(bi, conn, 0);
            Log.i("GuestApp", "GUEST_SERVICE_START_SENT bind=" + bindRet);

            // 探针 A：真实空绑定（onBind 返回 null）。独立标记 + BIND_AUTO_CREATE，
            // 不复用正常绑定探针的回调标记。
            final android.content.Intent nsi = new android.content.Intent();
            nsi.setClassName(getPackageName(), "com.elegy.guestapp.GuestNullService");
            boolean nullBindRet = bindService(nsi, new android.content.ServiceConnection() {
                @Override
                public void onServiceConnected(android.content.ComponentName name,
                                               android.os.IBinder service) {
                    Log.i("GuestApp", "GUEST_NULLBIND_CONNECTED_UNEXPECTED name=" + name);
                    unbindService(this);
                }

                @Override
                public void onServiceDisconnected(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_NULLBIND_DISCONNECTED_UNEXPECTED name=" + name);
                }

                @Override
                public void onNullBinding(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_NULLBIND_HIT name=" + name);
                    unbindService(this);
                }
            }, android.content.Context.BIND_AUTO_CREATE);
            Log.i("GuestApp", "GUEST_NULLBIND_BIND ret=" + nullBindRet);

            // 探针 B：组件未解析。bind 应失败，且不得出现任何回调。
            final android.content.Intent missing = new android.content.Intent();
            missing.setClassName(getPackageName(), "com.elegy.guestapp.NoSuchService");
            boolean missingRet = bindService(missing, new android.content.ServiceConnection() {
                @Override
                public void onServiceConnected(android.content.ComponentName name,
                                               android.os.IBinder service) {
                    Log.i("GuestApp", "GUEST_SVC_UNRESOLVED_CALLBACK connected");
                }

                @Override
                public void onServiceDisconnected(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_SVC_UNRESOLVED_CALLBACK disconnected");
                }

                @Override
                public void onNullBinding(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_SVC_UNRESOLVED_CALLBACK null");
                }
            }, android.content.Context.BIND_AUTO_CREATE);
            Log.i("GuestApp", "GUEST_SVC_UNRESOLVED_BIND ret=" + missingRet);
            // 探针 B2：组件存在但被禁用（android:enabled=false）。绑定应失败且无回调。
            final android.content.Intent disabled = new android.content.Intent();
            disabled.setClassName(getPackageName(), "com.elegy.guestapp.GuestDisabledService");
            boolean disabledRet = bindService(disabled, new android.content.ServiceConnection() {
                @Override
                public void onServiceConnected(android.content.ComponentName name,
                                               android.os.IBinder service) {
                    Log.i("GuestApp", "GUEST_DISABLED_CALLBACK connected");
                }

                @Override
                public void onServiceDisconnected(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_DISABLED_CALLBACK disconnected");
                }

                @Override
                public void onNullBinding(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_DISABLED_CALLBACK null");
                }
            }, android.content.Context.BIND_AUTO_CREATE);
            Log.i("GuestApp", "GUEST_DISABLED_BIND ret=" + disabledRet);
            // 探针 D：:dispatch 进程从未启动过，用于命中乐观异步派发路径。
            final android.content.Intent dispatch = new android.content.Intent();
            dispatch.setClassName(getPackageName(), "com.elegy.guestapp.GuestDispatchService");
            boolean dispatchRet = bindService(dispatch, new android.content.ServiceConnection() {
                @Override
                public void onServiceConnected(android.content.ComponentName name,
                                               android.os.IBinder service) {
                    Log.i("GuestApp", "GUEST_DISPATCH_CONNECTED_UNEXPECTED name=" + name);
                }

                @Override
                public void onServiceDisconnected(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_DISPATCH_DISCONNECTED name=" + name);
                }

                @Override
                public void onBindingDied(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_DISPATCH_BINDING_DIED name=" + name);
                }
            }, android.content.Context.BIND_AUTO_CREATE);
            Log.i("GuestApp", "GUEST_DISPATCH_BIND ret=" + dispatchRet);

            // 探针 C：跨进程（:remote）服务，保持连接；宿主脚本杀该进程后
            // 应回调 onServiceDisconnected（而不是 onBindingDied）。
            final android.content.Intent remote = new android.content.Intent();
            remote.setClassName(getPackageName(), "com.elegy.guestapp.GuestRemoteService");
            boolean remoteRet = bindService(remote, new android.content.ServiceConnection() {
                @Override
                public void onServiceConnected(android.content.ComponentName name,
                                               android.os.IBinder service) {
                    Log.i("GuestApp", "GUEST_REMOTE_SVC_CONNECTED name=" + name
                            + " pid=" + android.os.Process.myPid()
                            + " alive=" + (service != null && service.isBinderAlive()));
                }

                @Override
                public void onServiceDisconnected(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_REMOTE_SVC_DISCONNECTED name=" + name);
                }

                @Override
                public void onBindingDied(android.content.ComponentName name) {
                    Log.i("GuestApp", "GUEST_REMOTE_SVC_BINDING_DIED name=" + name);
                }
            }, android.content.Context.BIND_AUTO_CREATE);
            Log.i("GuestApp", "GUEST_REMOTE_BIND ret=" + remoteRet);
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_SERVICE_FAIL", t);
        }
        try {
            android.app.job.JobScheduler js = getSystemService(android.app.job.JobScheduler.class);
            int jobId = 2000 + (int) (System.currentTimeMillis() % 1000);
            android.app.job.JobInfo ji = new android.app.job.JobInfo.Builder(jobId,
                    new android.content.ComponentName(getPackageName(),
                            "com.elegy.guestapp.GuestJobService"))
                    .setMinimumLatency(500)
                    .setOverrideDeadline(3000)
                    .build();
            int r = js.schedule(ji);
            Log.i("GuestApp", "GUEST_JOB schedule=" + r);
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_JOB_FAIL", t);
        }
        try {
            android.app.NotificationManager nm =
                    getSystemService(android.app.NotificationManager.class);
            String ch = "guest_channel";
            nm.createNotificationChannel(new android.app.NotificationChannel(
                    ch, "guest", android.app.NotificationManager.IMPORTANCE_LOW));
            android.app.Notification n = new android.app.Notification.Builder(this, ch)
                    .setSmallIcon(android.graphics.drawable.Icon.createWithResource(
                            "android", android.R.drawable.ic_dialog_info))
                    .setContentTitle("guest").setContentText("container").build();
            nm.notify("guest_tag", 7, n);
            nm.notify("cancel_all", 9, n);
            nm.cancelAll();
            nm.notify("guest_tag", 7, n);
            Log.i("GuestApp", "GUEST_CANCEL_ALL done");
            Log.i("GuestApp", "GUEST_NOTIFY ok");
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_NOTIFY_FAIL", t);
        }
        try {
            android.app.AlarmManager am = getSystemService(android.app.AlarmManager.class);
            android.content.Intent alarmIntent = new android.content.Intent();
            alarmIntent.setClassName(getPackageName(), "com.elegy.guestapp.SecondActivity");
            android.app.PendingIntent ap = android.app.PendingIntent.getActivity(
                    this, 12, alarmIntent,
                    android.app.PendingIntent.FLAG_IMMUTABLE
                            | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            am.set(android.app.AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 60000, ap);
            Log.i("GuestApp", "GUEST_ALARM set ok");
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_ALARM_FAIL", t);
        }
        try {
            android.app.AppOpsManager aom = getSystemService(android.app.AppOpsManager.class);
            int mode = aom.noteOpNoThrow("android:vibrate",
                    android.os.Process.myUid(), getPackageName());
            Log.i("GuestApp", "GUEST_APPOPS mode=" + mode);
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_APPOPS_FAIL", t);
        }
        try {
            android.content.pm.ActivityInfo ri = getPackageManager().getReceiverInfo(
                    new android.content.ComponentName(getPackageName(),
                            "com.elegy.guestapp.GuestReceiver"), 0);
            Log.i("GuestApp", "GUEST_PM_RECEIVER ok=" + (ri != null));
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_PM_RECEIVER_FAIL", t);
        }
        try {
            android.content.Intent implicit = new android.content.Intent(
                    "com.elegy.guestapp.ACTION_TEST");
            implicit.addCategory(android.content.Intent.CATEGORY_DEFAULT);
            android.content.pm.ResolveInfo ri = getPackageManager()
                    .resolveActivity(implicit, 0);
            Log.i("GuestApp", "GUEST_RESOLVE_IMPLICIT "
                    + (ri != null && ri.activityInfo != null
                    ? ri.activityInfo.name : "null"));
            java.util.List<android.content.pm.ResolveInfo> list =
                    getPackageManager().queryIntentActivities(implicit, 0);
            Log.i("GuestApp", "GUEST_QUERY_IMPLICIT size=" + list.size()
                    + " first=" + (list.isEmpty() ? "null" : list.get(0).activityInfo.name));
            android.content.Intent target = new android.content.Intent();
            target.setClassName(getPackageName(), "com.elegy.guestapp.SecondActivity");
            android.app.PendingIntent pend = android.app.PendingIntent.getActivity(
                    this, 7, target,
                    android.app.PendingIntent.FLAG_IMMUTABLE
                            | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            Log.i("GuestApp", "GUEST_PENDING created " + pend);
            pend.send();
            Log.i("GuestApp", "GUEST_PENDING sent");
            PiMatrixProbe.run(this, "GUEST_PI_MATRIX");
            piDataProbe("fill-missing", null, "https://fill.example/missing",
                    android.app.PendingIntent.FLAG_MUTABLE);
            piDataProbe("keep-existing", "https://base.example/keep",
                    "https://fill.example/keep", android.app.PendingIntent.FLAG_MUTABLE);
            piDataProbe("immutable-ignore", null, "https://fill.example/immutable",
                    android.app.PendingIntent.FLAG_IMMUTABLE);
            sendPiProbe("immutable", android.app.PendingIntent.FLAG_IMMUTABLE, "imm");
            sendPiProbe("mutable", android.app.PendingIntent.FLAG_MUTABLE, "mut");
            new android.os.Handler(getMainLooper()).postDelayed(() -> {
                android.content.Intent again = new android.content.Intent();
                again.setClassName(getPackageName(), "com.elegy.guestapp.SecondActivity");
                again.setAction("com.elegy.guestapp.ACTION_REINTENT");
                again.addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
                startActivity(again);
                android.content.Intent clip = new android.content.Intent();
                clip.setClassName(getPackageName(), "com.elegy.guestapp.SecondActivity");
                clip.setClipData(android.content.ClipData.newPlainText("clip_probe", "v"));
                startActivity(clip);
            }, 1500);
            android.content.Intent recv = new android.content.Intent(
                    "com.elegy.guestapp.ACTION_RECEIVER");
            java.util.List<android.content.pm.ResolveInfo> receivers =
                    getPackageManager().queryBroadcastReceivers(recv, 0);
            Log.i("GuestApp", "GUEST_QUERY_RECEIVERS size=" + receivers.size());
            android.content.Intent prov = new android.content.Intent(
                    "android.intent.action.VIEW",
                    android.net.Uri.parse("content://com.elegy.guestapp.provider/x"));
            prov.addCategory(android.content.Intent.CATEGORY_DEFAULT);
            java.util.List<android.content.pm.ResolveInfo> providers =
                    getPackageManager().queryIntentContentProviders(prov, 0);
            Log.i("GuestApp", "GUEST_QUERY_PROVIDERS size=" + providers.size());
            android.content.Intent explicit = new android.content.Intent();
            explicit.setClassName(getPackageName(), "com.elegy.guestapp.MainActivity");
            android.content.pm.ResolveInfo re = getPackageManager()
                    .resolveActivity(explicit, 0);
            Log.i("GuestApp", "GUEST_RESOLVE_EXPLICIT "
                    + (re != null && re.activityInfo != null
                    ? re.activityInfo.name : "null"));
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_RESOLVE_FAIL", t);
        }
        String info = "pkg=" + getPackageName()
                + "\nres=" + marker
                + "\nclass=" + getClass().getClassLoader()
                + "\ndataDir=" + getDataDir();
        Log.i("GuestApp", "GUEST_ACTIVITY_ONCREATE " + info.replace('\n', ' '));
        Log.i("GuestApp", "GUEST_RES id=" + getResources().getIdentifier(
                "guest_marker", "string", getPackageName())
                + " src=" + getApplicationInfo().sourceDir
                + " assets=" + getResources().getAssets());
        try {
            android.content.pm.PackageInfo self = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            Log.i("GuestApp", "GUEST_PM_SELF ok ver=" + self.versionName
                    + " src=" + self.applicationInfo.sourceDir);
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_PM_SELF_FAIL", t);
        }
        TextView tv = new TextView(this);
        tv.setTextSize(12f);
        tv.setPadding(24, 48, 24, 24);
        tv.setText(info);
        setContentView(tv);
        // Start the timed sensor probe after this Activity's synchronous smoke work.
        new android.os.Handler(getMainLooper()).post(() -> SensorCallSite.run(this));
        AudioCallSite.maybeRun(this, getIntent());
        CameraCallSite.maybeRun(this);
    }

    private boolean runL2NativeProbe() {
        String run;
        try {
            run = (String) Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class).invoke(null, "debug.container.l2_run");
        } catch (ReflectiveOperationException unavailable) {
            return false;
        }
        if (run == null || !run.matches("l2[0-9a-f]{12}-(off|on)")) return false;
        TextView view = new TextView(this);
        view.setText("L2 native probe");
        setContentView(view);
        try {
            getCacheDir();
            Log.i("GuestApp", "L2_NATIVE " + run + " pid=" + android.os.Process.myPid()
                    + " " + NativeProbe.l2Native(getPackageName()));
        } catch (Throwable error) {
            Log.e("GuestApp", "L2_NATIVE " + run + " FAIL", error);
        }
        return true;
    }

    /**
     * P0-04 证据：列出 Resources 里非系统 ApkAssets 的来源。
     *
     * 固定 FD 加载的 ApkAssets 没有 assetPath（getAssetPath() 为空），只有 friendly
     * debugName；按路径打开的则会带回文件路径。pathLeak 必须为 0。
     */
    private static String assetsProof(android.content.res.Resources res) {
        try {
            Object[] apks = (Object[]) android.content.res.AssetManager.class
                    .getMethod("getApkAssets").invoke(res.getAssets());
            StringBuilder sb = new StringBuilder();
            int guest = 0;
            int leak = 0;
            for (Object a : apks) {
                Class<?> ac = a.getClass();
                if ((Boolean) ac.getMethod("isSystem").invoke(a)) {
                    continue;
                }
                guest++;
                String p = (String) ac.getMethod("getAssetPath").invoke(a);
                if (p == null || p.isEmpty()) {
                    sb.append("fd:").append(ac.getMethod("getDebugName").invoke(a)).append(' ');
                } else {
                    leak++;
                    sb.append("path:").append(p).append(' ');
                }
            }
            return "guest=" + guest + " pathLeak=" + leak + " " + sb;
        } catch (Throwable t) {
            return "guest=-1 pathLeak=-1 err=" + t;
        }
    }

    private void sendPiProbe(String mode, int mutability, String base) {
        try {
            android.content.Intent target = new android.content.Intent();
            target.setClassName(getPackageName(), "com.elegy.guestapp.PiTargetActivity");
            target.putExtra("mode", mode);
            target.putExtra("v", base);
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                    this, mode.hashCode() & 0xffff, target,
                    mutability | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            android.content.Intent fill = new android.content.Intent();
            fill.putExtra("v", "send");
            fill.putExtra("x", "fill");
            pi.send(this, 0, fill);
            Log.i("GuestApp", "GUEST_PI_SENT mode=" + mode);
        } catch (Throwable t) {
            Log.e("GuestApp", "GUEST_PI_FAIL mode=" + mode, t);
        }
    }

    private void piDataProbe(String mode, String base, String fillData, int mutability) {
        try {
            android.content.Intent target = new android.content.Intent();
            target.setClassName(getPackageName(), "com.elegy.guestapp.PiTargetActivity");
            target.putExtra("mode", mode);
            if (base != null) target.setData(android.net.Uri.parse(base));
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                    this, mode.hashCode() & 0xffff, target,
                    mutability | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            android.content.Intent fill = new android.content.Intent();
            fill.setData(android.net.Uri.parse(fillData));
            pi.send(this, 0, fill);
            Log.i("GuestApp", "GUEST_PI_DATA_SENT mode=" + mode);
        } catch (Throwable t) {
            Log.e("GuestApp", "GUEST_PI_DATA_FAIL mode=" + mode, t);
        }
    }

    private static String storageProbeMode() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method g = sp.getDeclaredMethod("get", String.class);
            g.setAccessible(true);
            return (String) g.invoke(null, "debug.container.storage_probe");
        } catch (ReflectiveOperationException | SecurityException ignored) {
            return null;
        }
    }
}

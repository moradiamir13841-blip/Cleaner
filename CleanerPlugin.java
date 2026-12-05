package com.hesab.cleaner;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.os.StatFs;
import android.provider.Settings;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CapacitorPlugin(
    name = "Cleaner",
    permissions = {
        @Permission(alias = "storage", strings = { Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE })
    }
)
public class CleanerPlugin extends Plugin {

    private static final long MB = 1024L * 1024L;
    private static final long BIG = 50 * MB;
    private static final int MAX_DEPTH = 12;

    /** One thread: scan and delete never run at the same time. */
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** Result of the last scan. Only these paths can ever be deleted. */
    private final Map<String, Item> found = new LinkedHashMap<>();

    private static class Item {
        final String path, name, cat;
        final long bytes;
        Item(File f, String cat, long bytes) {
            this.path = f.getAbsolutePath();
            this.name = f.getName();
            this.cat = cat;
            this.bytes = bytes;
        }
    }

    /* ---------- permission ---------- */

    private boolean hasStorage() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return getPermissionState("storage") == PermissionState.GRANTED;
    }

    private void replyPermission(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", hasStorage());
        call.resolve(r);
    }

    @PluginMethod
    public void checkPermission(PluginCall call) { replyPermission(call); }

    @PluginMethod
    public void requestAccess(PluginCall call) {
        if (hasStorage()) { replyPermission(call); return; }
        if (Build.VERSION.SDK_INT >= 30) {
            Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getContext().getPackageName()));
            if (!open(i)) open(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            replyPermission(call);
        } else {
            requestPermissionForAlias("storage", call, "storageCallback");
        }
    }

    @PermissionCallback
    private void storageCallback(PluginCall call) { replyPermission(call); }

    /* ---------- device info ---------- */

    @PluginMethod
    public void deviceInfo(PluginCall call) {
        JSObject r = new JSObject();
        StatFs s = new StatFs(Environment.getDataDirectory().getAbsolutePath());
        r.put("total", s.getTotalBytes());
        r.put("free", s.getAvailableBytes());
        ActivityManager am = (ActivityManager) getContext().getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        r.put("ramTotal", mi.totalMem);
        r.put("ramFree", mi.availMem);
        r.put("lowRam", mi.lowMemory);
        Intent b = getContext().registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        r.put("batteryTemp", b == null ? 0 : b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
        r.put("sdk", Build.VERSION.SDK_INT);
        r.put("android", Build.VERSION.RELEASE);
        r.put("usageAccess", hasUsageAccess());
        r.put("adb", Settings.Global.getInt(getContext().getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1);
        call.resolve(r);
    }

    /* ---------- scan ---------- */

    @PluginMethod
    public void scan(final PluginCall call) {
        if (!hasStorage()) { call.reject("دسترسی به حافظه داده نشده"); return; }
        worker.execute(new Runnable() {
            @Override public void run() {
                try {
                    found.clear();
                    File root = Environment.getExternalStorageDirectory();
                    Map<Long, List<File>> bySize = new HashMap<>();
                    walk(root, root, 0, bySize);
                    scanAppCaches(root);
                    findDuplicates(bySize);
                    JSArray arr = new JSArray();
                    for (Item it : found.values()) {
                        JSObject o = new JSObject();
                        o.put("path", it.path);
                        o.put("name", it.name);
                        o.put("cat", it.cat);
                        o.put("bytes", it.bytes);
                        arr.put(o);
                    }
                    JSObject r = new JSObject();
                    r.put("items", arr);
                    call.resolve(r);
                } catch (Throwable e) {
                    call.reject("اسکن ناموفق بود: " + e.getClass().getSimpleName());
                }
            }
        });
    }

    private static boolean isLink(File f) {
        try {
            File parent = f.getParentFile();
            File c = parent == null ? f : new File(parent.getCanonicalFile(), f.getName());
            return !c.getCanonicalFile().equals(c.getAbsoluteFile());
        } catch (IOException e) { return true; }
    }

    private void add(File f, String cat, long bytes) {
        if (!found.containsKey(f.getAbsolutePath())) found.put(f.getAbsolutePath(), new Item(f, cat, bytes));
    }

    private void walk(File root, File dir, int depth, Map<Long, List<File>> bySize) {
        if (depth > MAX_DEPTH) return;
        File[] list = dir.listFiles();
        if (list == null) return;
        String rel = dir.getAbsolutePath().substring(root.getAbsolutePath().length()).toLowerCase(Locale.ROOT) + "/";
        for (File f : list) {
            if (isLink(f)) continue;
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (f.isDirectory()) {
                // Android/data is handled separately (cache folders only); obb holds game data.
                if (rel.equals("/android/") && (n.equals("data") || n.equals("obb"))) continue;
                if (n.equals(".thumbnails")) {
                    long sz = size(f, 0);
                    if (sz > 0) add(f, "thumbs", sz);
                    continue;
                }
                String[] inside = f.list();
                if (inside != null && inside.length == 0 && depth > 0 && !rel.startsWith("/android/")) {
                    add(f, "empty", 0);
                    continue;
                }
                walk(root, f, depth + 1, bySize);
            } else {
                long len = f.length();
                if (n.endsWith(".tmp") || n.endsWith(".temp") || n.endsWith(".log")) add(f, "temp", len);
                else if (n.endsWith(".apk")) add(f, "apk", len);
                else if (rel.contains("/.statuses/")) { if (!n.equals(".nomedia")) add(f, "status", len); }
                else if (rel.contains("whatsapp") && rel.contains("/sent/")) { if (!n.equals(".nomedia")) add(f, "sent", len); }
                else if (len >= BIG) add(f, "big", len);
                else if (rel.startsWith("/download/")) add(f, "download", len);
                else if (len >= MB && isPersonal(n)) {
                    List<File> g = bySize.get(len);
                    if (g == null) { g = new ArrayList<>(); bySize.put(len, g); }
                    g.add(f);
                }
            }
        }
    }

    private static boolean isPersonal(String n) {
        return n.matches(".*\\.(jpg|jpeg|png|gif|webp|mp4|mkv|3gp|mp3|m4a|ogg|opus|pdf|zip|rar|docx)$");
    }

    private void scanAppCaches(File root) {
        File[] apps = new File(root, "Android/data").listFiles();
        if (apps == null) return; // blocked by Android 11+
        for (File app : apps) {
            if (app.getName().equals(getContext().getPackageName())) continue;
            File cache = new File(app, "cache");
            if (!cache.isDirectory() || isLink(cache)) continue;
            long sz = size(cache, 0);
            if (sz > 100 * 1024) found.put(cache.getAbsolutePath(), new Item(cache, "cache", sz) );
        }
    }

    private void findDuplicates(Map<Long, List<File>> bySize) {
        for (List<File> group : bySize.values()) {
            if (group.size() < 2) continue;
            Map<String, File> first = new HashMap<>();
            for (File f : group) {
                String h = hash(f);
                if (h == null) continue;
                File original = first.get(h);
                if (original == null) first.put(h, f);
                else add(f, "dup", f.length()); // the first copy is never listed
            }
        }
    }

    private static String hash(File f) {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            return Arrays.toString(md.digest());
        } catch (Exception e) { return null; }
    }

    private static long size(File f, int depth) {
        if (f.isFile()) return f.length();
        long s = 0;
        File[] kids = f.listFiles();
        if (kids != null && depth < MAX_DEPTH) for (File k : kids) if (!isLink(k)) s += size(k, depth + 1);
        return s;
    }

    /* ---------- delete ---------- */

    @PluginMethod
    public void deleteItems(final PluginCall call) {
        final JSArray paths = call.getArray("paths");
        if (paths == null) { call.reject("چیزی انتخاب نشده"); return; }
        worker.execute(new Runnable() {
            @Override public void run() {
                long[] freed = {0};
                int ok = 0, fail = 0;
                JSArray removed = new JSArray();
                List<String> gone = new ArrayList<>();
                for (int i = 0; i < paths.length(); i++) {
                    String p = paths.optString(i, "");
                    Item it = found.get(p);
                    if (it == null) { fail++; continue; }
                    File f = new File(p);
                    boolean done;
                    if (it.cat.equals("empty")) done = f.delete(); // fails safely if no longer empty
                    else done = wipe(f, freed, gone, 0);
                    if (done) { ok++; removed.put(p); found.remove(p); }
                    else fail++;
                }
                if (!gone.isEmpty()) MediaScannerConnection.scanFile(getContext(), gone.toArray(new String[0]), null, null);
                JSObject r = new JSObject();
                r.put("freed", freed[0]);
                r.put("ok", ok);
                r.put("fail", fail);
                r.put("removed", removed);
                call.resolve(r);
            }
        });
    }

    private static boolean wipe(File f, long[] freed, List<String> gone, int depth) {
        if (f.isDirectory() && !isLink(f)) {
            File[] kids = f.listFiles();
            if (kids == null || depth > MAX_DEPTH) return false;
            for (File k : kids) wipe(k, freed, gone, depth + 1);
        }
        long len = f.isFile() ? f.length() : 0;
        if (!f.delete()) return false;
        freed[0] += len;
        gone.add(f.getAbsolutePath());
        return true;
    }

    /* ---------- apps ---------- */

    private boolean hasUsageAccess() {
        AppOpsManager ops = (AppOpsManager) getContext().getSystemService(Context.APP_OPS_SERVICE);
        int mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), getContext().getPackageName());
        return mode == AppOpsManager.MODE_ALLOWED;
    }

    @PluginMethod
    public void listApps(final PluginCall call) {
        worker.execute(new Runnable() {
            @Override public void run() {
                try {
                    PackageManager pm = getContext().getPackageManager();
                    String access = Settings.Secure.getString(getContext().getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                    JSArray out = new JSArray();
                    for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
                        if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
                        if (ai.packageName.equals(getContext().getPackageName())) continue;
                        JSObject o = new JSObject();
                        o.put("pkg", ai.packageName);
                        o.put("label", pm.getApplicationLabel(ai).toString());
                        long total = ai.sourceDir == null ? 0 : new File(ai.sourceDir).length();
                        long cache = -1;
                        if (Build.VERSION.SDK_INT >= 26 && hasUsageAccess()) {
                            try {
                                StorageStatsManager m = (StorageStatsManager) getContext().getSystemService(Context.STORAGE_STATS_SERVICE);
                                StorageStats st = m.queryStatsForPackage(ai.storageUuid, ai.packageName, Process.myUserHandle());
                                cache = st.getCacheBytes();
                                total = st.getAppBytes() + st.getDataBytes();
                            } catch (Exception ignored) { }
                        }
                        o.put("bytes", total);
                        o.put("cache", cache);
                        String installer = null;
                        try { installer = pm.getInstallerPackageName(ai.packageName); } catch (Exception ignored) { }
                        o.put("unknownSource", installer == null);
                        JSArray risks = new JSArray();
                        try {
                            PackageInfo pi = pm.getPackageInfo(ai.packageName, PackageManager.GET_PERMISSIONS);
                            if (pi.requestedPermissions != null) {
                                for (int i = 0; i < pi.requestedPermissions.length; i++) {
                                    String p = pi.requestedPermissions[i];
                                    boolean granted = (pi.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0;
                                    if (p.equals(Manifest.permission.READ_SMS) && granted) risks.put("خواندن پیامک");
                                    if (p.equals(Manifest.permission.SYSTEM_ALERT_WINDOW)) risks.put("درخواست نمایش روی برنامه‌ها");
                                }
                            }
                        } catch (Exception ignored) { }
                        if (access != null && access.contains(ai.packageName + "/")) risks.put("سرویس دسترس‌پذیری فعال");
                        o.put("risks", risks);
                        out.put(o);
                    }
                    JSObject r = new JSObject();
                    r.put("apps", out);
                    call.resolve(r);
                } catch (Throwable e) {
                    call.reject("خواندن برنامه‌ها ناموفق بود");
                }
            }
        });
    }

    @PluginMethod
    public void boostRam(final PluginCall call) {
        worker.execute(new Runnable() {
            @Override public void run() {
                ActivityManager am = (ActivityManager) getContext().getSystemService(Context.ACTIVITY_SERVICE);
                ActivityManager.MemoryInfo before = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(before);
                for (ApplicationInfo ai : getContext().getPackageManager().getInstalledApplications(0)) {
                    if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0 || ai.packageName.equals(getContext().getPackageName())) continue;
                    am.killBackgroundProcesses(ai.packageName);
                }
                try { Thread.sleep(800); } catch (InterruptedException ignored) { }
                ActivityManager.MemoryInfo after = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(after);
                JSObject r = new JSObject();
                r.put("freed", Math.max(0, after.availMem - before.availMem));
                call.resolve(r);
            }
        });
    }

    /* ---------- system screens ---------- */

    private boolean open(Intent i) {
        try { getActivity().startActivity(i); return true; }
        catch (Exception e) { return false; }
    }

    @PluginMethod
    public void openScreen(PluginCall call) {
        String type = call.getString("type", "");
        String pkg = call.getString("pkg", "");
        Intent i;
        if (type.equals("app")) i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
        else if (type.equals("uninstall")) i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
        else if (type.equals("usage")) i = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
        else if (type.equals("storage")) i = new Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS);
        else if (type.equals("developer")) i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        else { call.reject("صفحه ناشناخته"); return; }
        if (open(i)) call.resolve();
        else call.reject("این صفحه روی گوشی شما باز نمی‌شود");
    }

    @Override
    protected void handleOnDestroy() { worker.shutdown(); }
}

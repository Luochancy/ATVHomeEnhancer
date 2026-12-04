package com.luocynet.atvhomeenhancer;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.util.AtomicFile;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class HomeHook implements IXposedHookLoadPackage {
    private static final String PKG = "com.google.android.tvlauncher";
    private static final String MAIN = PKG + ".MainActivity";
    private static final String STATE = "luocynet.atvhomeenhancer.state";
    private static final String TAG = "luocynet.atvhomeenhancer.wallpaper";
    private static final String PREFS = "luocynet_atvhomeenhancer";
    private static final String ENDPOINT = "https://cn.bing.com/HPImageArchive.aspx?format=js&idx=0&n=1&mkt=zh-CN";
    private static final int SHADE = 45; // percentage, change here to adjust darkness
    private static final long CHECK = 30 * 60 * 1000L;
    private static Handler UI; // Initialize only after Activity.onResume.
    private static final ExecutorService WORK = Executors.newSingleThreadExecutor();
    private static Bitmap bitmap;
    private static boolean busy;
    private static long nextAttempt;
    private static WeakReference<Session> active = new WeakReference<>(null);

    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam p) {
        if (!PKG.equals(p.packageName) || !PKG.equals(p.processName)) return;
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Activity a = (Activity)p.thisObject;
                    if (!MAIN.equals(a.getClass().getName())) return;
                    try {
                        if (UI == null) UI = new Handler(Looper.getMainLooper());
                        Session s = (Session)XposedHelpers.getAdditionalInstanceField(a, STATE);
                        if (s == null) {
                            s = new Session(a);
                            XposedHelpers.setAdditionalInstanceField(a, STATE, s);
                        }
                        s.resume();
                    } catch (Throwable t) { log(t); }
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) { stop((Activity)p.thisObject, false); }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onDestroy", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) { stop((Activity)p.thisObject, true); }
            });
            XposedBridge.log("ATVHomeEnhancer: hooks installed");
        } catch (Throwable t) { log(t); }
    }
    private static void stop(Activity a, boolean destroy) {
        if (!MAIN.equals(a.getClass().getName())) return;
        try {
            Session s = (Session)XposedHelpers.getAdditionalInstanceField(a, STATE);
            if (s != null) s.pause();
            if (destroy) XposedHelpers.removeAdditionalInstanceField(a, STATE);
        } catch (Throwable t) { log(t); }
    }
    private static void log(Throwable t) {
        XposedBridge.log("ATVHomeEnhancer: " + t);
        XposedBridge.log(t);
    }
    private static View find(Activity a, String name) {
        int id = a.getResources().getIdentifier(name, "id", PKG);
        return id == 0 ? null : a.findViewById(id);
    }
    private static final class Session {
        final Activity activity;
        final View decor;
        boolean running;
        Bitmap displayed;
        ImageView image;
        final ViewTreeObserver.OnGlobalLayoutListener layout = this::apply;
        final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!running) return;
                apply();
                refresh(activity.getApplicationContext());
                UI.postDelayed(this, CHECK);
            }
        };
        Session(Activity a) { activity = a; decor = a.getWindow().getDecorView(); }
        void resume() {
            if (running) return;
            running = true;
            active = new WeakReference<>(this);
            decor.getViewTreeObserver().addOnGlobalLayoutListener(layout);
            UI.post(tick);
        }
        void pause() {
            running = false;
            UI.removeCallbacks(tick);
            if (decor.getViewTreeObserver().isAlive()) decor.getViewTreeObserver().removeOnGlobalLayoutListener(layout);
            if (active.get() == this) active.clear();
        }
        void apply() {
            if (!running || activity.isDestroyed()) return;
            try {
                View search = find(activity, "search_widget");
                if (search != null) {
                    boolean hadFocus = search.hasFocus();
                    if (search instanceof ViewGroup) {
                        ViewGroup g = (ViewGroup)search;
                        if (g.getDescendantFocusability() != ViewGroup.FOCUS_BLOCK_DESCENDANTS)
                            g.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
                    }
                    if (search.isFocusable()) search.setFocusable(false);
                    if (search.getVisibility() != View.GONE) search.setVisibility(View.GONE);
                    if (hadFocus) {
                        View tabs = find(activity, "tab_title_container");
                        View first = tabs instanceof ViewGroup && ((ViewGroup)tabs).getChildCount() > 0 ? ((ViewGroup)tabs).getChildAt(0) : null;
                        if (first == null || !first.requestFocus()) {
                            View settings = find(activity, "settings");
                            if (settings != null) settings.requestFocus();
                        }
                    }
                }
                View bg = find(activity, "home_background");
                View root = find(activity, "home_view");
                if (bitmap == null || !(root instanceof FrameLayout) || bg == null || bg.getParent() != root) return;
                FrameLayout frame = (FrameLayout)root;
                View existing = frame.findViewWithTag(TAG);
                if (existing instanceof ImageView) image = (ImageView)existing;
                else {
                    image = new ImageView(activity);
                    image.setTag(TAG);
                    image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    image.setColorFilter(Color.argb(Math.round(255 * SHADE / 100f), 0, 0, 0));
                    image.setFocusable(false);
                    image.setClickable(false);
                    image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    frame.addView(image, frame.indexOfChild(bg) + 1,
                        new FrameLayout.LayoutParams(-1, -1));
                    displayed = null;
                }
                if (displayed != bitmap) { image.setImageBitmap(bitmap); displayed = bitmap; }
            } catch (Throwable t) { log(t); }
        }
    }
    private static void refresh(Context c) {
        if (busy || SystemClock.elapsedRealtime() < nextAttempt) return;
        String day = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        String saved = c.getSharedPreferences(PREFS, 0).getString("date", "");
        File path = new File(c.getFilesDir(), "atvhomeenhancer.jpg");
        if (bitmap != null && day.equals(saved) && path.isFile()) return;
        busy = true;
        nextAttempt = SystemClock.elapsedRealtime() + CHECK;
        final boolean needCached = bitmap == null;
        WORK.execute(() -> {
            try {
                AtomicFile cache = new AtomicFile(path);
                boolean loaded = !needCached;
                if (needCached) {
                    try (FileInputStream in = cache.openRead()) {
                        Bitmap old = BitmapFactory.decodeStream(in);
                        if (old != null) { publish(old); loaded = true; }
                    } catch (IOException ignored) { }
                }
                if (loaded && day.equals(saved)) return;
                JSONObject json = new JSONObject(new String(fetch(new URL(ENDPOINT), 256 * 1024), "UTF-8"));
                JSONObject data = json.getJSONArray("images").getJSONObject(0);
                String base = data.getString("urlbase");
                if (!base.startsWith("/th?id=OHR.") || !base.matches("/th\\?id=OHR\\.[A-Za-z0-9_.-]+")) throw new IOException("Unexpected Bing image URL");
                byte[] jpg = fetch(new URL("https://cn.bing.com" + base + "_1920x1080.jpg"), 12 * 1024 * 1024);
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(jpg, 0, jpg.length, bounds);
                if (bounds.outWidth < 1 || bounds.outHeight < 1 || bounds.outWidth > 3840 || bounds.outHeight > 2160) throw new IOException("Unexpected image dimensions");
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = bounds.outWidth > 1920 || bounds.outHeight > 1080 ? 2 : 1;
                Bitmap fresh = BitmapFactory.decodeByteArray(jpg, 0, jpg.length, options);
                if (fresh == null) throw new IOException("Cannot decode Bing image");
                FileOutputStream out = cache.startWrite();
                try { if (!fresh.compress(Bitmap.CompressFormat.JPEG, 94, out)) throw new IOException("JPEG encode failed"); cache.finishWrite(out); }
                catch (IOException e) { cache.failWrite(out); throw e; }
                c.getSharedPreferences(PREFS, 0).edit().putString("date", day).apply();
                publish(fresh);
                XposedBridge.log("ATVHomeEnhancer: wallpaper updated " + day);
            } catch (Throwable t) { log(t); }
            finally { UI.post(() -> busy = false); }
        });
    }
    private static void publish(Bitmap next) {
        UI.post(() -> { bitmap = next; Session s = active.get(); if (s != null) s.apply(); });
    }
    private static byte[] fetch(URL url, int max) throws IOException {
        HttpURLConnection conn = (HttpURLConnection)url.openConnection();
        try {
            conn.setConnectTimeout(10000); conn.setReadTimeout(15000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android TV) ATVHomeEnhancer/0.1");
            conn.setInstanceFollowRedirects(true);
            if (conn.getResponseCode() != 200) throw new IOException("HTTP " + conn.getResponseCode());
            URL finalUrl = conn.getURL();
            if (!"https".equals(finalUrl.getProtocol()) || !(finalUrl.getHost().equals("bing.com") || finalUrl.getHost().endsWith(".bing.com"))) throw new IOException("Unexpected redirect");
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192]; int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > max) throw new IOException("Response too large");
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        } finally { conn.disconnect(); }
    }
}

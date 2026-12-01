package com.example.dualpdf;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Choreographer;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    static final int REQ_PICK = 100;
    static final float[][] RATIOS = {{1, 1}, {3, 2}, {2, 3}, {2, 1}, {1, 2}};
    static final String[] RATIO_NAMES = {"Equal (50 / 50)", "Left bigger (60 / 40)",
            "Right bigger (40 / 60)", "Left much bigger (67 / 33)", "Right much bigger (33 / 67)"};

    // =====================================================================
    //  PdfView : custom smooth PDF viewer (draws pages itself)
    // =====================================================================
    static class PdfView extends View {

        interface Callback { void done(boolean ok, String err); }

        static final float[] ZOOM_STEPS = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f, 4f};
        static final String[] THEME_NAMES = {"Normal", "Night", "Sepia"};
        static final float[][] THEME_MATRIX = {
                null,
                {-0.85f, 0, 0, 0, 217, 0, -0.85f, 0, 0, 217, 0, 0, -0.85f, 0, 217, 0, 0, 0, 1, 0},
                {0.95f, 0, 0, 0, 0, 0, 0.90f, 0, 0, 0, 0, 0, 0.70f, 0, 0, 0, 0, 0, 1, 0}
        };
        static final int[] THEME_BG = {0xFF2B2B2B, 0xFF000000, 0xFF2E2820};

        final ExecutorService exec = Executors.newSingleThreadExecutor();
        final float den;
        final int gap;
        final long budget;
        final LruCache<Integer, Bitmap> cache;
        final Set<Integer> pending = Collections.synchronizedSet(new HashSet<Integer>());

        volatile PdfRenderer renderer;
        volatile ParcelFileDescriptor fd;
        volatile int gen = 0;
        volatile int targetW = 800;
        volatile int visFirst = 0, visLast = 0;

        float[] aspect, tops;
        int pageCount;
        float pageW, totalH;
        int lastW, lastH;
        float zoom = 1f;
        float scrollX, scrollY, vy;
        float animX = Float.NaN, animY = Float.NaN;
        int heldDir;
        long heldSince, lastHeld;
        float autoRate;
        int theme;
        boolean active, fav, loading, positioned;
        String src, name;
        Set<Integer> bookmarks = new HashSet<>();
        PdfView partner;
        long hudUntil;
        int startPage;
        float startFrac = Float.NaN;
        int lastShownPage = -1;
        String emptyText = "";
        Runnable onAutoEnd;

        final Paint pagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        final Paint border = new Paint();
        final Paint progPaint = new Paint();
        final Paint hudBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        final Paint bigPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF rect = new RectF();
        final RectF rectHud = new RectF();

        boolean running;
        long lastNs;
        final Choreographer.FrameCallback fc = new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long ns) {
                running = false;
                float dt = lastNs == 0 ? 0.016f : Math.min(0.05f, (ns - lastNs) / 1e9f);
                lastNs = ns;
                if (step(dt)) {
                    running = true;
                    Choreographer.getInstance().postFrameCallback(this);
                } else {
                    lastNs = 0;
                }
            }
        };

        PdfView(Context ctx) {
            super(ctx);
            den = ctx.getResources().getDisplayMetrics().density;
            gap = Math.max(6, (int) (8 * den));
            long max = Runtime.getRuntime().maxMemory();
            budget = Math.max(48L << 20, max / 4);
            cache = new LruCache<Integer, Bitmap>((int) Math.min(budget, 1L << 30)) {
                @Override
                protected int sizeOf(Integer k, Bitmap b) { return b.getByteCount(); }
            };
            pagePaint.setColor(Color.WHITE);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(4 * den);
            hudBg.setColor(0xCC000000);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(17 * ctx.getResources().getDisplayMetrics().scaledDensity);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
            bigPaint.setColor(Color.LTGRAY);
            bigPaint.setTextAlign(Paint.Align.CENTER);
            bigPaint.setTextSize(22 * ctx.getResources().getDisplayMetrics().scaledDensity);
            progPaint.setColor(0xFF2196F3);
        }

        // ------------------------------------------------------------ state
        boolean hasDoc() { return aspect != null && positioned; }

        void showHud() {
            hudUntil = SystemClock.uptimeMillis() + 3000;
            invalidate();
        }

        void applyTheme() {
            float[] m = THEME_MATRIX[theme];
            pagePaint.setColorFilter(m == null ? null : new ColorMatrixColorFilter(new ColorMatrix(m)));
        }

        void setTheme(int t) {
            theme = ((t % THEME_MATRIX.length) + THEME_MATRIX.length) % THEME_MATRIX.length;
            applyTheme();
            showHud();
        }

        String stateString() {
            if (!hasDoc() || src == null) return null;
            int p = pageAt(scrollY + 1);
            float frac = (scrollY - tops[p]) / Math.max(1f, aspect[p] * pageW);
            return p + "," + frac + "," + zoom + "," + theme;
        }

        // ---------------------------------------------------------- loading
        void load(final ParcelFileDescriptor newFd, String s, String n, int page, float frac,
                  float z, int th, final Callback cb) {
            closeDoc();
            src = s;
            name = n;
            startPage = page;
            startFrac = frac;
            zoom = Math.max(0.4f, Math.min(4f, z));
            theme = Math.max(0, Math.min(THEME_MATRIX.length - 1, th));
            applyTheme();
            loading = true;
            positioned = false;
            final int g = gen;
            invalidate();
            exec.execute(new Runnable() {
                @Override
                public void run() {
                    PdfRenderer r = null;
                    try {
                        r = new PdfRenderer(newFd);
                        final int count = r.getPageCount();
                        if (count <= 0) throw new Exception("empty PDF");
                        final float[] asp = new float[count];
                        for (int i = 0; i < count; i++) {
                            PdfRenderer.Page pg = r.openPage(i);
                            asp[i] = (float) pg.getHeight() / Math.max(1, pg.getWidth());
                            pg.close();
                            if (i % 20 == 0 && g != gen) throw new Exception("cancelled");
                        }
                        if (g != gen) throw new Exception("cancelled");
                        renderer = r;
                        fd = newFd;
                        post(new Runnable() {
                            @Override
                            public void run() {
                                if (g != gen) return;
                                aspect = asp;
                                pageCount = count;
                                loading = false;
                                if (getWidth() > 0 && getHeight() > 0) applyStart();
                                else invalidate();
                                cb.done(true, null);
                            }
                        });
                    } catch (final Throwable t) {
                        try { if (r != null) r.close(); } catch (Exception ignored) { }
                        try { newFd.close(); } catch (Exception ignored) { }
                        post(new Runnable() {
                            @Override
                            public void run() {
                                if (g == gen) {
                                    loading = false;
                                    invalidate();
                                    cb.done(false, String.valueOf(t.getMessage()));
                                }
                            }
                        });
                    }
                }
            });
        }

        void closeDoc() {
            gen++;
            final PdfRenderer r = renderer;
            final ParcelFileDescriptor f = fd;
            renderer = null;
            fd = null;
            aspect = null;
            tops = null;
            pageCount = 0;
            positioned = false;
            loading = false;
            cache.evictAll();
            pending.clear();
            heldDir = 0;
            vy = 0;
            animX = Float.NaN;
            animY = Float.NaN;
            autoRate = 0;
            scrollX = 0;
            scrollY = 0;
            src = null;
            name = null;
            lastShownPage = -1;
            if (r != null || f != null) {
                try {
                    exec.execute(new Runnable() {
                        @Override
                        public void run() {
                            try { if (r != null) r.close(); } catch (Exception ignored) { }
                            try { if (f != null) f.close(); } catch (Exception ignored) { }
                        }
                    });
                } catch (Exception ignored) { }
            }
            invalidate();
        }

            void destroy() {
            closeDoc();
            exec.shutdown();
        }

        // ----------------------------------------------------------- layout
        void doLayout() {
            int w = getWidth();
            lastW = w;
            lastH = getHeight();
            pageW = w * zoom;
            if (tops == null || tops.length != pageCount) tops = new float[pageCount];
            float y = gap;
            for (int i = 0; i < pageCount; i++) {
                tops[i] = y;
                y += aspect[i] * pageW + gap;
            }
            totalH = y;
            int cap = (int) Math.sqrt((budget / 3.0 / 4.0) / Math.max(0.5, aspect[0]));
            targetW = Math.max(200, Math.min(Math.min(Math.round(pageW), 4000), cap));
        }

        void applyStart() {
            doLayout();
            int p = Math.max(0, Math.min(startPage, pageCount - 1));
            scrollY = Float.isNaN(startFrac) ? tops[p] - gap : tops[p] + startFrac * aspect[p] * pageW;
            scrollX = Math.max(0, (pageW - getWidth()) / 2f);
            vy = 0;
            animX = Float.NaN;
            animY = Float.NaN;
            positioned = true;
            clamp();
            loadVisible();
            showHud();
        }

        void relayout(float newZoom) {
            if (aspect == null || tops == null || !positioned || getWidth() <= 0) return;
            float cyDoc = scrollY + lastH / 2f;
            int pc = pageAt(cyDoc);
            float frac = (cyDoc - tops[pc]) / Math.max(1f, aspect[pc] * pageW);
            float cxFrac = pageW <= lastW ? 0.5f : (scrollX + lastW / 2f) / pageW;
            zoom = Math.max(0.4f, Math.min(4f, newZoom));
            doLayout();
            scrollY = tops[pc] + frac * aspect[pc] * pageW - getHeight() / 2f;
            scrollX = pageW <= getWidth() ? 0 : cxFrac * pageW - getWidth() / 2f;
            animX = Float.NaN;
            animY = Float.NaN;
            vy = 0;
            clamp();
            loadVisible();
            showHud();
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            super.onSizeChanged(w, h, ow, oh);
            if (w <= 0 || h <= 0 || aspect == null) return;
            if (!positioned) applyStart();
            else relayout(zoom);
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            Choreographer.getInstance().removeFrameCallback(fc);
            running = false;
        }

        int pageAt(float y) {
            if (tops == null || pageCount == 0) return 0;
            int lo = 0, hi = pageCount - 1;
            while (lo < hi) {
                int mid = (lo + hi + 1) >>> 1;
                if (tops[mid] <= y) lo = mid;
                else hi = mid - 1;
            }
            return lo;
        }

        int currentPage() {
            return aspect == null || tops == null ? 0 : pageAt(scrollY + getHeight() / 2f);
        }

        float clampY(float y) {
            return Math.max(0, Math.min(y, Math.max(0, totalH - getHeight())));
        }

        void clamp() {
            float maxY = Math.max(0, totalH - getHeight());
            float maxX = Math.max(0, pageW - getWidth());
            if (scrollY < 0) { scrollY = 0; if (vy < 0) vy = 0; }
            if (scrollY > maxY) { scrollY = maxY; if (vy > 0) vy = 0; }
            if (scrollX < 0) scrollX = 0;
            if (scrollX > maxX) scrollX = maxX;
        }

        // -------------------------------------------------------- rendering
        int renderWidth(int i) {
            int bw = targetW;
            float asp = aspect[i];
            if (bw * asp > 4096) bw = (int) (4096 / asp);
            return Math.max(100, bw);
        }

        void loadVisible() {
            if (aspect == null || !positioned) return;
            int first = pageAt(scrollY);
            int last = pageAt(scrollY + getHeight());
            visFirst = first;
            visLast = last;
            for (int i = first; i <= last; i++) request(i);
            if (first > 0) request(first - 1);
            if (last < pageCount - 1) request(last + 1);
        }

        void request(final int i) {
            if (renderer == null || aspect == null) return;
            final int rw = renderWidth(i);
            Bitmap b = cache.get(i);
            if (b != null && b.getWidth() >= rw * 0.92f && b.getWidth() <= rw * 2f) return;
            if (!pending.add(i)) return;
            final int g = gen;
            try {
                exec.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean posted = false;
                        try {
                            if (g != gen || i < visFirst - 2 || i > visLast + 2) return;
                            PdfRenderer r = renderer;
                            if (r == null) return;
                            PdfRenderer.Page pg = r.openPage(i);
                            Bitmap bmp;
                            try {
                                int bh = Math.max(1, Math.round(rw * (float) pg.getHeight() / pg.getWidth()));
                                bmp = Bitmap.createBitmap(rw, bh, Bitmap.Config.ARGB_8888);
                                bmp.eraseColor(Color.WHITE);
                                pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                            } finally {
                                pg.close();
                            }
                            final Bitmap out = bmp;
                            posted = true;
                            post(new Runnable() {
                                @Override
                                public void run() {
                                    pending.remove(i);
                                    if (g == gen) {
                                        cache.put(i, out);
                                        invalidate();
                                    }
                                }
                            });
                        } catch (Throwable t) {
                            if (t instanceof OutOfMemoryError) {
                                post(new Runnable() {
                                    @Override
                                    public void run() { cache.trimToSize(Math.max(1, cache.size() / 2)); }
                                });
                            }
                        } finally {
                            if (!posted) pending.remove(i);
                        }
                    }
                });
            } catch (Exception e) {
                pending.remove(i);
            }
        }

        // ------------------------------------------------------ animation
        void kick() {
            if (!running) {
                running = true;
                lastNs = 0;
                Choreographer.getInstance().postFrameCallback(fc);
            }
        }

        boolean step(float dt) {
            if (!hasDoc()) return false;
            boolean moving = false;
            float oldY = scrollY;
            long now = SystemClock.uptimeMillis();
            int h = getHeight();

            if (heldDir != 0 && now - lastHeld > 300) heldDir = 0;
            if (heldDir != 0) {
                float t = Math.min(2.5f, (now - heldSince) / 1000f);
                float maxV = h * (1.0f + t * 1.2f);
                vy += (heldDir * maxV - vy) * Math.min(1f, dt * 7f);
                moving = true;
            } else if (Math.abs(vy) > 6f) {
                vy *= (float) Math.exp(-dt * 7f);
                moving = true;
            } else {
                vy = 0;
            }
            scrollY += (vy + autoRate * h) * dt;
            if (autoRate > 0) moving = true;

            if (!Float.isNaN(animY)) {
                float d = animY - scrollY;
                if (Math.abs(d) < 0.6f) {
                    scrollY = animY;
                    animY = Float.NaN;
                } else {
                    scrollY += d * Math.min(1f, dt * 11f);
                    moving = true;
                }
            }
            if (!Float.isNaN(animX)) {
                float d = animX - scrollX;
                if (Math.abs(d) < 0.6f) {
                    scrollX = animX;
                    animX = Float.NaN;
                } else {
                    scrollX += d * Math.min(1f, dt * 11f);
                    moving = true;
                }
            }

            float maxY = Math.max(0, totalH - h);
            if (autoRate > 0 && scrollY >= maxY) {
                autoRate = 0;
                if (onAutoEnd != null) onAutoEnd.run();
            }
            clamp();
            float dy = scrollY - oldY;
            if (partner != null && dy != 0) partner.scrollRaw(dy);
            loadVisible();
            int cp = currentPage();
            if (cp != lastShownPage || (moving && autoRate == 0)) {
                lastShownPage = cp;
                hudUntil = now + 3000;
            }
            invalidate();
            return moving;
        }

        void scrollRaw(float d) {
            if (!hasDoc()) return;
            scrollY += d;
            clamp();
            loadVisible();
            invalidate();
        }

        // ---------------------------------------------------------- actions
        void nudgeY(float d) {
            if (!hasDoc()) return;
            float base = Float.isNaN(animY) ? scrollY : animY;
            animY = clampY(base + d);
            vy = 0;
            heldDir = 0;
            kick();
        }

        void hold(int dir) {
            if (!hasDoc()) return;
            long now = SystemClock.uptimeMillis();
            if (heldDir != dir) {
                heldDir = dir;
                heldSince = now;
            }
            lastHeld = now;
            animY = Float.NaN;
            kick();
        }

        void release() { heldDir = 0; }

        boolean canPan(int dir) {
            float maxX = Math.max(0, pageW - getWidth());
            if (!hasDoc() || maxX <= 1) return false;
            float base = Float.isNaN(animX) ? scrollX : animX;
            return dir < 0 ? base > 1 : base < maxX - 1;
        }

        void panBy(int dir) {
            float maxX = Math.max(0, pageW - getWidth());
            float base = Float.isNaN(animX) ? scrollX : animX;
            animX = Math.max(0, Math.min(maxX, base + dir * getWidth() * 0.3f));
            kick();
        }

        void goPage(int p, boolean animate) {
            if (!hasDoc()) return;
            p = Math.max(0, Math.min(pageCount - 1, p));
            float target = clampY(tops[p] - gap);
            vy = 0;
            heldDir = 0;
            if (animate) {
                animY = target;
                kick();
            } else {
                scrollY = target;
                animY = Float.NaN;
                clamp();
                loadVisible();
                showHud();
            }
        }

        void nextPage() {
            if (!hasDoc()) return;
            float base = Float.isNaN(animY) ? scrollY : animY;
            goPage(pageAt(base + gap + 2) + 1, true);
        }

        void prevPage() {
            if (!hasDoc()) return;
            float base = Float.isNaN(animY) ? scrollY : animY;
            int p = pageAt(base + gap + 2);
            if (base > tops[p] - gap + 24) goPage(p, true);
            else goPage(p - 1, true);
        }

        void zoomStep(int dir) {
            if (!hasDoc()) return;
            float target;
            if (dir > 0) {
                target = ZOOM_STEPS[ZOOM_STEPS.length - 1];
                for (float s : ZOOM_STEPS) {
                    if (s > zoom + 0.01f) { target = s; break; }
                }
            } else {
                target = ZOOM_STEPS[0];
                for (int i = ZOOM_STEPS.length - 1; i >= 0; i--) {
                    if (ZOOM_STEPS[i] < zoom - 0.01f) { target = ZOOM_STEPS[i]; break; }
                }
            }
            relayout(target);
        }

        void setZoom(float z) { relayout(z); }

        void fitPage() {
            if (!hasDoc()) return;
            int p = currentPage();
            float z = (getHeight() - 2f * gap) / (aspect[p] * getWidth());
            relayout(Math.min(z, 1f));
        }

        void setAuto(float rate) {
            autoRate = rate;
            if (rate > 0) kick();
            showHud();
        }

        // ------------------------------------------------------------ drawing
        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            c.drawColor(THEME_BG[theme]);
            if (!hasDoc()) {
                drawCenterText(c, loading ? "Opening..." : emptyText);
            } else {
                float left = pageW <= w ? (w - pageW) / 2f : -scrollX;
                int first = pageAt(scrollY);
                int last = pageAt(scrollY + h);
                for (int i = first; i <= last && i < pageCount; i++) {
                    float top = tops[i] - scrollY;
                    float ph = aspect[i] * pageW;
                    rect.set(Math.round(left), Math.round(top),
                            Math.round(left + pageW), Math.round(top + ph));
                    Bitmap b = cache.get(i);
                    if (b != null) c.drawBitmap(b, null, rect, pagePaint);
                    else c.drawRect(rect, pagePaint);
                }
                drawHud(c, w, h);
            }
            border.setColor(active ? 0xFF2196F3 : 0xFF444444);
            float bw = 4 * den;
            c.drawRect(bw / 2, bw / 2, w - bw / 2, h - bw / 2, border);
        }

        void drawCenterText(Canvas c, String s) {
            String[] lines = s.split("\n");
            float lh = bigPaint.getTextSize() * 1.4f;
            float y = getHeight() / 2f - lh * lines.length / 2f + lh * 0.8f;
            for (String l : lines) {
                c.drawText(l, getWidth() / 2f, y, bigPaint);
                y += lh;
            }
        }

        void drawHud(Canvas c, int w, int h) {
            float maxY = Math.max(1, totalH - h);
            float prog = Math.max(0, Math.min(1, scrollY / maxY));
            c.drawRect(0, h - 6 * den, w * prog, h - 2 * den, progPaint);

            long now = SystemClock.uptimeMillis();
            int a = 0;
            if (now < hudUntil) a = 255;
            else if (now < hudUntil + 400) a = (int) (255 * (hudUntil + 400 - now) / 400f);
            if (a <= 0) return;

            int cur = currentPage();
            StringBuilder sb = new StringBuilder();
            if (fav) sb.append("\u2605 ");
            sb.append(name == null ? "" : name).append("   |   ")
                    .append(cur + 1).append("/").append(pageCount).append("   |   ")
                    .append(Math.round(zoom * 100)).append("%");
            if (bookmarks.contains(cur)) sb.append("   |   Bookmarked");
            if (theme != 0) sb.append("   |   ").append(THEME_NAMES[theme]);
            if (autoRate > 0) sb.append("   |   Auto");
            CharSequence t = TextUtils.ellipsize(sb.toString(), textPaint, w - 60 * den,
                    TextUtils.TruncateAt.END);
            float tw = textPaint.measureText(t, 0, t.length());
            float pad = 10 * den;
            float th = textPaint.getTextSize();
            float bottom = h - 14 * den;
            rectHud.set((w - tw) / 2f - pad, bottom - th - 2 * pad, (w + tw) / 2f + pad, bottom);
            hudBg.setAlpha((int) (0xCC * a / 255f));
            textPaint.setAlpha(a);
            c.drawRoundRect(rectHud, 8 * den, 8 * den, hudBg);
            c.drawText(t, 0, t.length(), (w - tw) / 2f, bottom - pad - textPaint.descent(), textPaint);
            if (now < hudUntil) postInvalidateDelayed(hudUntil - now + 5);
            else postInvalidateOnAnimation();
        }
    }

    // =====================================================================
    //  Activity
    // =====================================================================
    PdfView[] views = new PdfView[2];
    int active = 0, ratioIdx = 0, pickTarget = 0;
    boolean focusMode = false, sync = false, restored = false;
    float lastAuto = 0.06f;
    SharedPreferences prefs;
    LinearLayout root;

    class Opts {
        final List<String> n = new ArrayList<>();
        final List<Runnable> a = new ArrayList<>();

        Opts add(String s, Runnable r) {
            n.add(s);
            a.add(r);
            return this;
        }

        void show(String title) {
            new AlertDialog.Builder(MainActivity.this).setTitle(title)
                    .setItems(n.toArray(new String[0]), (di, w) -> a.get(w).run())
                    .setNegativeButton("Close", null).show();
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("dualpdf", MODE_PRIVATE);
        active = prefs.getInt("active", 0);
        ratioIdx = Math.max(0, Math.min(RATIOS.length - 1, prefs.getInt("ratio", 0)));
        sync = prefs.getBoolean("sync", false);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(0xFF111111);
        for (int i = 0; i < 2; i++) {
            PdfView v = new PdfView(this);
            v.emptyText = (i == 0 ? "LEFT PANE" : "RIGHT PANE")
                    + "\n\nPress OK to open the menu\nthen choose a PDF";
            v.onAutoEnd = () -> toast("Auto-scroll finished");
            views[i] = v;
            root.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        }
        setContentView(root);
        applyLayout();

        if (Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, 1);
        } else {
            restoreSession();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) restoreSession();
        else toast("Storage permission denied");
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveSession();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
               for (PdfView v : views) v.destroy();
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ------------------------------------------------------------ layout
    void applyLayout() {
        float[] r = RATIOS[ratioIdx];
        for (int i = 0; i < 2; i++) {
            PdfView v = views[i];
            v.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, r[i]));
            v.setVisibility(!focusMode || i == active ? View.VISIBLE : View.GONE);
            v.active = (i == active);
            v.invalidate();
        }
        applySync();
    }

    void applySync() {
        for (PdfView v : views) v.partner = null;
        if (sync) views[active].partner = views[1 - active];
    }

    void switchTo(int i) {
        active = i;
        prefs.edit().putInt("active", active).apply();
        applyLayout();
        views[i].showHud();
    }

    @Override
    public void onBackPressed() {
        if (focusMode) {
            focusMode = false;
            applyLayout();
        } else {
            super.onBackPressed();
        }
    }

    // -------------------------------------------------------------- keys
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        boolean up = e.getAction() == KeyEvent.ACTION_UP;
        boolean first = down && e.getRepeatCount() == 0;
        PdfView v = views[active];

        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) {
            if (first && v.hasDoc()) v.goPage(v.pageCount * (code - KeyEvent.KEYCODE_0) / 10, true);
            return true;
        }

        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN: {
                int dir = code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1;
                if (down) {
                    if (first) v.nudgeY(dir * v.getHeight() * 0.25f);
                    else v.hold(dir);
                } else if (up) {
                    v.release();
                }
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT: {
                int dir = code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1;
                if (down) {
                    if (v.canPan(dir)) v.panBy(dir);
                    else if (first) switchTo(dir < 0 ? 0 : 1);
                }
                return true;
            }
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (down) v.nextPage();
                return true;
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (down) v.prevPage();
                return true;
            case KeyEvent.KEYCODE_ZOOM_IN:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_PROG_YELLOW:
            case KeyEvent.KEYCODE_PLUS:
            case KeyEvent.KEYCODE_NUMPAD_ADD:
                if (first) v.zoomStep(1);
                return true;
            case KeyEvent.KEYCODE_ZOOM_OUT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_PROG_GREEN:
            case KeyEvent.KEYCODE_MINUS:
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT:
                if (first) v.zoomStep(-1);
                return true;
            case KeyEvent.KEYCODE_PROG_RED:
                if (first) toggleSync();
                return true;
            case KeyEvent.KEYCODE_PROG_BLUE:
                if (first && v.hasDoc()) v.setTheme(v.theme + 1);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (first) toggleAuto();
                return true;
            case KeyEvent.KEYCODE_INFO:
                if (first) v.showHud();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_MENU:
                if (first) showMenu();
                return true;
        }
        return super.dispatchKeyEvent(e);
    }

    void toggleSync() {
        sync = !sync;
        prefs.edit().putBoolean("sync", sync).apply();
        applySync();
        toast(sync ? "Sync scrolling ON (both panes scroll together)" : "Sync scrolling OFF");
    }

    void toggleAuto() {
        PdfView v = views[active];
        if (!v.hasDoc()) return;
        if (v.autoRate > 0) {
            v.setAuto(0);
            toast("Auto-scroll OFF");
        } else {
            v.setAuto(lastAuto);
            toast("Auto-scroll ON");
        }
    }

    // -------------------------------------------------------------- menus
    void showMenu() {
        final PdfView v = views[active];
        Opts m = new Opts();
        m.add("Open PDF: browse this TV", () -> browse(null));
        m.add("Open PDF: TV file manager", () -> systemPicker());
        m.add("Library: Recent / Favourites / All PDFs", () -> showLibrary());
        if (v.hasDoc()) {
            m.add("Go to page...", () -> showGoTo());
            m.add("Bookmarks", () -> showBookmarks());
            m.add("Zoom...", () -> showZoomMenu());
            m.add("Reading mode (Normal / Night / Sepia)", () -> showThemeMenu());
            m.add("Auto-scroll...", () -> showAutoMenu());
            m.add(v.fav ? "Remove from favourites" : "Add to favourites", () -> {
                boolean now = toggleFav(v.src);
                refreshMeta(v);
                v.showHud();
                toast(now ? "Added to favourites" : "Removed from favourites");
            });
            m.add("Close this PDF", () -> {
                saveState(v);
                v.closeDoc();
                refreshMeta(v);
                saveSession();
            });
        }
        m.add("Sync scrolling: " + (sync ? "ON  (tap to turn off)" : "OFF  (tap to turn on)"), () -> toggleSync());
        m.add("Layout and panes...", () -> showLayoutMenu());
        m.add("Help", () -> showHelp());
        m.show(active == 0 ? "LEFT pane" : "RIGHT pane");
    }

    void showLayoutMenu() {
        Opts m = new Opts();
        m.add(focusMode ? "Show both panes" : "Focus this pane (full screen)", () -> {
            focusMode = !focusMode;
            applyLayout();
        });
        m.add("Swap left and right PDFs", () -> swapPanes());
        for (int i = 0; i < RATIOS.length; i++) {
            final int k = i;
            m.add("Pane size: " + RATIO_NAMES[i] + (i == ratioIdx ? "  (current)" : ""), () -> {
                ratioIdx = k;
                prefs.edit().putInt("ratio", k).apply();
                focusMode = false;
                applyLayout();
            });
        }
        m.show("Layout");
    }

    void showZoomMenu() {
        final PdfView v = views[active];
        Opts m = new Opts();
        m.add("Fit width (100%)", () -> v.setZoom(1f));
        m.add("Fit whole page", () -> v.fitPage());
        for (final float z : PdfView.ZOOM_STEPS) {
            m.add(Math.round(z * 100) + "%", () -> v.setZoom(z));
        }
        m.show("Zoom (now " + Math.round(v.zoom * 100) + "%)");
    }

    void showThemeMenu() {
        final PdfView v = views[active];
        Opts m = new Opts();
        String[] desc = {"Normal (white paper)", "Night (dark, easy on eyes)", "Sepia (warm paper)"};
        for (int i = 0; i < desc.length; i++) {
            final int k = i;
            m.add(desc[i] + (v.theme == i ? "  (current)" : ""), () -> v.setTheme(k));
        }
        m.show("Reading mode");
    }

    void showAutoMenu() {
        final PdfView v = views[active];
        Opts m = new Opts();
        m.add("Off", () -> v.setAuto(0));
        String[] names = {"Very slow", "Slow", "Medium", "Fast", "Very fast"};
        final float[] rates = {0.015f, 0.03f, 0.06f, 0.12f, 0.25f};
        for (int i = 0; i < names.length; i++) {
            final float r = rates[i];
            m.add(names[i], () -> {
                lastAuto = r;
                v.setAuto(r);
            });
        }
        m.show("Auto-scroll (Play/Pause key toggles)");
    }

    void showGoTo() {
        final PdfView v = views[active];
        final int n = v.pageCount;
        Opts m = new Opts();
        m.add("Type a page number...", () -> typePage(v));
        m.add("First page", () -> v.goPage(0, true));
        m.add("Last page", () -> v.goPage(n - 1, true));
        m.add("Halfway", () -> v.goPage(n / 2, true));
        m.add("Forward 10 pages", () -> v.goPage(v.currentPage() + 10, true));
        m.add("Back 10 pages", () -> v.goPage(v.currentPage() - 10, true));
        m.add("Forward 50 pages", () -> v.goPage(v.currentPage() + 50, true));
        m.add("Back 50 pages", () -> v.goPage(v.currentPage() - 50, true));
        m.show("Go to page (now " + (v.currentPage() + 1) + " of " + n + ")");
    }

    void typePage(final PdfView v) {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setSingleLine(true);
        et.setHint("1 - " + v.pageCount);
        new AlertDialog.Builder(this).setTitle("Go to page").setView(et)
                .setPositiveButton("Go", (di, w) -> {
                    try {
                        int p = Integer.parseInt(et.getText().toString().trim());
                        v.goPage(p - 1, true);
                    } catch (Exception ex) {
                        toast("Please type a number");
                    }
                })
                .setNegativeButton("Cancel", null).show();
    }

    void showHelp() {
        new AlertDialog.Builder(this).setTitle("Controls")
                .setMessage("UP / DOWN: scroll (tap = glide, hold = speed up)\n"
                        + "LEFT / RIGHT: pan when zoomed, otherwise switch pane\n"
                        + "OK or MENU: open this menu\n"
                        + "CH+ / CH- (or Page Up/Down): previous / next page\n"
                        + "Fast-forward / Rewind: zoom in / out\n"
                        + "Play/Pause: auto-scroll on / off\n"
                        + "Red: sync scrolling, Green/Yellow: zoom, Blue: reading mode\n"
                        + "Number keys: jump to 0%-90% of the book\n"
                        + "BACK: leave full-screen pane, or exit")
                .setPositiveButton("OK", null).show();
    }

    // ----------------------------------------------------------- bookmarks
    Set<Integer> loadBm(String src) {
        Set<Integer> s = new HashSet<>();
        String t = prefs.getString("bm:" + src, "");
        if (!t.isEmpty()) {
            for (String x : t.split(",")) {
                try {
                    s.add(Integer.parseInt(x.trim()));
                } catch (Exception ignored) { }
            }
        }
        return s;
    }

    void saveBm(String src, Set<Integer> s) {
        List<String> l = new ArrayList<>();
        for (int p : new TreeSet<>(s)) l.add(String.valueOf(p));
        prefs.edit().putString("bm:" + src, TextUtils.join(",", l)).apply();
    }

    void showBookmarks() {
        final PdfView v = views[active];
        final int cur = v.currentPage();
        Opts m = new Opts();
        final boolean has = v.bookmarks.contains(cur);
        m.add(has ? "Remove bookmark from page " + (cur + 1) : "Bookmark page " + (cur + 1), () -> {
            Set<Integer> s = new HashSet<>(v.bookmarks);
            if (!s.remove(cur)) s.add(cur);
            v.bookmarks = s;
            saveBm(v.src, s);
            v.showHud();
            toast(has ? "Bookmark removed" : "Page bookmarked");
        });
        for (final int p : new TreeSet<>(v.bookmarks)) {
            m.add("Go to bookmark: page " + (p + 1), () -> v.goPage(p, true));
        }
        if (!v.bookmarks.isEmpty()) {
            m.add("Clear all bookmarks in this book", () -> {
                v.bookmarks = new HashSet<>();
                saveBm(v.src, v.bookmarks);
                v.showHud();
            });
        }
        m.show("Bookmarks");
    }

    // ------------------------------------------------------------ library
    void showLibrary() {
        Opts m = new Opts();
        m.add("Recent books", () -> showList("Recent books", recents(), "No recent books yet"));
        m.add("Favourite books", () -> {
            List<String> l = new ArrayList<>(favs());
            Collections.sort(l, (a, b) -> nameOf(a).compareToIgnoreCase(nameOf(b)));
            showList("Favourite books", l, "No favourites yet");
        });
        m.add("Scan TV for ALL PDFs", () -> scanAll());
        m.show("Library");
    }

    void showList(String title, final List<String> srcs, String emptyMsg) {
        if (srcs.isEmpty()) {
            toast(emptyMsg);
            return;
        }
        final int target = active;
        String[] names = new String[srcs.size()];
        for (int i = 0; i < srcs.size(); i++) {
            String s = srcs.get(i);
            String pg = "";
            String st = prefs.getString("state:" + s, null);
            if (st != null) {
                try {
                    pg = "   (page " + (Integer.parseInt(st.split(",")[0]) + 1) + ")";
                } catch (Exception ignored) { }
            }
            names[i] = (isFav(s) ? "\u2605 " : "") + nameOf(s) + pg;
        }
        new AlertDialog.Builder(this).setTitle(title)
                .setItems(names, (di, w) -> open(target, srcs.get(w)))
                .setNegativeButton("Cancel", null).show();
    }

    List<File> storageRoots() {
        List<File> r = new ArrayList<>();
        r.add(Environment.getExternalStorageDirectory());
        File[] vols = new File("/storage").listFiles();
        if (vols != null) {
            for (File f : vols) {
                String n = f.getName();
                if (n.equals("emulated") || n.equals("self")) continue;
                if (f.isDirectory() && f.canRead()) r.add(f);
            }
        }
        return r;
    }

    void scan(File dir, int depth, List<File> out) {
        if (depth > 8 || out.size() >= 1500) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            String n = f.getName();
            if (f.isDirectory()) {
                if (!n.startsWith(".") && !n.equals("Android")) scan(f, depth + 1, out);
            } else if (n.toLowerCase().endsWith(".pdf")) {
                out.add(f);
            }
        }
    }

    void scanAll() {
        final int target = active;
        toast("Scanning for PDFs... please wait");
        new Thread(() -> {
            final List<File> found = new ArrayList<>();
            for (File rt : storageRoots()) scan(rt, 0, found);
            Collections.sort(found, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            runOnUiThread(() -> {
                if (found.isEmpty()) {
                    toast("No PDFs found");
                    return;
                }
                String[] names = new String[found.size()];
                for (int i = 0; i < names.length; i++) {
                    File f = found.get(i);
                    File par = f.getParentFile();
                    names[i] = f.getName() + "   (" + (par == null ? "" : par.getName()) + ")";
                }
                new AlertDialog.Builder(this).setTitle("All PDFs (" + found.size() + ")")
                        .setItems(names, (di, w) -> open(target, found.get(w).getAbsolutePath()))
                        .setNegativeButton("Cancel", null).show();
            });
        }).start();
    }

    // -------------------------------------------------------- file picking
    File defaultDir() {
        String last = prefs.getString("lastdir", null);
        if (last != null && new File(last).isDirectory()) return new File(last);
        File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (dl.isDirectory()) return dl;
        return Environment.getExternalStorageDirectory();
    }

    String fmtSize(long b) {
        if (b < 1024 * 1024) return (b / 1024) + " KB";
        return String.format(Locale.US, "%.1f MB", b / 1048576.0);
    }

    void browseRoots() {
        Opts m = new Opts();
        final File internal = Environment.getExternalStorageDirectory();
        for (final File f : storageRoots()) {
            m.add(f.equals(internal) ? "Internal storage" : "Drive: " + f.getName(), () -> browse(f));
        }
        final File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        m.add("Download folder", () -> browse(dl));
        m.show("Storage");
    }

    void browse(File dirIn) {
        final File dir = (dirIn == null || !dirIn.isDirectory()) ? defaultDir() : dirIn;
        prefs.edit().putString("lastdir", dir.getAbsolutePath()).apply();
        final int target = active;

        File[] files = dir.listFiles();
        List<File> dirs = new ArrayList<>();
        List<File> pdfs = new ArrayList<>();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) {
                    if (!f.getName().startsWith(".")) dirs.add(f);
                } else if (f.getName().toLowerCase().endsWith(".pdf")) {
                    pdfs.add(f);
                }
            }
        } else {
            toast("Cannot read this folder (storage permission?)");
        }
        Collections.sort(dirs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        Collections.sort(pdfs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));

        final List<File> entries = new ArrayList<>();
        List<String> names = new ArrayList<>();
        entries.add(null);
        names.add("[Storage devices / USB drives]");
        File parent = dir.getParentFile();
        if (parent != null && parent.canRead() && !dir.equals(Environment.getExternalStorageDirectory())) {
            entries.add(parent);
            names.add("[..]  Up one folder");
        }
        for (File d2 : dirs) {
            entries.add(d2);
            names.add("[Folder]  " + d2.getName());
        }
        for (File f : pdfs) {
            entries.add(f);
            names.add(f.getName() + "   (" + fmtSize(f.length()) + ")");
        }

        new AlertDialog.Builder(this).setTitle(dir.getAbsolutePath())
                .setItems(names.toArray(new String[0]), (di, which) -> {
                    File f = entries.get(which);
                    if (f == null) browseRoots();
                    else if (f.isDirectory()) browse(f);
                    else open(target, f.getAbsolutePath());
                })
                .setNegativeButton("Cancel", null).show();
    }

    void systemPicker() {
        pickTarget = active;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/pdf");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception ex) {
            toast("This TV has no file manager app. Use 'browse this TV' instead.");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            Uri u = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            open(pickTarget, u.toString());
        }
    }

    // ------------------------------------------------------- open / close
    String nameOf(String src) {
        if (src.startsWith("content://")) {
            Cursor c = null;
            try {
                c = getContentResolver().query(Uri.parse(src), null, null, null, null);
                if (c != null && c.moveToFirst()) {
                    int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (i >= 0) return c.getString(i);
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.close();
            }
            String s = Uri.parse(src).getLastPathSegment();
            return s == null ? src : s;
        }
        return new File(src).getName();
    }

    void open(int idx, String src) {
        PdfView v = views[idx];
        saveState(v);
        int page = 0, theme = 0;
        float frac = Float.NaN, zoom = 1f;
        String st = prefs.getString("state:" + src, null);
        if (st != null) {
            try {
                String[] a = st.split(",");
                int p = Integer.parseInt(a[0]);
                float f = Float.parseFloat(a[1]);
                float z = Float.parseFloat(a[2]);
                int t = Integer.parseInt(a[3]);
                page = p;
                frac = f;
                zoom = z;
                theme = t;
            } catch (Exception ignored) { }
        }
        openSource(idx, src, page, frac, zoom, theme, null);
    }

    void openSource(final int idx, final String src, final int page, final float frac,
                    final float zoom, final int theme, final File override) {
        final PdfView v = views[idx];
        ParcelFileDescriptor fd;
        try {
            if (override != null)
                fd = ParcelFileDescriptor.open(override, ParcelFileDescriptor.MODE_READ_ONLY);
            else if (src.startsWith("content://"))
                fd = getContentResolver().openFileDescriptor(Uri.parse(src), "r");
            else
                fd = ParcelFileDescriptor.open(new File(src), ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (Exception ex) {
            toast("Cannot open: " + ex.getMessage());
            return;
        }
        if (fd == null) {
            toast("Cannot open this file");
            return;
        }
        v.load(fd, src, nameOf(src), page, frac, zoom, theme, new PdfView.Callback() {
            @Override
            public void done(boolean ok, String err) {
                if (ok) {
                    refreshMeta(v);
                    addRecent(src);
                    saveSession();
                    applySync();
                } else if (override == null && src.startsWith("content://")) {
                    copyThenOpen(idx, src, page, frac, zoom, theme);
                } else {
                    toast("Cannot open this PDF (" + err + ")");
                }
            }
        });
    }

    void copyThenOpen(final int idx, final String src, final int page, final float frac,
                      final float zoom, final int theme) {
        toast("Preparing file...");
        new Thread(() -> {
            try {
                File out = new File(getCacheDir(), "open" + idx + ".pdf");
                InputStream in = getContentResolver().openInputStream(Uri.parse(src));
                OutputStream os = new FileOutputStream(out);
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.close();
                in.close();
                runOnUiThread(() -> openSource(idx, src, page, frac, zoom, theme, out));
            } catch (Exception ex) {
                final String msg = String.valueOf(ex.getMessage());
                runOnUiThread(() -> toast("Cannot open: " + msg));
            }
        }).start();
    }

    void swapPanes() {
        PdfView a = views[0], b = views[1];
        final String sa = a.src, sb = b.src;
        saveState(a);
        saveState(b);
        if (sb != null) open(0, sb);
        else {
            a.closeDoc();
            refreshMeta(a);
        }
        if (sa != null) open(1, sa);
        else {
            b.closeDoc();
            refreshMeta(b);
        }
    }

    // -------------------------------------------- memory / favourites / recents
    void refreshMeta(PdfView v) {
        v.fav = v.src != null && favs().contains(v.src);
        v.bookmarks = v.src == null ? new HashSet<Integer>() : loadBm(v.src);
        v.invalidate();
    }

    void saveState(PdfView v) {
        String st = v.stateString();
        if (st != null && v.src != null) prefs.edit().putString("state:" + v.src, st).apply();
    }

    void saveSession() {
        if (!restored) return;
        SharedPreferences.Editor ed = prefs.edit();
        for (int i = 0; i < 2; i++) {
            PdfView v = views[i];
            String st = v.stateString();
            if (v.src != null) {
                ed.putString("p" + i, v.src);
                if (st != null) ed.putString("state:" + v.src, st);
            } else {
                ed.remove("p" + i);
            }
        }
        ed.putInt("active", active);
        ed.apply();
    }

    void restoreSession() {
        for (int i = 0; i < 2; i++) {
            String s = prefs.getString("p" + i, null);
            if (s == null) continue;
            if (!s.startsWith("content://") && !new File(s).exists()) continue;
            open(i, s);
        }
        restored = true;
    }

    Set<Integer> dummy() { return null; }

    Set<String> favs() {
        return new HashSet<>(prefs.getStringSet("favs", new HashSet<String>()));
    }

    boolean isFav(String src) { return src != null && favs().contains(src); }

    boolean toggleFav(String src) {
        Set<String> s = favs();
        boolean added = !s.remove(src);
        if (added) s.add(src);
        prefs.edit().putStringSet("favs", s).apply();
        return added;
    }

    List<String> recents() {
        String s = prefs.getString("recent", "");
        List<String> l = new ArrayList<>();
        if (!s.isEmpty()) {
            for (String x : s.split("\n")) l.add(x);
        }
        return l;
    }

    void addRecent(String src) {
        List<String> l = recents();
        l.remove(src);
        l.add(0, src);
        while (l.size() > 15) l.remove(l.size() - 1);
        prefs.edit().putString("recent", TextUtils.join("\n", l)).apply();
    }
}

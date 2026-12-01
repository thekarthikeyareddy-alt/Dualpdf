package com.example.dualpdf;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {

    static final int REQ_PICK = 100;
    static final float[] ZOOMS = {1.0f, 1.25f, 1.5f, 2.0f, 2.5f};
    static final int MAX_BMP_WIDTH = 2000;
    static final int BLUE = 0xFF2196F3;
    static final int GREY = 0xFF555555;

    class Pane {
        FrameLayout wrapper, clip;
        ListView list;
        TextView label, hint;
        PdfRenderer renderer;
        ParcelFileDescriptor fd;
        LruCache<Integer, Bitmap> cache = new LruCache<>(4);
        String src, name;
        int zoomIdx = 0, curPage = 0, viewW = 0, pageW = 0, panX = 0;
    }

    Pane[] panes = new Pane[2];
    int active = 0;
    boolean focusMode = false;
    int pickTarget = 0;
    SharedPreferences prefs;

    // ---------------------------------------------------------------- setup

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("dualpdf", MODE_PRIVATE);
        active = prefs.getInt("active", 0);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(0xFF111111);

        for (int i = 0; i < 2; i++) {
            final Pane p = new Pane();
            p.wrapper = new FrameLayout(this);
            p.wrapper.setPadding(8, 8, 8, 8);

            p.clip = new FrameLayout(this);
            p.clip.setBackgroundColor(0xFF222222);

            p.list = new ListView(this);
            p.list.setFocusable(false);
            p.list.setDivider(null);
            p.list.setOverScrollMode(View.OVER_SCROLL_NEVER);
            p.list.setVerticalScrollBarEnabled(false);
            p.list.setOnScrollListener(new AbsListView.OnScrollListener() {
                public void onScrollStateChanged(AbsListView v, int s) { }
                public void onScroll(AbsListView v, int first, int vis, int total) {
                    if (p.renderer == null) return;
                    p.curPage = first;
                    updateLabel(p);
                }
            });

            p.hint = new TextView(this);
            p.hint.setText((i == 0 ? "LEFT PANE" : "RIGHT PANE")
                    + "\n\nPress OK to open the menu\nthen choose a PDF");
            p.hint.setTextColor(Color.LTGRAY);
            p.hint.setTextSize(22);
            p.hint.setGravity(Gravity.CENTER);

            p.label = new TextView(this);
            p.label.setTextColor(Color.WHITE);
            p.label.setBackgroundColor(0xBB000000);
            p.label.setTextSize(14);
            p.label.setPadding(14, 6, 14, 6);
            p.label.setVisibility(View.GONE);

            p.clip.addView(p.list, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            p.clip.addView(p.hint, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            p.clip.addView(p.label, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.END));
            p.wrapper.addView(p.clip, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            root.addView(p.wrapper, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            panes[i] = p;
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

    void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------- layout / panes

    void applyLayout() {
        int total = getResources().getDisplayMetrics().widthPixels;
        for (int i = 0; i < 2; i++) {
            Pane p = panes[i];
            boolean show = !focusMode || i == active;
            p.wrapper.setVisibility(show ? View.VISIBLE : View.GONE);
            p.wrapper.setBackgroundColor(i == active ? BLUE : GREY);
            int w = (focusMode ? total : total / 2) - 16;
            if (show && w != p.viewW) {
                p.viewW = w;
                resize(p, p.curPage);
            }
        }
    }

    void switchTo(int i) {
        active = i;
        prefs.edit().putInt("active", active).apply();
        applyLayout();
    }

    void resize(final Pane p, final int pos) {
        if (p.viewW == 0) return;
        p.pageW = (int) (p.viewW * ZOOMS[p.zoomIdx]);
        p.cache.evictAll();
        p.list.setLayoutParams(new FrameLayout.LayoutParams(
                p.pageW, ViewGroup.LayoutParams.MATCH_PARENT));
        p.panX = Math.max(0, Math.min(p.panX, p.pageW - p.viewW));
        p.list.setTranslationX(-p.panX);
        if (p.list.getAdapter() != null) {
            ((BaseAdapter) p.list.getAdapter()).notifyDataSetChanged();
            p.list.post(new Runnable() {
                public void run() { p.list.setSelectionFromTop(pos, 0); }
            });
        }
        updateLabel(p);
    }

    void updateLabel(Pane p) {
        if (p.renderer == null) {
            p.label.setVisibility(View.GONE);
            p.hint.setVisibility(View.VISIBLE);
            return;
        }
        p.hint.setVisibility(View.GONE);
        p.label.setVisibility(View.VISIBLE);
        p.label.setText((isFav(p.src) ? "\u2605 " : "") + p.name + "   |   "
                + (p.curPage + 1) + "/" + p.renderer.getPageCount() + "   |   "
                + (int) (ZOOMS[p.zoomIdx] * 100) + "%");
    }

    boolean panPane(Pane p, int dir) {
        int max = p.pageW - p.viewW;
        if (max <= 0) return false;
        int n = Math.max(0, Math.min(max, p.panX + dir * (p.viewW / 3)));
        if (n == p.panX) return false;
        p.panX = n;
        p.list.setTranslationX(-p.panX);
        return true;
    }

    void setZoom(int n) {
        Pane p = panes[active];
        if (p.renderer == null) return;
        if (n < 0) { toast("Minimum zoom"); n = 0; }
        if (n > ZOOMS.length - 1) { toast("Maximum zoom"); n = ZOOMS.length - 1; }
        if (n == p.zoomIdx) return;
        p.zoomIdx = n;
        int pw = (int) (p.viewW * ZOOMS[n]);
        p.panX = Math.max(0, (pw - p.viewW) / 2);
        resize(p, p.curPage);
    }

    // ----------------------------------------------------------------- keys

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            Pane p = panes[active];
            int step = Math.max(200, (int) (p.list.getHeight() * 0.6f));
            int full = Math.max(300, p.list.getHeight() - 100);
            switch (e.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (!panPane(p, -1)) switchTo(0);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (!panPane(p, 1)) switchTo(1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    p.list.smoothScrollBy(step, 150);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    p.list.smoothScrollBy(-step, 150);
                    return true;
                case KeyEvent.KEYCODE_CHANNEL_DOWN:
                case KeyEvent.KEYCODE_PAGE_DOWN:
                    p.list.smoothScrollBy(full, 250);
                    return true;
                case KeyEvent.KEYCODE_CHANNEL_UP:
                case KeyEvent.KEYCODE_PAGE_UP:
                    p.list.smoothScrollBy(-full, 250);
                    return true;
                case KeyEvent.KEYCODE_ZOOM_IN:
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                    setZoom(p.zoomIdx + 1);
                    return true;
                case KeyEvent.KEYCODE_ZOOM_OUT:
                case KeyEvent.KEYCODE_MEDIA_REWIND:
                    setZoom(p.zoomIdx - 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_MENU:
                    if (e.getRepeatCount() == 0) showMenu();
                    return true;
            }
        }
        return super.dispatchKeyEvent(e);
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

    // ----------------------------------------------------------------- menu

    void showMenu() {
        final Pane p = panes[active];
        final List<String> names = new ArrayList<>();
        final List<Runnable> acts = new ArrayList<>();

        names.add("Open PDF - browse this TV");
        acts.add(new Runnable() { public void run() { browse(null); } });
        names.add("Open PDF - TV file manager");
        acts.add(new Runnable() { public void run() { systemPicker(); } });
        names.add("Recent books");
        acts.add(new Runnable() { public void run() {
            showList("Recent books", recents(), "No recent books yet"); } });
        names.add("Favourite books");
        acts.add(new Runnable() { public void run() {
            List<String> l = new ArrayList<>(favs());
            Collections.sort(l, new Comparator<String>() {
                public int compare(String a, String b2) {
                    return nameOf(a).compareToIgnoreCase(nameOf(b2)); }
            });
            showList("Favourite books", l, "No favourites yet"); } });

        if (p.renderer != null) {
            names.add(isFav(p.src) ? "Remove from favourites" : "Add to favourites");
            acts.add(new Runnable() { public void run() {
                boolean now = toggleFav(p.src);
                updateLabel(p);
                toast(now ? "Added to favourites" : "Removed from favourites"); } });
            names.add("Zoom in");
            acts.add(new Runnable() { public void run() { setZoom(p.zoomIdx + 1); } });
            names.add("Zoom out");
            acts.add(new Runnable() { public void run() { setZoom(p.zoomIdx - 1); } });
            names.add("Zoom level...");
            acts.add(new Runnable() { public void run() { showZoomMenu(); } });
            names.add("Close this PDF");
            acts.add(new Runnable() { public void run() {
                saveState(p); closePane(p); saveSession(); } });
        }
        names.add("Swap left and right PDFs");
        acts.add(new Runnable() { public void run() { swapPanes(); } });
        names.add(focusMode ? "Show both panes" : "Focus this pane (full screen)");
        acts.add(new Runnable() { public void run() {
            focusMode = !focusMode; applyLayout(); } });
        names.add("Help");
        acts.add(new Runnable() { public void run() { showHelp(); } });

        new AlertDialog.Builder(this)
                .setTitle(active == 0 ? "LEFT pane" : "RIGHT pane")
                .setItems(names.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int which) {
                        acts.get(which).run();
                    }
                })
                .show();
    }

    void showZoomMenu() {
        String[] items = new String[ZOOMS.length];
        for (int i = 0; i < ZOOMS.length; i++) items[i] = (int) (ZOOMS[i] * 100) + "%";
        new AlertDialog.Builder(this).setTitle("Zoom level")
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int which) {
                        setZoom(which); }
                }).show();
    }

    void showHelp() {
        new AlertDialog.Builder(this).setTitle("Controls")
                .setMessage("LEFT / RIGHT: switch pane (when zoomed, moves the page sideways first)\n"
                        + "UP / DOWN: scroll\n"
                        + "CH+ / CH- (or PAGE UP/DOWN): scroll a full screen\n"
                        + "OK or MENU: open this menu\n"
                        + "Fast-forward / Rewind: zoom in / out (if your remote has them)\n"
                        + "BACK: leave full-screen pane, or exit")
                .setPositiveButton("OK", null).show();
    }

    // ------------------------------------------------------------- file pick

    File defaultDir() {
        String last = prefs.getString("lastdir", null);
        if (last != null && new File(last).isDirectory()) return new File(last);
        File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (dl.isDirectory()) return dl;
        return Environment.getExternalStorageDirectory();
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
        Comparator<File> byName = new Comparator<File>() {
            public int compare(File a, File b2) {
                return a.getName().compareToIgnoreCase(b2.getName()); }
        };
        Collections.sort(dirs, byName);
        Collections.sort(pdfs, byName);

        final List<File> entries = new ArrayList<>();
        List<String> names = new ArrayList<>();
        File root = Environment.getExternalStorageDirectory();
        File parent = dir.getParentFile();
        if (parent != null && !dir.equals(root)) {
            entries.add(parent);
            names.add("[..]  Up one folder");
        }
        for (File d : dirs) { entries.add(d); names.add("[Folder]  " + d.getName()); }
        for (File f : pdfs) { entries.add(f); names.add(f.getName()); }
        if (entries.isEmpty()) { toast("No PDFs or folders here"); return; }

        new AlertDialog.Builder(this)
                .setTitle(dir.getAbsolutePath())
                .setItems(names.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int which) {
                        File f = entries.get(which);
                        if (f.isDirectory()) browse(f);
                        else open(target, f.getAbsolutePath());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    void systemPicker() {
        pickTarget = active;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/pdf");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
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
                getContentResolver().takePersistableUriPermission(
                        u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) { }
            open(pickTarget, u.toString());
        }
    }

    void showList(String title, final List<String> srcs, String emptyMsg) {
        if (srcs.isEmpty()) { toast(emptyMsg); return; }
        final int target = active;
        String[] names = new String[srcs.size()];
        for (int i = 0; i < srcs.size(); i++) {
            String s = srcs.get(i);
            String pg = "";
            String st = prefs.getString("state:" + s, null);
            if (st != null) {
                try { pg = "   (page " + (Integer.parseInt(st.split(",")[0]) + 1) + ")"; }
                catch (Exception ignored) { }
            }
            names[i] = (isFav(s) ? "\u2605 " : "") + nameOf(s) + pg;
        }
        new AlertDialog.Builder(this).setTitle(title)
                .setItems(names, new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int which) {
                        open(target, srcs.get(which)); }
                })
                .setNegativeButton("Cancel", null).show();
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
        final Pane p = panes[idx];
        saveState(p);
        closePane(p);
        try {
            ParcelFileDescriptor fd;
            if (src.startsWith("content://"))
                fd = getContentResolver().openFileDescriptor(Uri.parse(src), "r");
            else
                fd = ParcelFileDescriptor.open(new File(src), ParcelFileDescriptor.MODE_READ_ONLY);
            final PdfRenderer r = new PdfRenderer(fd);
            p.fd = fd;
            p.renderer = r;
            p.src = src;
            p.name = nameOf(src);

            int page = 0;
            p.zoomIdx = 0;
            String st = prefs.getString("state:" + src, null);
            if (st != null) {
                try {
                    String[] a = st.split(",");
                    page = Integer.parseInt(a[0]);
                    p.zoomIdx = Integer.parseInt(a[1]);
                } catch (Exception ignored) { }
            }
            page = Math.max(0, Math.min(page, r.getPageCount() - 1));
            p.zoomIdx = Math.max(0, Math.min(p.zoomIdx, ZOOMS.length - 1));
            p.curPage = page;
            int pw = (int) (p.viewW * ZOOMS[p.zoomIdx]);
            p.panX = Math.max(0, (pw - p.viewW) / 2);

            p.list.setAdapter(new BaseAdapter() {
                public int getCount() { return r.getPageCount(); }
                public Object getItem(int i) { return null; }
                public long getItemId(int i) { return i; }
                public View getView(int pos, View v, ViewGroup parent) {
                    ImageView iv = (v instanceof ImageView) ? (ImageView) v
                            : new ImageView(MainActivity.this);
                    iv.setScaleType(ImageView.ScaleType.FIT_XY);
                    Bitmap bmp = p.cache.get(pos);
                    if (bmp == null) {
                        try {
                            PdfRenderer.Page pg = r.openPage(pos);
                            int bw = Math.min(p.pageW, MAX_BMP_WIDTH);
                            int bh = Math.max(1, bw * pg.getHeight() / pg.getWidth());
                            bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                            bmp.eraseColor(Color.WHITE);
                            pg.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                            pg.close();
                            p.cache.put(pos, bmp);
                        } catch (Exception ex) {
                            iv.setImageBitmap(null);
                            iv.setLayoutParams(new AbsListView.LayoutParams(p.pageW, p.pageW));
                            return iv;
                        }
                    }
                    iv.setImageBitmap(bmp);
                    int rowH = (int) ((long) p.pageW * bmp.getHeight() / bmp.getWidth());
                    iv.setLayoutParams(new AbsListView.LayoutParams(p.pageW, rowH));
                    return iv;
                }
            });
            resize(p, page);
            addRecent(src);
            saveSession();
        } catch (Exception ex) {
            closePane(p);
            toast("Cannot open: " + ex.getMessage());
        }
    }

    void closePane(Pane p) {
        try { p.list.setAdapter(null); } catch (Exception ignored) { }
        try { if (p.renderer != null) p.renderer.close(); } catch (Exception ignored) { }
        try { if (p.fd != null) p.fd.close(); } catch (Exception ignored) { }
        p.renderer = null;
        p.fd = null;
        p.src = null;
        p.cache.evictAll();
        updateLabel(p);
    }

    void swapPanes() {
        saveState(panes[0]);
        saveState(panes[1]);
        String a = panes[0].src;
        String b = panes[1].src;
        if (b != null) open(0, b); else closePane(panes[0]);
        if (a != null) open(1, a); else closePane(panes[1]);
        saveSession();
    }

    // ------------------------------------------------- memory / favourites

    void saveState(Pane p) {
        if (p.renderer == null || p.src == null) return;
        prefs.edit().putString("state:" + p.src, p.curPage + "," + p.zoomIdx).apply();
    }

    void saveSession() {
        SharedPreferences.Editor ed = prefs.edit();
        for (int i = 0; i < 2; i++) {
            Pane p = panes[i];
            if (p.renderer != null && p.src != null) {
                ed.putString("p" + i, p.src);
                ed.putString("state:" + p.src, p.curPage + "," + p.zoomIdx);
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
    }

    Set<String> favs() {
        return new HashSet<>(prefs.getStringSet("favs", new HashSet<String>()));
    }

    boolean isFav(String src) {
        return src != null && favs().contains(src);
    }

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
        if (!s.isEmpty()) l.addAll(Arrays.asList(s.split("\n")));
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

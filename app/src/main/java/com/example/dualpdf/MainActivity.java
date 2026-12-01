package com.example.dualpdf;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.util.LruCache;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class MainActivity extends Activity {

    class Pane {
        LinearLayout wrapper;
        ListView list;
        PdfRenderer renderer;
        ParcelFileDescriptor fd;
        LruCache<Integer, Bitmap> cache = new LruCache<>(4);
        int width;
    }

    Pane[] panes = new Pane[2];
    int active = 0;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(Color.DKGRAY);
        int half = getResources().getDisplayMetrics().widthPixels / 2;
        for (int i = 0; i < 2; i++) {
            final Pane p = new Pane();
            p.width = half - 24;
            p.wrapper = new LinearLayout(this);
            p.wrapper.setPadding(8, 8, 8, 8);
            p.list = new ListView(this);
            p.list.setFocusable(false);
            p.list.setDivider(null);
            p.list.setBackgroundColor(Color.WHITE);
            p.wrapper.addView(p.list, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            root.addView(p.wrapper, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            panes[i] = p;
        }
        setContentView(root);
        highlight();

        if (Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, 1);
        } else {
            pick(0);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) pick(0);
        else Toast.makeText(this, "Storage permission denied", Toast.LENGTH_LONG).show();
    }

    void highlight() {
        for (int i = 0; i < 2; i++)
            panes[i].wrapper.setBackgroundColor(i == active ? Color.parseColor("#2196F3") : Color.GRAY);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            switch (e.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    active = 0; highlight(); return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    active = 1; highlight(); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    panes[active].list.smoothScrollBy(500, 150); return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    panes[active].list.smoothScrollBy(-500, 150); return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    if (e.getRepeatCount() == 0) pick(active);
                    return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    void pick(final int idx) {
        List<File> pdfs = new ArrayList<>();
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File[] files = dir.listFiles();
        if (files != null) {
            Arrays.sort(files);
            for (File f : files)
                if (f.getName().toLowerCase().endsWith(".pdf")) pdfs.add(f);
        }
        if (pdfs.isEmpty()) {
            Toast.makeText(this, "No PDFs in Download folder", Toast.LENGTH_LONG).show();
            return;
        }
        final File[] arr = pdfs.toArray(new File[0]);
        String[] names = new String[arr.length];
        for (int i = 0; i < arr.length; i++) names[i] = arr[i].getName();
        new AlertDialog.Builder(this)
                .setTitle(idx == 0 ? "Choose LEFT pdf" : "Choose RIGHT pdf")
                .setItems(names, (d, which) -> {
                    open(idx, arr[which]);
                    if (idx == 0 && panes[1].renderer == null) {
                        active = 1; highlight(); pick(1);
                    }
                })
                .show();
    }

    void open(int idx, File f) {
        final Pane p = panes[idx];
        try {
            if (p.renderer != null) p.renderer.close();
            if (p.fd != null) p.fd.close();
            p.cache.evictAll();
            p.fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            p.renderer = new PdfRenderer(p.fd);
            p.list.setAdapter(new BaseAdapter() {
                public int getCount() { return p.renderer.getPageCount(); }
                public Object getItem(int i) { return null; }
                public long getItemId(int i) { return i; }
                public View getView(int pos, View v, ViewGroup parent) {
                    ImageView iv = (v instanceof ImageView) ? (ImageView) v : new ImageView(MainActivity.this);
                    Bitmap bmp = p.cache.get(pos);
                    if (bmp == null) {
                        PdfRenderer.Page page = p.renderer.openPage(pos);
                        int h = p.width * page.getHeight() / page.getWidth();
                        bmp = Bitmap.createBitmap(p.width, h, Bitmap.Config.ARGB_8888);
                        bmp.eraseColor(Color.WHITE);
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        page.close();
                        p.cache.put(pos, bmp);
                    }
                    iv.setImageBitmap(bmp);
                    iv.setLayoutParams(new AbsListView.LayoutParams(bmp.getWidth(), bmp.getHeight()));
                    return iv;
                }
            });
        } catch (Exception ex) {
            Toast.makeText(this, "Cannot open: " + ex.getMessage(), Toast.LENGTH_LONG).show();
        }
    }
}

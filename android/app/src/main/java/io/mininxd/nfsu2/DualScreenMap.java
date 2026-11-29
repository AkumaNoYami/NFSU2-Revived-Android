package io.mininxd.nfsu2;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import io.mininxd.nfsu2.net.RoamNativeBridge;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.util.Locale;

/**
 * Companion map for dual-screen Android handhelds (AYN Thor and similar).
 *
 * When a second display is present, a {@link Presentation} shows a live radar on it: the player's car, the
 * other free-roam players around (nfsu2.xyz / Prometheus), speed and nitrous, plus a trail of every road the
 * car has driven (kept between sessions, so it slowly becomes a street map).  Everything is read-only: the
 * data comes from {@link RoamNativeBridge#nativeGetMapState}, a snapshot of the game's own car and the roam
 * engine's player list.  On a single-screen phone nothing is created.
 *
 * Touch on the second screen: tap = next zoom level, long press = next view mode.
 */
public final class DualScreenMap {
    private static final String TAG = "DualScreenMap";

    private final Activity host;
    private final DisplayManager displays;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private MapPresentation presentation;
    private boolean started;

    private final DisplayManager.DisplayListener listener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { refresh(); }
        @Override public void onDisplayRemoved(int id) { refresh(); }
        @Override public void onDisplayChanged(int id) { refresh(); }
    };

    public DualScreenMap(Activity host) {
        this.host = host;
        this.displays = (DisplayManager) host.getSystemService(Context.DISPLAY_SERVICE);
    }

    /** Call from onResume. */
    public void start() {
        if (started || displays == null || !GameOptions.isDualScreenMap(host)) return;
        started = true;
        displays.registerDisplayListener(listener, ui);
        refresh();
    }

    /** Call from onPause. */
    public void stop() {
        if (!started) return;
        started = false;
        if (displays != null) displays.unregisterDisplayListener(listener);
        dismiss();
    }

    private void dismiss() {
        if (presentation != null) {
            try { presentation.dismiss(); } catch (Throwable ignored) {}
            presentation = null;
        }
    }

    private Display findSecondary() {
        Display own = host.getWindowManager().getDefaultDisplay();
        int ownId = own != null ? own.getDisplayId() : Display.DEFAULT_DISPLAY;
        Display best = null;
        for (Display d : displays.getDisplays()) {
            if (d.getDisplayId() == ownId || d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            if (d.getState() == Display.STATE_OFF) continue;
            if ((d.getFlags() & Display.FLAG_PRIVATE) != 0) continue;   // virtual / app-private displays
            // a built-in second panel (the Thor's lower screen) beats a cast / HDMI display
            if (best == null || (d.getFlags() & Display.FLAG_PRESENTATION) != 0) best = d;
        }
        return best;
    }

    private void refresh() {
        if (!started) return;
        Display target = findSecondary();
        if (target == null) { dismiss(); return; }
        if (presentation != null && presentation.getDisplay().getDisplayId() == target.getDisplayId()) return;
        dismiss();
        try {
            MapPresentation p = new MapPresentation(host, target);
            p.show();
            presentation = p;
            Log.i(TAG, "map shown on display " + target.getDisplayId() + " (" + target.getName() + ")");
        } catch (Throwable t) {
            // e.g. the display refuses presentation windows: the game itself is unaffected
            Log.w(TAG, "cannot show the map on display " + target.getDisplayId() + ": " + t);
            presentation = null;
        }
    }

    // ------------------------------------------------------------------------------------------------

    private static final class MapPresentation extends Presentation {
        private MapView view;

        MapPresentation(Context outer, Display display) { super(outer, display); }

        @Override protected void onCreate(Bundle saved) {
            super.onCreate(saved);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            view = new MapView(getContext());
            setContentView(view);
        }

        @Override protected void onStart() { super.onStart(); if (view != null) view.begin(); }
        @Override protected void onStop() { if (view != null) view.end(); super.onStop(); }
    }

    // ------------------------------------------------------------------------------------------------

    static final class MapView extends View {
        private static final int HEAD = 7;            // see nativeGetMapState
        private static final int MAX_ENTRIES = 64;
        private static final float[] RADII = {100f, 200f, 400f, 800f};   // metres from the middle to the nearest edge
        private static final int MODE_HEADING_UP = 0, MODE_NORTH_UP = 1, MODE_NORTH_UP_MIRRORED = 2;
        private static final String[] MODE_NAMES = {"Heading up", "North up", "North up (mirrored)"};
        private static final int TRAIL_MAX = 24000;     // points
        private static final float TRAIL_STEP_M = 6f;

        private final float[] state = new float[HEAD + MAX_ENTRIES * 4];
        private final float[] trail = new float[TRAIL_MAX * 2];
        private int trailN = 0;
        private int trailSaved = 0;
        private float lastTx = Float.NaN, lastTy = Float.NaN;

        private final Paint bg = new Paint(), ring = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG),
                trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG),
                stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arrow = new Path();
        private final float density;
        private final SharedPreferences prefs;
        private int zoom, mode;
        private boolean running;
        private long toastUntil;
        private String toast = "";
        private float ownX, ownY, ownHeading;
        private boolean haveOwn;

        private final GestureDetector gestures;
        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!running) return;
                poll();
                invalidate();
                postDelayed(this, 50);          // 20 fps is plenty for a map
            }
        };

        MapView(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            prefs = GameOptions.prefs(context);
            zoom = Math.max(0, Math.min(RADII.length - 1, prefs.getInt("dual_map_zoom", 1)));
            mode = Math.max(0, Math.min(MODE_NAMES.length - 1, prefs.getInt("dual_map_mode", MODE_HEADING_UP)));
            bg.setColor(Color.rgb(10, 12, 18));
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(1f * density);
            ring.setColor(Color.argb(70, 150, 170, 200));
            text.setColor(Color.WHITE);
            text.setTextSize(15f * density);
            trailPaint.setColor(Color.argb(200, 90, 200, 255));
            trailPaint.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(1.5f * density);
            stroke.setColor(Color.argb(220, 0, 0, 0));
            arrow.moveTo(0f, -1f); arrow.lineTo(0.75f, 0.9f); arrow.lineTo(0f, 0.45f); arrow.lineTo(-0.75f, 0.9f); arrow.close();
            loadTrail();
            gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) { return true; }
                @Override public boolean onSingleTapUp(MotionEvent e) {
                    zoom = (zoom + 1) % RADII.length;
                    prefs.edit().putInt("dual_map_zoom", zoom).apply();
                    say(String.format(Locale.US, "Zoom: %d m", (int) RADII[zoom]));
                    return true;
                }
                @Override public void onLongPress(MotionEvent e) {
                    mode = (mode + 1) % MODE_NAMES.length;
                    prefs.edit().putInt("dual_map_mode", mode).apply();
                    say(MODE_NAMES[mode]);
                }
            });
        }

        void begin() { if (running) return; running = true; post(tick); }
        void end() { running = false; removeCallbacks(tick); saveTrail(); }

        @Override public boolean onTouchEvent(MotionEvent e) { return gestures.onTouchEvent(e); }

        private void say(String s) { toast = s; toastUntil = System.currentTimeMillis() + 1500; }

        private void poll() {
            int n;
            try { n = RoamNativeBridge.nativeGetMapState(state); } catch (Throwable t) { n = -1; }
            if (n < 0) { haveOwn = false; return; }
            haveOwn = state[0] > 0.5f;
            if (haveOwn) {
                ownX = state[1]; ownY = state[2]; ownHeading = state[3];
                float dx = ownX - lastTx, dy = ownY - lastTy;
                if (Float.isNaN(lastTx) || dx * dx + dy * dy >= TRAIL_STEP_M * TRAIL_STEP_M) {
                    if (Float.isNaN(lastTx) || dx * dx + dy * dy < 400f * 400f) addTrail(ownX, ownY);   // not across a teleport
                    lastTx = ownX; lastTy = ownY;
                }
            }
        }

        private void addTrail(float x, float y) {
            if (trailN >= TRAIL_MAX) {                   // drop the oldest quarter
                int drop = TRAIL_MAX / 4;
                System.arraycopy(trail, drop * 2, trail, 0, (TRAIL_MAX - drop) * 2);
                trailN -= drop;
                trailSaved = 0;
            }
            trail[trailN * 2] = x; trail[trailN * 2 + 1] = y; trailN++;
        }

        // The trail is kept between sessions: <files>/dualscreen_trail.bin (count, then x/y floats)
        private File trailFile() { return new File(getContext().getFilesDir(), "dualscreen_trail.bin"); }

        private void loadTrail() {
            File f = trailFile();
            if (!f.isFile()) return;
            try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f)))) {
                int n = in.readInt();
                if (n < 0 || n > TRAIL_MAX) return;
                for (int i = 0; i < n * 2; i++) trail[i] = in.readFloat();
                trailN = n; trailSaved = n;
            } catch (Throwable t) { trailN = 0; }
        }

        private void saveTrail() {
            if (trailN == trailSaved) return;
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(trailFile())))) {
                out.writeInt(trailN);
                for (int i = 0; i < trailN * 2; i++) out.writeFloat(trail[i]);
                trailSaved = trailN;
            } catch (Throwable t) { Log.w(TAG, "trail not saved: " + t); }
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            c.drawRect(0, 0, w, h, bg);
            float cx = w / 2f, cy = h / 2f;
            float scale = Math.min(w, h) / 2f / RADII[zoom];           // pixels per metre
            float sy = mode == MODE_NORTH_UP_MIRRORED ? scale : -scale; // world y up on the screen, unless mirrored

            float rot = 0f;                                             // clockwise degrees
            if (mode == MODE_HEADING_UP && haveOwn)
                rot = -90f - (float) Math.toDegrees(Math.atan2(sy * Math.sin(ownHeading), scale * Math.cos(ownHeading)));

            // range rings (screen space)
            for (int i = 1; i <= 2; i++) {
                float r = RADII[zoom] * i / 2f * scale;
                c.drawCircle(cx, cy, r, ring);
                text.setTextSize(11f * density);
                text.setColor(Color.argb(150, 190, 205, 230));
                c.drawText((int) (RADII[zoom] * i / 2f) + " m", cx + 4f * density, cy - r + 13f * density, text);
            }

            if (haveOwn) {
                // the trail, drawn in world coordinates through the canvas matrix
                c.save();
                c.translate(cx, cy);
                c.rotate(rot);
                c.scale(scale, sy);
                c.translate(-ownX, -ownY);
                trailPaint.setStrokeWidth(5f * density / scale);
                if (trailN > 0) c.drawPoints(trail, 0, trailN * 2, trailPaint);
                c.restore();

                // the other players
                int n = Math.max(0, Math.min(MAX_ENTRIES, (int) state[6]));
                for (int i = 0; i < n; i++) {
                    int o = HEAD + i * 4;
                    float[] p = project(state[o + 1], state[o + 2], cx, cy, scale, sy, rot);
                    boolean hub = state[o] > 0.5f;
                    float ang = markerAngle(state[o + 3], sy, scale, rot);
                    drawArrow(c, p[0], p[1], 8f * density, ang, hub ? Color.rgb(190, 120, 255) : Color.rgb(80, 160, 255));
                }
                // the player's own car, always in the middle
                float ownAng = markerAngle(ownHeading, sy, scale, rot);
                drawArrow(c, cx, cy, 11f * density, ownAng, Color.rgb(255, 150, 30));
            } else {
                text.setTextSize(16f * density);
                text.setColor(Color.argb(200, 220, 230, 245));
                String s = "Waiting for a drive in free roam…";
                c.drawText(s, cx - text.measureText(s) / 2f, cy, text);
            }

            drawHud(c, w, h);
        }

        private float[] project(float wx, float wy, float cx, float cy, float scale, float sy, float rot) {
            double dx = (wx - ownX) * scale, dy = (wy - ownY) * sy;
            double a = Math.toRadians(rot), ca = Math.cos(a), sa = Math.sin(a);
            return new float[]{(float) (cx + dx * ca - dy * sa), (float) (cy + dx * sa + dy * ca)};
        }

        /** Clockwise degrees to turn an arrow pointing up so that it points where a car at this heading goes. */
        private float markerAngle(float heading, float sy, float scale, float rot) {
            double alpha = Math.toDegrees(Math.atan2(sy * Math.sin(heading), scale * Math.cos(heading)));
            return (float) (alpha + rot + 90.0);
        }

        private void drawArrow(Canvas c, float x, float y, float size, float angleDeg, int color) {
            c.save();
            c.translate(x, y);
            c.rotate(angleDeg);
            c.scale(size, size);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(color);
            c.drawPath(arrow, fill);
            c.restore();
            c.save();
            c.translate(x, y);
            c.rotate(angleDeg);
            c.scale(size, size);
            stroke.setStrokeWidth(1.5f * density / size);
            c.drawPath(arrow, stroke);
            c.restore();
        }

        private void drawHud(Canvas c, int w, int h) {
            float pad = 10f * density;
            text.setColor(Color.WHITE);
            text.setTextSize(30f * density);
            String kmh = haveOwn ? String.format(Locale.US, "%d", Math.round(state[4])) : "--";
            c.drawText(kmh, pad, pad + 30f * density, text);
            text.setTextSize(12f * density);
            text.setColor(Color.argb(180, 200, 210, 230));
            c.drawText("km/h", pad + text.measureText(kmh) + 54f * density, pad + 30f * density, text);

            // nitrous bar
            if (haveOwn) {
                float bw = 110f * density, bh = 7f * density, by = pad + 40f * density;
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(Color.argb(90, 255, 255, 255));
                c.drawRect(pad, by, pad + bw, by + bh, fill);
                fill.setColor(Color.rgb(60, 170, 255));
                c.drawRect(pad, by, pad + bw * Math.max(0f, Math.min(100f, state[5])) / 100f, by + bh, fill);
            }

            int players = Math.max(0, Math.min(MAX_ENTRIES, (int) state[6]));
            text.setTextSize(13f * density);
            text.setColor(Color.argb(210, 200, 215, 240));
            String s = "Players nearby: " + players;
            c.drawText(s, w - pad - text.measureText(s), pad + 14f * density, text);

            text.setTextSize(11f * density);
            text.setColor(Color.argb(140, 190, 200, 220));
            String hint = "tap: zoom   hold: view mode";
            c.drawText(hint, w - pad - text.measureText(hint), h - pad, text);

            if (System.currentTimeMillis() < toastUntil) {
                text.setTextSize(18f * density);
                text.setColor(Color.WHITE);
                c.drawText(toast, w / 2f - text.measureText(toast) / 2f, h - 44f * density, text);
            }
        }
    }
}

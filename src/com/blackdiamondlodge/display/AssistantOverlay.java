package com.blackdiamondlodge.display;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.Calendar;

/**
 * The full-screen voice assistant overlay (1.23, issue #18): a flat dim layer,
 * "JUNIPER" and the status above a ribbon wave across the middle of the
 * screen, and the caption card below. Replaces the old bottom pill and the
 * wake border flash.
 *
 * <p>Cheap by construction: the dim layer and texts are static views; only the
 * bounded {@link WaveView} strip is invalidated, once a vsync, while the wave
 * moves, and the loop stops when the overlay is hidden, yielded or the motion
 * is reduced. Drawing is two filled ribbons, a wide low-alpha halo stroke and a
 * bright centre stroke, into reused paths: no per-frame allocation, shaders or
 * blur. Taps don't reach the dimmed page. UI thread only.
 */
final class AssistantOverlay extends FrameLayout {
    /** Where the wave's levels come from. */
    interface Source {
        /** Smoothed 0..1 mic level (wake and listening). */
        float mic(long now);
        /** Smoothed 0..1 level of the reply as it plays. */
        float playback(long now);
        /** The reply is still audible (queued, playing or draining). */
        boolean audible();
        /** The mic meter is needed or not. */
        void micActive(boolean on);
        /** The visible mode changed (for logs). */
        void changed(AssistantOverlayState.Mode m);
        /** The overlay started or stopped covering the page (and taking its taps). */
        void blocking(boolean on);
    }

    static final int DIM = 0xc7080e16;
    private static final int CARD_BG = 0xff101923, CARD_BORDER = 0xff475460, TEXT = 0xfff8f3ee;

    /** Colours from the approved prototype: [light, fold, body, halo, accent, bright]. */
    static final int[] NIGHT = {0xffffe5c8, 0xffcba4c7, 0xffe7a3aa, 0xffefb698, 0xffffc489, 0xffffe0bb};
    static final int[] DAY = {0xfff8e9ff, 0xffb6b2ed, 0xffdeaac8, 0xffc3b6f1, 0xff7cc4ff, 0xffc9e9ff};

    final AssistantOverlayState state = new AssistantOverlayState();
    /** Test only (/debug/wave palette=night|day): forces the palette; null follows the clock. */
    static volatile String paletteOverride;
    final FrameStats stats = new FrameStats(AssistantOverlayState.Mode.values().length);
    private final Source source;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final WaveGeometry geo = new WaveGeometry();
    private final View dim;
    private final LinearLayout top, card;
    private final TextView name, status, role, words;
    private final WaveView wave;
    private int[] palette = NIGHT;
    private AssistantOverlayState.Mode shownMode;
    private boolean looping, shown;
    private long lastFrameMs = -1, lastFrameNanos = -1, shownAt;
    private float alpha = 1f;
    private long computeNs;
    /** The mode whose frames FrameMetrics totals count toward, or -1 when the wave isn't animating. */
    private volatile int recordingMode = -1;
    private String captionRaw;
    private int captionWidth;
    /** What /status shows, replaced (never mutated) on the UI thread; read from any thread. */
    private volatile Snapshot snapshot = new Snapshot(AssistantOverlayState.Mode.IDLE, false, false, false, false);

    private static final class Snapshot {
        final AssistantOverlayState.Mode mode;
        final boolean visible, yielded, reduced, animating;

        Snapshot(AssistantOverlayState.Mode mode, boolean visible, boolean yielded, boolean reduced, boolean animating) {
            this.mode = mode;
            this.visible = visible;
            this.yielded = yielded;
            this.reduced = reduced;
            this.animating = animating;
        }
    }

    AssistantOverlay(Context c, Source source) {
        super(c);
        this.source = source;
        setVisibility(GONE);
        setClickable(true);
        setFocusable(false);
        setWillNotDraw(true);
        dim = new View(c);
        dim.setBackgroundColor(DIM);
        addView(dim);

        top = new LinearLayout(c);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setGravity(Gravity.CENTER_HORIZONTAL);
        name = text(c, 20, Typeface.create("sans-serif", Typeface.BOLD));
        name.setLetterSpacing(.22f);
        name.setText("JUNIPER");
        status = text(c, 44, Typeface.create("sans-serif-medium", Typeface.NORMAL));
        status.setTextColor(TEXT);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(-2, -2);
        nlp.bottomMargin = 7;
        top.addView(name, nlp);
        top.addView(status, new LinearLayout.LayoutParams(-2, -2));
        addView(top);

        wave = new WaveView(c);
        addView(wave);

        card = new LinearLayout(c);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(24, 14, 24, 14);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD_BG);
        bg.setCornerRadius(16);
        bg.setStroke(1, CARD_BORDER);
        card.setBackground(bg);
        role = text(c, 19, Typeface.create("sans-serif", Typeface.BOLD));
        words = text(c, 34, Typeface.create("sans-serif", Typeface.NORMAL));
        words.setTextColor(TEXT);
        words.setLineSpacing(0, 1.24f);
        words.setMaxLines(3);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-2, -2);
        rlp.bottomMargin = 4;
        card.addView(role, rlp);
        card.addView(words, new LinearLayout.LayoutParams(-2, -2));
        card.setVisibility(GONE);
        addView(card);
    }

    private static TextView text(Context c, int px, Typeface tf) {
        TextView t = new TextView(c);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
        t.setTypeface(tf);
        t.setGravity(Gravity.CENTER);
        t.setIncludeFontPadding(false);
        return t;
    }

    // ---- Inputs (UI thread) -------------------------------------------------

    void wake() { state.wake(now()); update(); }

    /** Applied against a playback snapshot taken now, not the last frame's. */
    void wire(String s) { state.wire(s, source.audible(), now()); update(); }

    void transcript(boolean user, String text) { state.transcript(user, text, now()); update(); }

    void conversationEnd(String reason, String message) { state.conversationEnd(reason, message, now()); update(); }

    void lost() { state.lost(now()); update(); }

    void stop() { state.stop(now()); update(); }

    /** Playback flushed or torn down: re-check the drain rule now. */
    void playbackChanged() { state.playback(source.audible(), now()); update(); }

    void setYielded(boolean on) {
        if (state.yielded() == on) return;
        state.setYielded(on);
        update();
    }

    private static long now() {
        return SystemClock.uptimeMillis();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        return true;  // the dimmed page underneath gets no taps
    }

    @Override
    public boolean hasOverlappingRendering() {
        return false;  // the fade modulates each child: no full-screen offscreen layer
    }

    // ---- Presentation -------------------------------------------------------

    /** Applies the state: texts, visibility, and the frame loop or a timer. */
    private void update() {
        long now = now();
        state.tick(now);
        AssistantOverlayState.Mode m = state.mode();
        boolean vis = state.visible(now);
        if (vis && !shown) show(now);
        boolean changed = m != shownMode;
        if (changed) {
            shownMode = m;
            source.micActive(state.micActive());
            source.changed(m);
            if (m != AssistantOverlayState.Mode.IDLE) status.setText(state.status());
        }
        caption();
        if (!vis) {
            if (shown) hide();
        } else {
            setAlphaIfChanged(state.opacity(now));
            // Before schedule() may stop the loop: a notice entered from a moving wave draws its flat line now.
            if (OverlayFrames.drawOnUpdate(looping, changed, state.moving(now))) drawFrame(now, 0);
        }
        schedule(now);
        snap();
    }

    /** Publishes the /status snapshot (UI thread). */
    private void snap() {
        Snapshot s = snapshot;
        AssistantOverlayState.Mode m = state.mode();
        boolean vis = getVisibility() == VISIBLE;
        if (s.mode != m || s.visible != vis || s.yielded != state.yielded() || s.reduced != state.reduced() || s.animating != looping) {
            snapshot = new Snapshot(m, vis, state.yielded(), state.reduced(), looping);
        }
    }

    /** The overlay is up and taking taps (UI thread). */
    boolean blocking() {
        return shown;
    }

    private void show(long now) {
        shown = true;
        shownAt = now;
        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        String force = paletteOverride;
        palette = force != null ? ("night".equals(force) ? NIGHT : DAY) : hour >= 18 || hour < 6 ? NIGHT : DAY;
        name.setTextColor(palette[4]);
        role.setTextColor(palette[5]);
        wave.palette(palette);
        state.setReduced(reducedMotion());
        geo.reset();
        lastFrameMs = -1;
        alpha = -1;
        setVisibility(VISIBLE);
        bringToFront();
        source.blocking(true);
    }

    private void hide() {
        shown = false;
        stopLoop();
        setVisibility(GONE);
        source.blocking(false);
    }

    private void caption() {
        String t = state.text();
        if (t == null) {
            captionRaw = null;
            card.setVisibility(GONE);
            return;
        }
        String r = state.role();
        role.setVisibility(r == null ? GONE : VISIBLE);
        if (r != null) role.setText(r);
        if (!t.equals(captionRaw) || captionWidth != maxCaptionWidth()) {
            captionRaw = t;
            captionWidth = maxCaptionWidth();
            words.setText(tail(t, words.getPaint(), captionWidth - card.getPaddingLeft() - card.getPaddingRight(), 3));
        }
        card.setVisibility(VISIBLE);
    }

    /** The last {@code lines} lines of {@code s} at {@code width}, with a leading ellipsis if cut. */
    static CharSequence tail(String s, TextPaint p, int width, int lines) {
        if (width <= 0) return s;
        StaticLayout l = new StaticLayout(s, p, width, Layout.Alignment.ALIGN_CENTER, 1.24f, 0, false);
        if (l.getLineCount() <= lines) return s;
        // Drop whole lines from the front until the rest fits with the ellipsis.
        for (int first = l.getLineCount() - lines; first < l.getLineCount(); first++) {
            String rest = "\u2026" + s.substring(l.getLineStart(first)).trim();
            if (new StaticLayout(rest, p, width, Layout.Alignment.ALIGN_CENTER, 1.24f, 0, false).getLineCount() <= lines) {
                return rest;
            }
        }
        return "\u2026" + s.substring(l.getLineStart(l.getLineCount() - 1)).trim();
    }

    private void setAlphaIfChanged(float a) {
        if (a != alpha) {
            alpha = a;
            setAlpha(a);
        }
    }

    private boolean reducedMotion() {
        try {
            return Settings.Global.getFloat(getContext().getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f;
        } catch (Exception e) {
            return false;
        }
    }

    private void schedule(long now) {
        h.removeCallbacks(ticker);
        if (state.moving(now)) {
            if (!looping) {
                looping = true;
                lastFrameNanos = -1;
                Choreographer.getInstance().postFrameCallback(frames);
            }
            return;
        }
        stopLoop();
        long d = state.nextChangeMs(now);
        // A still speaking wave (reduced motion, or yielded) still has to notice the drain.
        if (state.mode() == AssistantOverlayState.Mode.SPEAKING) d = d < 0 ? 100 : Math.min(d, 100);
        if (d >= 0) h.postDelayed(ticker, Math.max(16, d));
    }

    private void stopLoop() {
        if (looping) {
            looping = false;
            Choreographer.getInstance().removeFrameCallback(frames);
        }
        lastFrameNanos = -1;
        recordingMode = -1;
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            state.playback(source.audible(), now());
            update();
        }
    };

    private final Choreographer.FrameCallback frames = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!looping) return;
            long t0 = System.nanoTime();
            long now = frameTimeNanos / 1_000_000L;
            AssistantOverlayState.Mode before = state.mode();
            state.playback(source.audible(), now);
            state.tick(now);
            AssistantOverlayState.Mode m = state.mode();
            if (lastFrameNanos > 0) stats.record(m.ordinal(), FrameStats.INTERVAL, frameTimeNanos - lastFrameNanos);
            lastFrameNanos = frameTimeNanos;
            recordingMode = m.ordinal();
            if (m != before || !state.moving(now)) {
                // A change of mode updates the texts, draws, and restarts or stops the loop.
                looping = false;
                update();
                return;
            }
            Choreographer.getInstance().postFrameCallback(this);
            setAlphaIfChanged(state.opacity(now));
            drawFrame(now, t0);
        }
    };

    /** Computes the wave for {@code now} and invalidates the strip; t0 = start of this frame's work. */
    private void drawFrame(long now, long t0) {
        if (wave.getWidth() == 0) return;
        if (t0 == 0) t0 = System.nanoTime();
        compute(now);
        computeNs = System.nanoTime() - t0;
        wave.invalidate();
    }

    /** The wave's shape for {@code now} into {@link #geo}. */
    private void compute(long now) {
        AssistantOverlayState.Mode m = state.mode();
        float level = m == AssistantOverlayState.Mode.SPEAKING ? source.playback(now)
                : state.micActive() ? source.mic(now) : 0f;
        float dt = lastFrameMs < 0 ? 16f : now - lastFrameMs;
        lastFrameMs = now;
        if (geo.width() != wave.getWidth() || geo.height() != wave.getHeight()) geo.layout(wave.getWidth(), wave.getHeight());
        geo.frame(m, state.elapsed(now), (now - shownAt) / 1000f, level, state.reduced(), dt);
    }

    /** A window frame's FrameMetrics TOTAL_DURATION (frames thread): counted while the wave animates. */
    void frameMetrics(long totalNs) {
        int m = recordingMode;
        if (m >= 0) stats.record(m, FrameStats.TOTAL, totalNs);
    }

    /** Mode, yield and per-mode frame pacing for /status: any thread (the snapshot and the synchronized stats only). */
    JSONObject json() throws Exception {
        JSONObject per = new JSONObject();
        for (AssistantOverlayState.Mode m : AssistantOverlayState.Mode.values()) {
            int i = m.ordinal();
            if (stats.count(i, FrameStats.INTERVAL) == 0 && stats.count(i, FrameStats.WORK) == 0) continue;
            per.put(m.name().toLowerCase(java.util.Locale.US), new JSONObject()
                    .put("seconds", r1(stats.seconds(i)))
                    .put("frames", stats.count(i, FrameStats.INTERVAL))
                    .put("fps", r1(stats.fps(i)))
                    .put("interval_p50_ms", r1(stats.percentileMs(i, FrameStats.INTERVAL, 50)))
                    .put("interval_p95_ms", r1(stats.percentileMs(i, FrameStats.INTERVAL, 95)))
                    .put("interval_p99_ms", r1(stats.percentileMs(i, FrameStats.INTERVAL, 99)))
                    .put("interval_max_ms", r1(stats.maxMs(i, FrameStats.INTERVAL)))
                    .put("janks_over_25ms", stats.janks(i))
                    .put("hitches_30_70ms", stats.hitches(i))
                    .put("frame_total_p95_ms", r1(stats.percentileMs(i, FrameStats.TOTAL, 95)))
                    .put("frame_total_p99_ms", r1(stats.percentileMs(i, FrameStats.TOTAL, 99)))
                    .put("work_mean_ms", r2(stats.meanMs(i, FrameStats.WORK)))
                    .put("work_p95_ms", r2(stats.percentileMs(i, FrameStats.WORK, 95)))
                    .put("work_p99_ms", r2(stats.percentileMs(i, FrameStats.WORK, 99)))
                    .put("work_max_ms", r2(stats.maxMs(i, FrameStats.WORK))));
        }
        Snapshot s = snapshot;
        return new JSONObject().put("mode", s.mode.name().toLowerCase(java.util.Locale.US))
                .put("visible", s.visible).put("yielded", s.yielded)
                .put("reduced_motion", s.reduced).put("animating", s.animating)
                .put("frames", per);
    }

    private static double r1(double v) { return Math.round(v * 10) / 10.0; }

    private static double r2(double v) { return Math.round(v * 100) / 100.0; }

    private int maxCaptionWidth() {
        int w = getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels;
        return Math.min(w * 74 / 100, 1150);
    }

    // ---- Layout: fractions of the screen from the approved design ----------

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec), ht = MeasureSpec.getSize(hSpec);
        setMeasuredDimension(w, ht);
        dim.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ht, MeasureSpec.EXACTLY));
        top.measure(MeasureSpec.makeMeasureSpec(w - 36, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(ht, MeasureSpec.AT_MOST));
        wave.measure(MeasureSpec.makeMeasureSpec(w * 74 / 100, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ht * 19 / 100, MeasureSpec.EXACTLY));
        card.measure(MeasureSpec.makeMeasureSpec(maxCaptionWidth(), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(ht, MeasureSpec.AT_MOST));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = r - l, ht = b - t;
        dim.layout(0, 0, w, ht);
        int tx = (w - top.getMeasuredWidth()) / 2, ty = ht * 33 / 100;
        top.layout(tx, ty, tx + top.getMeasuredWidth(), ty + top.getMeasuredHeight());
        int wx = w * 13 / 100, wy = ht * 405 / 1000;
        wave.layout(wx, wy, wx + wave.getMeasuredWidth(), wy + wave.getMeasuredHeight());
        int cx = (w - card.getMeasuredWidth()) / 2, cy = ht * 625 / 1000;
        card.layout(cx, cy, cx + card.getMeasuredWidth(), cy + card.getMeasuredHeight());
    }

    @Override
    protected void onDetachedFromWindow() {
        stopLoop();
        h.removeCallbacks(ticker);
        snap();
        super.onDetachedFromWindow();
    }

    /** The wave strip: the only view redrawn per frame. */
    private final class WaveView extends View {
        private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG), fold = new Paint(Paint.ANTI_ALIAS_FLAG),
                body = new Paint(Paint.ANTI_ALIAS_FLAG), light = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path line = new Path(), band = new Path();

        WaveView(Context c) {
            super(c);
            halo.setStyle(Paint.Style.STROKE);
            halo.setStrokeWidth(12);
            halo.setStrokeCap(Paint.Cap.ROUND);
            halo.setStrokeJoin(Paint.Join.ROUND);
            light.setStyle(Paint.Style.STROKE);
            light.setStrokeWidth(3);
            light.setStrokeCap(Paint.Cap.ROUND);
            light.setStrokeJoin(Paint.Join.ROUND);
            fold.setStyle(Paint.Style.FILL);
            body.setStyle(Paint.Style.FILL);
        }

        void palette(int[] p) {
            light.setColor(p[0]);
            fold.setColor(p[1]);
            fold.setAlpha(Math.round(.34f * 255));
            body.setColor(p[2]);
            body.setAlpha(Math.round(.53f * 255));
            halo.setColor(p[3]);
            halo.setAlpha(Math.round(.08f * 255));
        }

        @Override
        public boolean hasOverlappingRendering() {
            return false;
        }

        @Override
        protected void onDraw(Canvas c) {
            long t0 = System.nanoTime();
            // First draw after a layout (a still state draws no frame loop): shape it now.
            if (geo.width() != getWidth() || geo.height() != getHeight()) compute(SystemClock.uptimeMillis());
            float[] xs = geo.xs;
            int n = WaveGeometry.STEPS;
            line.rewind();
            line.moveTo(xs[0], geo.primary[0]);
            for (int i = 1; i <= n; i++) line.lineTo(xs[i], geo.primary[i]);
            if (geo.ribbons) {
                c.drawPath(line, halo);
                band(geo.secondary, geo.secondaryWidth);
                c.drawPath(band, fold);
                band(geo.primary, geo.primaryWidth);
                c.drawPath(band, body);
            }
            light.setAlpha(Math.round(geo.lineAlpha * 255));
            c.drawPath(line, light);
            stats.record(state.mode().ordinal(), FrameStats.WORK, computeNs + System.nanoTime() - t0);
            computeNs = 0;
        }

        private void band(float[] ys, float[] half) {
            float[] xs = geo.xs;
            int n = WaveGeometry.STEPS;
            band.rewind();
            band.moveTo(xs[0], ys[0] + half[0]);
            for (int i = 1; i <= n; i++) band.lineTo(xs[i], ys[i] + half[i]);
            for (int i = n; i >= 0; i--) band.lineTo(xs[i], ys[i] - half[i]);
            band.close();
        }
    }
}

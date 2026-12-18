package com.blackdiamondlodge.display;

/**
 * The ribbon wave's shape (1.23): the approved prototype's maths (issue #18),
 * written into preallocated arrays each frame. Pure Java so it runs in the JVM
 * tests; no allocation after construction.
 *
 * <p>Per point: a centre line ({@link #primary}) with a tapered ribbon of
 * half-width {@link #primaryWidth}, and a second, offset ribbon
 * ({@link #secondary}, {@link #secondaryWidth}). Y values are in the strip's
 * pixels, x in {@link #xs}. Amplitude and centre ease across mode changes and
 * the phase is integrated, so a change of state never jumps the shape.
 */
final class WaveGeometry {
    static final int STEPS = 96;
    /** Time constant of the ease between modes (ms). */
    static final float EASE_MS = 120;

    final float[] xs = new float[STEPS + 1];
    final float[] primary = new float[STEPS + 1], secondary = new float[STEPS + 1];
    final float[] primaryWidth = new float[STEPS + 1], secondaryWidth = new float[STEPS + 1];
    private final float[] envelope = new float[STEPS + 1];
    private int width, height;

    /** Per-frame parameters (read by the view). */
    float amp, center = .32f;
    /** Draw the ribbons and halo (false: the centre line only). */
    boolean ribbons;
    /** Centre line alpha. */
    float lineAlpha = .94f;
    private float phase, fromAmp, fromCenter;
    private AssistantOverlayState.Mode last;

    WaveGeometry() {
        for (int i = 0; i <= STEPS; i++) envelope[i] = (float) Math.pow(Math.sin(Math.PI * i / STEPS), 1.65);
    }

    void layout(int w, int h) {
        width = w;
        height = h;
        for (int i = 0; i <= STEPS; i++) xs[i] = 6 + (float) i / STEPS * (w - 12);
    }

    int width() { return width; }

    int height() { return height; }

    /**
     * Sets the parameters for a frame and fills the arrays.
     *
     * @param ms     time in the current mode
     * @param tSec   time since the overlay appeared (breathing, thinking drift)
     * @param level  smoothed 0..1 level for listening/speaking
     * @param dtMs   time since the previous frame (phase integration)
     */
    void frame(AssistantOverlayState.Mode mode, long ms, float tSec, float level, boolean reduced, float dtMs) {
        float targetAmp, targetCenter = .32f, speed = 0;
        boolean still = false;
        ribbons = true;
        lineAlpha = .94f;
        switch (mode) {
            case WAKE: {
                float swell = (float) Math.sin(Math.PI * Math.min(ms / (float) AssistantOverlayState.WAKE_MS, 1f));
                targetAmp = reduced ? .26f : .08f + .5f * swell * swell;
                if (last != mode) phase = 1.2f;
                break;
            }
            case LISTENING:
                targetAmp = reduced ? .24f : .055f + level * .68f;
                speed = 3f;
                break;
            case SPEAKING:
                targetAmp = reduced ? .54f : .055f + level * .88f;
                targetCenter = .42f;
                speed = -4.2f;
                break;
            case THINKING:
                targetAmp = .13f;
                targetCenter = reduced ? .38f : .38f + .12f * (float) Math.sin(tSec * 1.6);
                speed = 1.45f;
                break;
            case END: {
                float fade = Math.max(0f, (ms - AssistantOverlayState.END_HOLD_MS) / (float) AssistantOverlayState.FADE_MS);
                targetAmp = .075f * (1 - Math.min(fade, 1f));
                ribbons = false;
                break;
            }
            default: // OFFLINE, ERROR, IDLE: a still line
                targetAmp = 0;
                ribbons = false;
                still = true;
                lineAlpha = mode == AssistantOverlayState.Mode.IDLE ? .94f : .6f;
        }
        if (still) {
            // Drawn once on entry with no frame loop after it, so no ease: flat at once,
            // never a frozen moment of the moving ribbon.
            amp = targetAmp;
            center = targetCenter;
        } else if (reduced) {
            phase = mode == AssistantOverlayState.Mode.WAKE ? 1.2f
                    : mode == AssistantOverlayState.Mode.THINKING ? 1.5f : 0f;
            amp = targetAmp;
            center = targetCenter;
        } else {
            if (last != mode) {
                fromAmp = last == null ? targetAmp : amp;
                fromCenter = last == null ? targetCenter : center;
            }
            float k = (float) Math.exp(-ms / EASE_MS);
            amp = targetAmp + (fromAmp - targetAmp) * k;
            center = targetCenter + (fromCenter - targetCenter) * k;
            phase += speed * Math.min(dtMs, 50f) / 1000f;
            if (phase > 1000 || phase < -1000) phase %= (float) (2 * Math.PI);
        }
        last = mode;
        float breathing = reduced ? .94f : .94f + .06f * (float) Math.sin(tSec * Math.PI / 2.2);
        shape(amp, phase, center, breathing);
    }

    /** Forget the previous mode (the overlay was hidden): the next frame starts fresh. */
    void reset() {
        last = null;
    }

    private void shape(float a, float ph, float c, float breathing) {
        float mid = height / 2f;
        float rise = height * .46f * a * breathing;
        for (int i = 0; i <= STEPS; i++) {
            float u = (float) i / STEPS, taper = envelope[i];
            float bias = .76f + .24f * (float) Math.exp(-((u - c) * (u - c)) * 14);
            double roll = u * Math.PI * 6 + ph;
            double slow = Math.sin(u * Math.PI * 3 - ph * .42);
            float k = rise * taper * bias;
            primary[i] = mid + k * (float) (.87 * Math.sin(roll) + .13 * slow);
            secondary[i] = mid + k * (float) (.62 * Math.sin(roll + 1.18) + .16 * slow);
            primaryWidth[i] = taper * (1 + a * (8 + 4 * (float) Math.sin(roll + .9)));
            secondaryWidth[i] = taper * (1 + a * (9 + 5 * (float) Math.sin(roll - .3)));
        }
    }
}

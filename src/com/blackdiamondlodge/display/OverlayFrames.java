package com.blackdiamondlodge.display;

/**
 * When the overlay draws after an input (1.23, #18). Pure so the JVM tests
 * cover it. A running frame loop draws a moving wave on the next vsync, so an
 * input normally leaves drawing to it. But an input that changes the mode, or
 * stops the wave moving (offline/error, a still notice), also stops the loop
 * before its next frame: that input has to draw at once, or the last moving
 * frame stays on screen under the notice.
 */
final class OverlayFrames {
    private OverlayFrames() {}

    /**
     * @param looping     the frame loop is running (it may be about to stop)
     * @param modeChanged this input changed the mode
     * @param moving      the wave still moves after this input
     */
    static boolean drawOnUpdate(boolean looping, boolean modeChanged, boolean moving) {
        return !looping || modeChanged || !moving;
    }
}

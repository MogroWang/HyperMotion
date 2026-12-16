package com.mws.hypermotion.core;

/** SF protocol 2. Only width, height, vectorXY and bounds.left/top survive AOSP's factory.
 * Binary fractions keep both 11-bit fields exact. Do not encode anything in maxAmount. */
public final class GeniePacket {
    private GeniePacket() {}
    public static float row(float width, float center) {
        if (!Float.isFinite(width) || !Float.isFinite(center)) return Float.NaN;
        float w = Math.max(.02f, Math.min(1f, width));
        float room = (1f - w) * .5f;
        int wi = Math.round(w * 2047f);
        int ci = Math.round(Math.max(-room, Math.min(room, center)) * 2048f) + 1024;
        return 2f + (wi * 2048 + ci) / 4194304f;
    }
    // Reserve a negative horizontal band well outside normal child bounds. Pixel origin
    // stays in the low bits, 1/64 scale and integer radius in the high bits.
    public static float left(float origin, float scale) {
        return origin - 16384f * (512 + Math.round(Math.max(.02f, Math.min(4f, scale)) * 64f));
    }
    public static float top(float origin, float radius) {
        return origin + 16384f * Math.round(Math.max(0, Math.min(512, radius)));
    }
}

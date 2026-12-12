package beat_link_trigger.waveform;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Paint;
import java.awt.RenderingHints;
import java.awt.TexturePaint;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared helpers for the sharper waveform renderers. The beat-link components keep some of the state we need
 * to draw in private fields with no getter, so we read those through reflection. If that ever fails (for
 * example because a future beat-link release renames a field), the components fall back to the library's own
 * painting, so the worst case is the old look rather than a broken display.
 */
final class WaveformPaint {

    private WaveformPaint() {
    }

    private static final ConcurrentHashMap<String, Field> FIELDS = new ConcurrentHashMap<>();

    /**
     * Find a private field declared by the given class, caching the lookup.
     */
    private static Field field(Class<?> owner, String name) {
        return FIELDS.computeIfAbsent(owner.getName() + "#" + name, key -> {
            try {
                final Field f = owner.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Exception e) {
                throw new IllegalStateException("Unable to access " + key, e);
            }
        });
    }

    /**
     * Read the current value held in a private {@link AtomicReference} field.
     */
    @SuppressWarnings("unchecked")
    static <T> T ref(Object target, Class<?> owner, String name) {
        try {
            return ((AtomicReference<T>) field(owner, name).get(target)).get();
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Read the current value held in a private {@link AtomicInteger} field.
     */
    static int intRef(Object target, Class<?> owner, String name) {
        try {
            return ((AtomicInteger) field(owner, name).get(target)).get();
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Turn on the rendering hints that give smooth edges and exact sub-pixel placement.
     */
    static void quality(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
    }

    /**
     * How many device pixels make up one logical pixel horizontally. This is 2 on a typical Retina or 200%
     * scaled Windows display, and 1 on a standard display.
     */
    static double deviceScale(Graphics2D g) {
        final double scale = Math.abs(g.getTransform().getScaleX());
        return (scale < 1.0) ? 1.0 : Math.min(scale, 4.0);
    }

    /**
     * Return a copy of the color with a new alpha value.
     */
    static Color alpha(Color color, int alpha) {
        return new Color(color.getRed(), color.getGreen(), color.getBlue(), alpha);
    }

    /**
     * Pick black or white, whichever reads better on top of the supplied color.
     */
    static Color contrastingText(Color background) {
        final double luminance = (0.299 * background.getRed() + 0.587 * background.getGreen() +
                0.114 * background.getBlue()) / 255.0;
        return (luminance > 0.55) ? Color.BLACK : Color.WHITE;
    }

    /**
     * Find the loudest sample in a span of the waveform, with linear interpolation when the span is
     * narrower than one sample (which happens on high-density displays when zoomed all the way in).
     *
     * @param values the per-sample heights
     * @param start  the fractional sample at the left edge of the column
     * @param end    the fractional sample at the right edge of the column
     * @return the height of the loudest sample in the span
     */
    static float peak(float[] values, double start, double end) {
        final int count = values.length;
        if (count == 0 || end <= 0 || start >= count) {
            return 0;
        }
        if (end - start <= 1.0) {
            final double center = Math.max(0, Math.min(count - 1, (start + end) / 2.0 - 0.5));
            final int i = (int) Math.floor(center);
            final double frac = center - i;
            final float a = values[i];
            final float b = values[Math.min(count - 1, i + 1)];
            return (float) (a + (b - a) * frac);
        }
        final int from = Math.max(0, (int) Math.floor(start));
        final int to = Math.min(count, (int) Math.ceil(end));
        float max = 0;
        for (int i = from; i < to; i++) {
            if (values[i] > max) {
                max = values[i];
            }
        }
        return max;
    }

    /**
     * Find the index of the loudest sample in a span, used to choose a representative color.
     */
    static int peakIndex(float[] values, double start, double end) {
        final int count = values.length;
        if (count == 0) {
            return -1;
        }
        final int from = Math.max(0, Math.min(count - 1, (int) Math.floor(start)));
        final int to = Math.max(from + 1, Math.min(count, (int) Math.ceil(end)));
        int best = from;
        for (int i = from + 1; i < to; i++) {
            if (values[i] > values[best]) {
                best = i;
            }
        }
        return best;
    }

    /**
     * Soften a row of column heights with a small blur, so the outline reads as a smooth contour (like the
     * CDJ-3000 display) instead of a jagged comb. Peaks are kept mostly intact by blending with the original.
     */
    static void smooth(float[] h, int n) {
        if (n < 3) {
            return;
        }
        float prev = h[0];
        for (int i = 1; i < n - 1; i++) {
            final float current = h[i];
            final float blurred = prev * 0.25f + current * 0.5f + h[i + 1] * 0.25f;
            h[i] = Math.max(blurred, current * 0.85f);
            prev = current;
        }
    }

    /**
     * Build a texture that paints each device column of a filled shape in its own color, so one anti-aliased
     * outline can still carry the per-column colors of an RGB waveform.
     */
    static Paint columnPaint(Color[] colors, int n, double left, double step) {
        final BufferedImage strip = new BufferedImage(Math.max(1, n), 1, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < n; i++) {
            strip.setRGB(i, 0, colors[i] == null ? 0 : colors[i].getRGB());
        }
        return new TexturePaint(strip, new Rectangle2D.Double(left, 0, Math.max(1, n) * step, 1));
    }

    /**
     * Fill the outline described by a row of column heights as one smooth, anti-aliased shape.
     *
     * @param h        the height of each device column, in user-space units
     * @param n        how many columns are in use
     * @param left     the x coordinate of the first column
     * @param step     the width of a column
     * @param base     the y coordinate the shape grows from
     * @param mirrored if true the shape extends both up and down from {@code base}, otherwise only up
     */
    static void fillEnvelope(Graphics2D g, Paint paint, float[] h, int n, double left, double step, double base,
                             boolean mirrored) {
        if (n == 0) {
            return;
        }
        final Path2D.Double path = new Path2D.Double(Path2D.WIND_NON_ZERO, n * 2 + 4);
        path.moveTo(left, base);
        for (int i = 0; i < n; i++) {
            path.lineTo(left + (i + 0.5) * step, base - h[i]);
        }
        path.lineTo(left + n * step, base);
        if (mirrored) {
            for (int i = n - 1; i >= 0; i--) {
                path.lineTo(left + (i + 0.5) * step, base + h[i]);
            }
        }
        path.closePath();
        g.setPaint(paint);
        g.fill(path);
    }

    /**
     * Recolor one slice of an RGB waveform into a cool palette with no reds: lows blue, mids teal, highs white.
     * This keeps the red playhead needle readable over any part of the track.
     *
     * @param bass energy in the low band, 0 to 1
     * @param mid energy in the mid band, 0 to 1
     * @param high energy in the high band, 0 to 1
     * @return the color to draw that slice
     */
    static Color coolColor(float bass, float mid, float high) {
        final float hh = high * high;
        // Blue lows, green mids, white highs: clearly unlike the all-blue style, and still no red.
        float r = 10 * bass + 40 * mid + 255 * hh;
        float g = 70 * bass + 230 * mid + 255 * hh;
        float b = 255 * bass + 80 * mid + 255 * hh;
        final float max = Math.max(r, Math.max(g, b));
        final float fit = (max > 255) ? 255 / max : 1;
        final float lift = 0.55f + 0.45f * Math.max(bass, Math.max(mid, high));
        return new Color(Math.min(255, (int) (r * fit * lift + 10)), Math.min(255, (int) (g * fit * lift + 20)),
                Math.min(255, (int) (b * fit * lift + 30)));
    }

    /**
     * Recolor an RGB waveform preview color (red lows, green mids, blue highs) into the cool palette.
     */
    static Color coolColor(Color rgb) {
        return coolColor(rgb.getRed() / 255f, rgb.getGreen() / 255f, rgb.getBlue() / 255f);
    }
}

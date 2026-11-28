package beat_link_trigger.waveform;

import org.deepsymmetry.beatlink.CdjStatus;
import org.deepsymmetry.beatlink.Util;
import org.deepsymmetry.beatlink.VirtualCdj;
import org.deepsymmetry.beatlink.data.BeatGrid;
import org.deepsymmetry.beatlink.data.CueList;
import org.deepsymmetry.beatlink.data.OverlayPainter;
import org.deepsymmetry.beatlink.data.PlaybackState;
import org.deepsymmetry.beatlink.data.TrackMetadata;
import org.deepsymmetry.beatlink.data.WaveformDetail;
import org.deepsymmetry.beatlink.data.WaveformDetailComponent;
import org.deepsymmetry.beatlink.data.WaveformFinder.ThreeBandLayer;
import org.deepsymmetry.beatlink.data.WaveformFinder.WaveformStyle;
import org.deepsymmetry.cratedigger.pdb.RekordboxAnlz;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.awt.font.LineMetrics;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A drop-in replacement for the beat-link {@link WaveformDetailComponent} that draws a clearer waveform:
 *
 * <ul>
 *   <li>Renders at the display's full pixel density, so Retina and 150%/200% scaled screens get crisp detail
 *       instead of a blocky doubled image.</li>
 *   <li>Uses anti-aliased, sub-pixel edges and peak sampling when zoomed out, so transients stay visible
 *       instead of being skipped.</li>
 *   <li>Scales three-band waveforms with the component height, so they fill a maximised window.</li>
 *   <li>Adds faint beat and bar grid lines behind the waveform, larger cue markers with a guide line through
 *       the waveform, translucent loop regions, and an outlined playhead that stays visible on bright audio.</li>
 * </ul>
 *
 * All positioning methods ({@link #millisecondsToX(long)}, {@link #getXForBeat(int)} and so on) are inherited
 * unchanged, so existing overlay painters line up exactly as before.
 */
public class SharpWaveformDetailComponent extends WaveformDetailComponent {

    private static final Logger logger = LoggerFactory.getLogger(SharpWaveformDetailComponent.class);

    // Geometry matching the beat-link component, so overlays drawn by the show cue editor still line up.
    private static final int VERTICAL_MARGIN = 15;
    private static final int BEAT_MARKER_HEIGHT = 4;
    private static final int DOWNBEAT_MARKER_HEIGHT = 6;
    private static final int MAX_BEAT_SCALE = 9;
    private static final int PLAYBACK_MARKER_WIDTH = 2;

    private static final Color LOOP_BACKGROUND = new Color(204, 121, 29, 120);
    private static final Color INACTIVE_LOOP_BACKGROUND = new Color(110, 110, 110, 110);
    private static final Color LOOP_EDGE = new Color(255, 160, 50, 230);
    private static final Color PHRASE_TRANSPARENCY = new Color(255, 255, 255, 220);
    private static final Color PLAYHEAD_HALO = new Color(0, 0, 0, 170);
    private static final Color PLAYBACK_MARKER_PLAYING = new Color(255, 0, 0, 245);
    private static final Color PLAYBACK_MARKER_STOPPED = new Color(255, 255, 255, 245);

    private static final BasicStroke FILL_STROKE = new BasicStroke(3, BasicStroke.CAP_BUTT, BasicStroke.JOIN_BEVEL,
            0, new float[]{3, 3}, 0);

    /**
     * Set when reflection on the parent class fails, so we stop trying and use the library painting.
     */
    private final AtomicBoolean fallback = new AtomicBoolean(false);

    /**
     * Decoded samples for the waveform we last drew, rebuilt whenever the waveform object changes.
     */
    private transient volatile Samples samples;

    public SharpWaveformDetailComponent(int player) {
        super(player);
    }

    public SharpWaveformDetailComponent(WaveformDetail waveform, TrackMetadata metadata, BeatGrid beatGrid) {
        super(waveform, metadata, beatGrid);
    }

    public SharpWaveformDetailComponent(WaveformDetail waveform, CueList cueList, BeatGrid beatGrid) {
        super(waveform, cueList, beatGrid);
    }

    /**
     * The waveform data decoded once into plain arrays, so each repaint only samples them.
     */
    private static final class Samples {
        final WaveformDetail source;
        final WaveformStyle style;
        final float[] height;  // RGB and blue: 0-31. Three band: low layer.
        final Color[] color;   // RGB and blue only, sharing instances so painting allocates nothing.
        final float[] mid;     // Three band only.
        final float[] high;    // Three band only.

        Samples(WaveformDetail detail) {
            source = detail;
            style = detail.style;
            final ByteBuffer bytes = detail.getData();
            final int frames = detail.getFrameCount();
            height = new float[frames];
            if (style == WaveformStyle.THREE_BAND) {
                color = null;
                mid = new float[frames];
                high = new float[frames];
                for (int i = 0; i < frames; i++) {
                    final int base = i * 3;
                    mid[i] = Util.unsign(bytes.get(base)) * 0.3f;
                    high[i] = Util.unsign(bytes.get(base + 1)) * 0.06f;
                    height[i] = Util.unsign(bytes.get(base + 2)) * 0.4f;
                }
            } else if (style == WaveformStyle.RGB) {
                color = new Color[frames];
                mid = null;
                high = null;
                final Color[] palette = new Color[512];
                for (int i = 0; i < frames; i++) {
                    final int bits = Util.unsign(bytes.get(i * 2)) * 256 + Util.unsign(bytes.get(i * 2 + 1));
                    height[i] = (bits >> 2) & 0x1f;
                    final int red = (bits >> 13) & 7;
                    final int green = (bits >> 10) & 7;
                    final int blue = (bits >> 7) & 7;
                    final int key = (bits >> 7) & 0x1ff;
                    if (palette[key] == null) {
                        // Channel order matches the beat-link renderer, so colors look the way users expect.
                        palette[key] = new Color(red * 255 / 7, blue * 255 / 7, green * 255 / 7);
                    }
                    color[i] = palette[key];
                }
            } else {
                color = new Color[frames];
                mid = null;
                high = null;
                for (int i = 0; i < frames; i++) {
                    final int b = bytes.get(i);
                    height[i] = b & 0x1f;
                    color[i] = WaveformDetail.COLOR_MAP[(b & 0xe0) >> 5];
                }
            }
        }
    }

    private Samples samplesFor(WaveformDetail detail) {
        Samples current = samples;
        if (current == null || current.source != detail) {
            current = new Samples(detail);
            samples = current;
        }
        return current;
    }

    /**
     * Map a (possibly fractional) x coordinate to a fractional waveform segment. This is the exact inverse of
     * the parent's {@link #millisecondsToX(long)}, which positions the playhead, beat markers, cues and overlay
     * painters. (The parent's own waveform drawing is two pixels off from those, and jumps in steps of
     * {@code scale} segments while scrolling; this keeps everything aligned and scrolling smoothly.)
     */
    private double segmentForX(double x, int scale, boolean autoScroll, long playHalfFrame) {
        if (autoScroll) {
            return (x - ((getWidth() / 2) + 2)) * scale + playHalfFrame;
        }
        return x * scale;
    }

    @Override
    protected void paintComponent(Graphics g) {
        if (fallback.get()) {
            super.paintComponent(g);
            return;
        }
        final CueList cueList;
        final BeatGrid beatGrid;
        final RekordboxAnlz.SongStructureTag songStructure;
        try {
            cueList = WaveformPaint.ref(this, WaveformDetailComponent.class, "cueList");
            beatGrid = WaveformPaint.ref(this, WaveformDetailComponent.class, "beatGrid");
            songStructure = WaveformPaint.ref(this, WaveformDetailComponent.class, "songStructure");
        } catch (RuntimeException e) {
            logger.warn("Unable to read waveform state, falling back to the standard renderer.", e);
            fallback.set(true);
            super.paintComponent(g);
            return;
        }

        final Graphics2D g2 = (Graphics2D) g.create();
        try {
            paintSharp(g2, cueList, beatGrid, songStructure);
        } finally {
            g2.dispose();
        }

        // Let any attached overlay painter draw on the original graphics, exactly as the parent does.
        final OverlayPainter painter = WaveformPaint.ref(this, WaveformDetailComponent.class, "overlayPainter");
        if (painter != null) {
            painter.paintOverlay(this, g);
        }
    }

    private void paintSharp(Graphics2D g, CueList cueList, BeatGrid beatGrid,
                            RekordboxAnlz.SongStructureTag songStructure) {
        WaveformPaint.quality(g);
        final Rectangle clip = g.getClipBounds() != null ? g.getClipBounds() : new Rectangle(0, 0, getWidth(), getHeight());
        g.setColor(getBackgroundColor());
        g.fillRect(clip.x, clip.y, clip.width, clip.height);

        final int axis = getHeight() / 2;
        final int maxHeight = axis - VERTICAL_MARGIN;
        final int scale = Math.max(1, getScale());
        final boolean autoScroll = getAutoScroll();
        final long playHalfFrame = autoScroll ? Util.timeToHalfFrame(getFurthestPlaybackPosition()) : 0;
        final Color indicator = getIndicatorColor();
        final Color emphasis = getEmphasisColor();

        paintLoops(g, cueList, axis, maxHeight);
        if (beatGrid != null) {
            paintGridLines(g, clip, beatGrid, scale, axis, maxHeight, indicator);
        }

        final WaveformDetail detail = getWaveform();
        if (detail != null && maxHeight > 0) {
            paintWave(g, clip, samplesFor(detail), scale, autoScroll, playHalfFrame, axis, maxHeight);
        }

        if (beatGrid != null) {
            paintBeatTicks(g, clip, beatGrid, scale, axis, maxHeight, indicator, emphasis);
        }
        if (cueList != null) {
            paintCueList(g, clip, cueList, axis, maxHeight);
        }
        if (songStructure != null) {
            paintPhrases(g, clip, songStructure, axis, maxHeight);
        }
        paintPlayheads(g, indicator, emphasis);
    }

    private void paintLoops(Graphics2D g, CueList cueList, int axis, int maxHeight) {
        final boolean dynamic = isDynamicLoopDataAvailable();
        if (cueList != null) {
            for (CueList.Entry entry : cueList.entries) {
                if (entry.isLoop) {
                    final int start = millisecondsToX(entry.cueTime);
                    final int end = millisecondsToX(entry.loopTime);
                    g.setColor(dynamic ? INACTIVE_LOOP_BACKGROUND : LOOP_BACKGROUND);
                    g.fillRect(start, axis - maxHeight, end - start, maxHeight * 2);
                    if (!dynamic) {
                        g.setColor(LOOP_EDGE);
                        g.fillRect(start, axis - maxHeight, 1, maxHeight * 2);
                        g.fillRect(end - 1, axis - maxHeight, 1, maxHeight * 2);
                    }
                }
            }
        }
        if (dynamic) {
            for (final PlaybackState state : getPlaybackState()) {
                final CdjStatus status = (CdjStatus) VirtualCdj.getInstance().getLatestStatusFor(state.player);
                if (status != null && status.getLoopEnd() > 0) {
                    final int start = millisecondsToX(status.getLoopStart());
                    final int end = millisecondsToX(status.getLoopEnd());
                    g.setColor(LOOP_BACKGROUND);
                    g.fillRect(start, axis - maxHeight, end - start, maxHeight * 2);
                    g.setColor(LOOP_EDGE);
                    g.fillRect(start, axis - maxHeight, 1, maxHeight * 2);
                    g.fillRect(end - 1, axis - maxHeight, 1, maxHeight * 2);
                }
            }
        }
    }

    /**
     * Find the first beat at or before the left edge of the area being drawn.
     */
    private int firstVisibleBeat(Rectangle clip, BeatGrid beatGrid) {
        final int beat = beatGrid.findBeatAtTime(getTimeForX(clip.x - 2));
        return Math.max(1, beat);
    }

    /**
     * Faint full-height lines behind the waveform: bars stronger than beats, phrases (every four bars)
     * stronger still. This makes it easy to count beats when placing cues.
     */
    private void paintGridLines(Graphics2D g, Rectangle clip, BeatGrid beatGrid, int scale, int axis, int maxHeight,
                                Color indicator) {
        final Color beatLine = WaveformPaint.alpha(indicator, 26);
        final Color barLine = WaveformPaint.alpha(indicator, 60);
        final Color phraseLine = WaveformPaint.alpha(indicator, 95);
        final int right = clip.x + clip.width;
        for (int beat = firstVisibleBeat(clip, beatGrid); beat <= beatGrid.beatCount; beat++) {
            final int x = millisecondsToX(beatGrid.getTimeWithinTrack(beat));
            if (x > right + 1) {
                break;
            }
            final boolean downbeat = beatGrid.getBeatWithinBar(beat) == 1;
            if (!downbeat && scale > MAX_BEAT_SCALE) {
                continue;
            }
            if (downbeat) {
                final boolean phrase = (beatGrid.getBarNumber(beat) - 1) % 4 == 0;
                g.setColor(phrase ? phraseLine : barLine);
            } else {
                g.setColor(beatLine);
            }
            g.fillRect(x, axis - maxHeight, 1, maxHeight * 2);
        }
    }

    private void paintWave(Graphics2D g, Rectangle clip, Samples s, int scale, boolean autoScroll, long playHalfFrame,
                           int axis, int maxHeight) {
        final double density = WaveformPaint.deviceScale(g);
        final double step = 1.0 / density;
        final double unit = maxHeight / 31.0;  // The waveform data uses 31 as full height.
        // Each column is exactly one device pixel wide and its height is snapped to whole device pixels, so the
        // columns can be filled without anti-aliasing: crisp and fast enough for several players at once.
        final Object oldAntialias = g.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
        final double left = clip.x;
        final double right = clip.x + clip.width;
        final Rectangle2D.Double column = new Rectangle2D.Double();
        final int frames = s.height.length;

        for (double x = left; x < right; x += step) {
            final double start = segmentForX(x, scale, autoScroll, playHalfFrame);
            final double end = segmentForX(x + step, scale, autoScroll, playHalfFrame);
            if (end <= 0 || start >= frames) {
                continue;
            }
            if (s.style == WaveformStyle.THREE_BAND) {
                final double low = Math.min(maxHeight, WaveformPaint.peak(s.height, start, end) * unit);
                final double mid = Math.min(maxHeight, WaveformPaint.peak(s.mid, start, end) * unit);
                final double high = Math.min(maxHeight, WaveformPaint.peak(s.high, start, end) * unit);
                if (low > mid) {
                    fillColumn(g, column, x, step, axis, low, ThreeBandLayer.LOW.color);
                    fillColumn(g, column, x, step, axis, mid, ThreeBandLayer.LOW_AND_MIO.color);
                } else {
                    if (low != mid) {
                        fillColumn(g, column, x, step, axis, mid, ThreeBandLayer.MID.color);
                    }
                    fillColumn(g, column, x, step, axis, low, ThreeBandLayer.LOW_AND_MIO.color);
                }
                fillColumn(g, column, x, step, axis, high, ThreeBandLayer.HIGH.color);
            } else {
                final double h = Math.min(maxHeight, WaveformPaint.peak(s.height, start, end) * unit);
                final int index = WaveformPaint.peakIndex(s.height, start, end);
                if (index >= 0) {
                    fillColumn(g, column, x, step, axis, h, s.color[index]);
                }
            }
        }
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, oldAntialias);
    }

    private static void fillColumn(Graphics2D g, Rectangle2D.Double column, double x, double width, int axis,
                                   double halfHeight, Color color) {
        halfHeight = Math.round(halfHeight / width) * width;  // Snap to whole device pixels.
        if (halfHeight <= 0) {
            return;
        }
        g.setColor(color);
        column.setRect(x, axis - halfHeight, width, halfHeight * 2);
        g.fill(column);
    }

    private void paintBeatTicks(Graphics2D g, Rectangle clip, BeatGrid beatGrid, int scale, int axis, int maxHeight,
                                Color indicator, Color emphasis) {
        final int right = clip.x + clip.width;
        for (int beat = firstVisibleBeat(clip, beatGrid); beat <= beatGrid.beatCount; beat++) {
            final int x = millisecondsToX(beatGrid.getTimeWithinTrack(beat));
            if (x > right + 2) {
                break;
            }
            final boolean downbeat = beatGrid.getBeatWithinBar(beat) == 1;
            if (!downbeat && scale > MAX_BEAT_SCALE) {
                continue;  // Once zoomed out far enough, only show the downbeats, like CDJs.
            }
            if (downbeat) {
                g.setColor(emphasis);
                g.fillRect(x - 1, axis - maxHeight - 1 - DOWNBEAT_MARKER_HEIGHT, 2, DOWNBEAT_MARKER_HEIGHT);
                g.fillRect(x - 1, axis + maxHeight + 1, 2, DOWNBEAT_MARKER_HEIGHT);
            } else {
                g.setColor(indicator);
                g.fillRect(x, axis - maxHeight - 1 - BEAT_MARKER_HEIGHT, 1, BEAT_MARKER_HEIGHT);
                g.fillRect(x, axis + maxHeight + 1, 1, BEAT_MARKER_HEIGHT);
            }
        }
    }

    private static String cueLabel(CueList.Entry entry) {
        if (entry.hotCueNumber > 0) {
            final String label = String.valueOf((char) (64 + entry.hotCueNumber));
            return entry.comment.isEmpty() ? label : label + ": " + entry.comment;
        }
        return entry.comment;
    }

    private void paintCueList(Graphics2D g, Rectangle clip, CueList cueList, int axis, int maxHeight) {
        final Font font = getLabelFont();
        final int top = axis - maxHeight - VERTICAL_MARGIN + 1;
        final Path2D.Double triangle = new Path2D.Double();
        for (CueList.Entry entry : cueList.entries) {
            final int x = millisecondsToX(entry.cueTime);
            if (x < clip.x - 200 || x > clip.x + clip.width + 6) {
                continue;
            }
            final Color color = entry.getColor();

            // A guide line through the waveform so the exact cue position is obvious.
            g.setColor(WaveformPaint.alpha(color, 150));
            g.fillRect(x, axis - maxHeight, 1, maxHeight * 2);

            // A larger, anti-aliased marker above the waveform, outlined so it reads on any background.
            triangle.reset();
            triangle.moveTo(x - 5.5, top);
            triangle.lineTo(x + 6.5, top);
            triangle.lineTo(x + 0.5, top + 7);
            triangle.closePath();
            g.setColor(color);
            g.fill(triangle);
            g.setColor(PLAYHEAD_HALO);
            g.setStroke(new BasicStroke(1f));
            g.draw(triangle);

            final String label = cueLabel(entry);
            if (font != null && !label.isEmpty()) {
                g.setFont(font);
                final LineMetrics metrics = font.getLineMetrics(label, g.getFontRenderContext());
                final Rectangle2D bounds = font.getStringBounds(label, g.getFontRenderContext());
                final int textWidth = (int) Math.ceil(bounds.getWidth());
                final int textHeight = (int) Math.ceil(metrics.getAscent() + metrics.getDescent());
                g.setColor(color);
                g.fillRoundRect(x, axis - maxHeight - 2, textWidth + 6, textHeight + 2, 4, 4);
                g.setColor(WaveformPaint.contrastingText(color));
                g.drawString(label, x + 3, axis - maxHeight - 1 + metrics.getAscent());
            }
        }
    }

    private int scrolledX() {
        Container parent = getParent();
        while (parent != null) {
            if (parent instanceof javax.swing.JScrollPane) {
                return ((javax.swing.JScrollPane) parent).getViewport().getViewPosition().x;
            }
            parent = parent.getParent();
        }
        return 0;
    }

    private void paintPhrases(Graphics2D g, Rectangle clip, RekordboxAnlz.SongStructureTag songStructure, int axis,
                              int maxHeight) {
        final Font font = getLabelFont();
        if (font == null) {
            return;
        }
        final int scrolledX = scrolledX();
        g.setFont(font);
        for (int i = 0; i < songStructure.lenEntries(); i++) {
            final RekordboxAnlz.SongStructureEntry entry = songStructure.body().entries().get(i);
            final int endBeat = (i == songStructure.lenEntries() - 1) ? songStructure.body().endBeat() :
                    songStructure.body().entries().get(i + 1).beat();
            final int x1 = getXForBeat(entry.beat());
            final int x2 = getXForBeat(endBeat) - 1;
            if (x2 < clip.x || x1 > clip.x + clip.width) {
                continue;  // Not visible.
            }
            final String label = Util.phraseLabel(entry);
            if (label.isEmpty()) {
                continue;
            }
            final LineMetrics metrics = font.getLineMetrics(label, g.getFontRenderContext());
            final int textHeight = (int) Math.ceil(metrics.getAscent() + metrics.getDescent());
            final Shape oldClip = g.getClip();
            g.clipRect(x1, axis + maxHeight + 2 - textHeight, x2 - x1, textHeight + 2);
            g.setColor(Util.buildColor(Util.phraseColor(entry), PHRASE_TRANSPARENCY));
            g.fillRect(x1, axis + maxHeight + 2 - textHeight, x2 - x1, textHeight + 2);
            g.setColor(Util.buildColor(Util.phraseTextColor(entry), PHRASE_TRANSPARENCY));
            final int labelX = Math.max(x1, scrolledX);  // Keep the label in view as the phrase scrolls by.
            g.drawString(label, labelX + 2, axis + maxHeight);
            if (entry.fill() != 0) {
                final int xFill = getXForBeat(entry.beatFill());
                g.setColor(Util.buildColor(Color.white, PHRASE_TRANSPARENCY));
                final Stroke oldStroke = g.getStroke();
                g.setStroke(FILL_STROKE);
                g.drawLine(xFill, axis + maxHeight - 1, x2, axis + maxHeight - 1);
                g.setStroke(oldStroke);
            }
            g.setClip(oldClip);
        }
    }

    private void paintPlayheads(Graphics2D g, Color indicator, Color emphasis) {
        final int height = getHeight();
        // Stopped players first, so playing ones win when they overlap.
        for (int pass = 0; pass < 2; pass++) {
            final boolean playing = pass == 1;
            final Color color = playing ? Util.buildColor(emphasis, PLAYBACK_MARKER_PLAYING) :
                    Util.buildColor(indicator, PLAYBACK_MARKER_STOPPED);
            for (PlaybackState state : getPlaybackState()) {
                if (state.playing == playing) {
                    final int x = millisecondsToX(state.position) - (PLAYBACK_MARKER_WIDTH / 2);
                    g.setColor(PLAYHEAD_HALO);
                    g.fillRect(x - 1, 0, PLAYBACK_MARKER_WIDTH + 2, height);
                    g.setColor(color);
                    g.fillRect(x, 0, PLAYBACK_MARKER_WIDTH, height);
                }
            }
        }
    }
}

package beat_link_trigger.waveform;

import org.deepsymmetry.beatlink.CdjStatus;
import org.deepsymmetry.beatlink.Util;
import org.deepsymmetry.beatlink.VirtualCdj;
import org.deepsymmetry.beatlink.data.BeatGrid;
import org.deepsymmetry.beatlink.data.CueList;
import org.deepsymmetry.beatlink.data.OverlayPainter;
import org.deepsymmetry.beatlink.data.PlaybackState;
import org.deepsymmetry.beatlink.data.TimeFinder;
import org.deepsymmetry.beatlink.data.TrackPositionUpdate;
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
import javax.swing.Timer;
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
 * When scrolling with the track (auto-scroll), the playhead is a fixed needle in the center and the waveform
 * flows under it. The play position is read fresh for every frame and kept as a fractional pixel offset, with
 * the display redrawn at 60 frames per second while a player is playing, so the scroll is smooth instead of
 * stepping each time a status packet arrives. {@link #millisecondsToX(long)} and {@link #getTimeForX(int)} use
 * the same position, so beat lines, cues and overlay painters move in step with the waveform.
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

    /**
     * Half frames (the waveform's units) per millisecond: 75 frames per second, two half frames each.
     */
    private static final double HALF_FRAMES_PER_MS = 0.15;

    /**
     * Redraw interval while playing, about 120 frames per second: at 60 a 120 Hz (ProMotion) screen showed each
     * frame for an uneven number of refreshes, which looked like jitter. A frame paints in about 3 ms.
     */
    private static final int FRAME_INTERVAL_MS = 8;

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

    /**
     * The play position, in fractional milliseconds, used for everything drawn during the current paint, so the
     * waveform, grid, cues and overlays all agree. {@code NaN} when we are not painting.
     */
    private transient volatile double paintPosition = Double.NaN;

    /**
     * Drives smooth redraws while the monitored player is playing.
     */
    private transient Timer frameTimer;

    public SharpWaveformDetailComponent(int player) {
        super(player);
    }

    public SharpWaveformDetailComponent(WaveformDetail waveform, TrackMetadata metadata, BeatGrid beatGrid) {
        super(waveform, metadata, beatGrid);
    }

    public SharpWaveformDetailComponent(WaveformDetail waveform, CueList cueList, BeatGrid beatGrid) {
        super(waveform, cueList, beatGrid);
    }

    @Override
    public void addNotify() {
        super.addNotify();
        if (frameTimer == null) {
            frameTimer = new Timer(FRAME_INTERVAL_MS, e -> {
                if (framesDriven()) {
                    super.repaint();
                }
            });
            frameTimer.setCoalesce(true);
        }
        frameTimer.start();
    }

    @Override
    public void removeNotify() {
        if (frameTimer != null) {
            frameTimer.stop();
        }
        super.removeNotify();
    }

    /**
     * Whether our frame timer is drawing every frame, because the waveform is on screen and scrolling.
     */
    private boolean framesDriven() {
        return frameTimer != null && frameTimer.isRunning() && isShowing() && getAutoScroll() && anyPlaying();
    }

    /**
     * While the frame timer draws every frame, skip the other repaint requests (beat-link's own 30 fps animation
     * thread and status updates). Two clocks asking for frames made them arrive unevenly, which looked like jitter.
     */
    @Override
    public void repaint() {
        if (!framesDriven()) {
            super.repaint();
        }
    }

    private boolean anyPlaying() {
        for (PlaybackState state : getPlaybackState()) {
            if (state.playing) {
                return true;
            }
        }
        return false;
    }

    /**
     * How quickly the displayed position eases toward the reported position, in seconds. Each status packet
     * corrects the time finder's estimate by a few milliseconds; following those corrections instantly makes the
     * waveform twitch, so we glide toward them over about this long instead.
     */
    private static final double CORRECTION_SECONDS = 0.35;

    /**
     * Corrections larger than this (a seek, a cue jump, a loop) are applied at once rather than glided.
     */
    private static final double SNAP_MS = 120.0;

    private double smoothedMs = Double.NaN;
    private long smoothedAt;

    /**
     * Advances our own play clock: it runs at the player's pitch-adjusted speed from wherever it was last frame,
     * and eases toward the position the time finder reports, so the scroll speed is steady and never jumps
     * when a packet arrives.
     */
    private synchronized double smoothedPosition(TrackPositionUpdate update, long target) {
        final long now = System.nanoTime();
        if (!update.playing || Double.isNaN(smoothedMs)) {
            smoothedMs = target;
        } else {
            final double elapsedMs = (now - smoothedAt) / 1_000_000.0;
            final double direction = update.reverse ? -1.0 : 1.0;
            final double predicted = smoothedMs + elapsedMs * update.pitch * direction;
            final double error = target - predicted;
            if (Math.abs(error) > SNAP_MS) {
                smoothedMs = target;
            } else {
                final double blend = 1.0 - Math.exp(-(elapsedMs / 1000.0) / CORRECTION_SECONDS);
                smoothedMs = predicted + error * blend;
            }
        }
        smoothedAt = now;
        return smoothedMs;
    }

    /**
     * The freshest, smoothest play position we can get. When we are watching a real player, we follow the time
     * finder, which interpolates between status packets, through our own steady clock (see
     * {@link #smoothedPosition}). Otherwise (simulation, or a show's static view) we use the stored position.
     */
    private double livePosition() {
        final int player = getMonitoredPlayer();
        if (player > 0) {
            try {
                final TimeFinder finder = TimeFinder.getInstance();
                if (finder.isRunning()) {
                    final TrackPositionUpdate update = finder.getLatestPositionFor(player);
                    final long time = finder.getTimeFor(player);
                    if (update != null && time >= 0) {
                        return smoothedPosition(update, time);
                    }
                }
            } catch (RuntimeException e) {
                // Fall through to the stored position.
            }
        }
        synchronized (this) {
            smoothedMs = Double.NaN;
        }
        return getFurthestPlaybackPosition();
    }

    private double currentPosition() {
        final double painting = paintPosition;
        return Double.isNaN(painting) ? livePosition() : painting;
    }

    /**
     * The exact, fractional x coordinate for a time. In auto-scroll mode the play position sits at the center.
     */
    private double xFor(long milliseconds) {
        final int scale = Math.max(1, getScale());
        if (getAutoScroll()) {
            return getWidth() / 2.0 + (milliseconds - currentPosition()) * HALF_FRAMES_PER_MS / scale;
        }
        return Util.timeToHalfFrame(milliseconds) / (double) scale;
    }

    @Override
    public int millisecondsToX(long milliseconds) {
        if (!getAutoScroll()) {
            return super.millisecondsToX(milliseconds);
        }
        return (int) Math.floor(xFor(milliseconds));
    }

    @Override
    public long getTimeForX(int x) {
        if (!getAutoScroll()) {
            return super.getTimeForX(x);
        }
        final int scale = Math.max(1, getScale());
        return Math.round((x - getWidth() / 2.0) * scale / HALF_FRAMES_PER_MS + currentPosition());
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
                        // In the analysis data the red field holds the lows, the blue field the mids, and the
                        // green field the highs. Draw them in a cool palette so the red needle always stands out.
                        palette[key] = WaveformPaint.coolColor(red / 7f, blue / 7f, green / 7f);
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
    private double segmentForX(double x, int scale, boolean autoScroll, double playHalfFrame) {
        if (autoScroll) {
            return (x - getWidth() / 2.0) * scale + playHalfFrame;
        }
        return x * scale;
    }

    /**
     * The inverse of {@link #segmentForX}.
     */
    private double xForSegment(double segment, int scale, boolean autoScroll, double playHalfFrame) {
        if (autoScroll) {
            return (segment - playHalfFrame) / scale + getWidth() / 2.0;
        }
        return segment / scale;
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

        paintPosition = livePosition();  // Freeze the position so every part of this frame agrees.
        try {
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
        } finally {
            paintPosition = Double.NaN;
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
        final double playHalfFrame = autoScroll ? currentPosition() * HALF_FRAMES_PER_MS : 0;
        final Color indicator = getIndicatorColor();
        final Color emphasis = getEmphasisColor();

        paintLoops(g, cueList, axis, maxHeight);

        final WaveformDetail detail = getWaveform();
        if (detail != null && maxHeight > 0) {
            paintWave(g, clip, samplesFor(detail), scale, autoScroll, playHalfFrame, axis, maxHeight);
        }

        // Beat and bar lines go over the waveform, translucent, so they stay visible through loud passages.
        if (beatGrid != null) {
            paintGridLines(g, clip, beatGrid, scale, axis, maxHeight, indicator);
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
     * Translucent full-height beat lines drawn over the waveform: every beat, with bar lines (each downbeat)
     * brighter and wider, and every fourth bar brighter still, so you can count beats and bars at a glance.
     * Positions are fractional, so the lines glide with the waveform instead of snapping between pixels.
     */
    private void paintGridLines(Graphics2D g, Rectangle clip, BeatGrid beatGrid, int scale, int axis, int maxHeight,
                                Color indicator) {
        final Color beatLine = WaveformPaint.alpha(indicator, 70);
        final Color barLine = WaveformPaint.alpha(indicator, 165);
        final Color phraseLine = WaveformPaint.alpha(indicator, 225);
        final double right = clip.x + clip.width;
        final Rectangle2D.Double line = new Rectangle2D.Double();
        for (int beat = firstVisibleBeat(clip, beatGrid); beat <= beatGrid.beatCount; beat++) {
            final double x = xFor(beatGrid.getTimeWithinTrack(beat));
            if (x > right + 2) {
                break;
            }
            final boolean downbeat = beatGrid.getBeatWithinBar(beat) == 1;
            if (!downbeat && scale > MAX_BEAT_SCALE) {
                continue;
            }
            final double width;
            if (downbeat) {
                final boolean phrase = (beatGrid.getBarNumber(beat) - 1) % 4 == 0;
                g.setColor(phrase ? phraseLine : barLine);
                width = phrase ? 2.5 : 2.0;
            } else {
                g.setColor(beatLine);
                width = 1.0;
            }
            line.setRect(x - width / 2.0, axis - maxHeight, width, maxHeight * 2.0);
            g.fill(line);
        }
    }

    private void paintWave(Graphics2D g, Rectangle clip, Samples s, int scale, boolean autoScroll, double playHalfFrame,
                           int axis, int maxHeight) {
        final double step = 1.0 / WaveformPaint.deviceScale(g);
        final double unit = maxHeight / 31.0;  // The waveform data uses 31 as full height.
        // Sample the waveform in fixed buckets of the track, not of the screen, then draw them wherever they fall.
        // Screen-aligned buckets catch different peaks each frame as the waveform scrolls by fractions of a pixel,
        // which made the outline shimmer. Start a little outside the dirty area so the outline joins up seamlessly.
        final double bucket = scale * step;  // Segments per device pixel.
        final double firstBucket = Math.floor(segmentForX(Math.floor(clip.x) - 2, scale, autoScroll, playHalfFrame) / bucket);
        final double left = xForSegment(firstBucket * bucket, scale, autoScroll, playHalfFrame);
        final int n = (int) Math.ceil((clip.width + 5) / step);
        final int frames = s.height.length;
        final boolean threeBand = s.style == WaveformStyle.THREE_BAND;
        final float[] low = new float[n];
        final float[] mid = threeBand ? new float[n] : null;
        final float[] high = threeBand ? new float[n] : null;
        final Color[] colors = threeBand ? null : new Color[n];

        for (int i = 0; i < n; i++) {
            final double start = (firstBucket + i) * bucket;
            final double end = start + bucket;
            if (end <= 0 || start >= frames) {
                continue;
            }
            low[i] = (float) Math.min(maxHeight, WaveformPaint.peak(s.height, start, end) * unit);
            if (threeBand) {
                mid[i] = (float) Math.min(maxHeight, WaveformPaint.peak(s.mid, start, end) * unit);
                high[i] = (float) Math.min(maxHeight, WaveformPaint.peak(s.high, start, end) * unit);
            } else {
                final int index = WaveformPaint.peakIndex(s.height, start, end);
                colors[i] = (index >= 0) ? s.color[index] : null;
            }
        }

        if (threeBand) {
            // Layered like the CDJ-3000 three-band view: lows at the back, mids over them, highs in front.
            WaveformPaint.smooth(low, n);
            WaveformPaint.smooth(mid, n);
            WaveformPaint.smooth(high, n);
            WaveformPaint.fillEnvelope(g, ThreeBandLayer.LOW.color, low, n, left, step, axis, true);
            WaveformPaint.fillEnvelope(g, ThreeBandLayer.MID.color, mid, n, left, step, axis, true);
            WaveformPaint.fillEnvelope(g, ThreeBandLayer.HIGH.color, high, n, left, step, axis, true);
        } else {
            WaveformPaint.smooth(low, n);
            WaveformPaint.fillEnvelope(g, WaveformPaint.columnPaint(colors, n, left, step), low, n, left, step,
                    axis, true);
        }
    }

    private void paintBeatTicks(Graphics2D g, Rectangle clip, BeatGrid beatGrid, int scale, int axis, int maxHeight,
                                Color indicator, Color emphasis) {
        final double right = clip.x + clip.width;
        final Rectangle2D.Double tick = new Rectangle2D.Double();
        for (int beat = firstVisibleBeat(clip, beatGrid); beat <= beatGrid.beatCount; beat++) {
            final double x = xFor(beatGrid.getTimeWithinTrack(beat));
            if (x > right + 2) {
                break;
            }
            final boolean downbeat = beatGrid.getBeatWithinBar(beat) == 1;
            if (!downbeat && scale > MAX_BEAT_SCALE) {
                continue;  // Once zoomed out far enough, only show the downbeats, like CDJs.
            }
            if (downbeat) {
                g.setColor(emphasis);
                tick.setRect(x - 1.0, axis - maxHeight - 1 - DOWNBEAT_MARKER_HEIGHT, 2, DOWNBEAT_MARKER_HEIGHT);
                g.fill(tick);
                tick.setRect(x - 1.0, axis + maxHeight + 1, 2, DOWNBEAT_MARKER_HEIGHT);
                g.fill(tick);
            } else {
                g.setColor(indicator);
                tick.setRect(x - 0.5, axis - maxHeight - 1 - BEAT_MARKER_HEIGHT, 1, BEAT_MARKER_HEIGHT);
                g.fill(tick);
                tick.setRect(x - 0.5, axis + maxHeight + 1, 1, BEAT_MARKER_HEIGHT);
                g.fill(tick);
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

    /**
     * The fixed play-position needle in the center of an auto-scrolling view: a full-height line with a dark
     * halo so it reads on any waveform color, and small pointers at the top and bottom edges.
     */
    private void paintNeedle(Graphics2D g, int height, Color color) {
        final double center = getWidth() / 2.0;
        g.setColor(PLAYHEAD_HALO);
        g.fill(new Rectangle2D.Double(center - 2.5, 0, 5, height));
        g.setColor(color);
        g.fill(new Rectangle2D.Double(center - 1, 0, 2, height));
        final double size = Math.max(5.0, Math.min(9.0, height / 14.0));
        final Path2D.Double pointer = new Path2D.Double();
        pointer.moveTo(center - size, 0);
        pointer.lineTo(center + size, 0);
        pointer.lineTo(center, size);
        pointer.closePath();
        pointer.moveTo(center - size, height);
        pointer.lineTo(center + size, height);
        pointer.lineTo(center, height - size);
        pointer.closePath();
        g.fill(pointer);
        g.setColor(PLAYHEAD_HALO);
        g.setStroke(new BasicStroke(1f));
        g.draw(pointer);
    }

    private void paintPlayheads(Graphics2D g, Color indicator, Color emphasis) {
        final int height = getHeight();
        if (getAutoScroll()) {
            paintNeedle(g, height, anyPlaying() ? emphasis : indicator);
            return;
        }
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

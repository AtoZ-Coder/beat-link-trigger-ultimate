package beat_link_trigger.waveform;

import org.deepsymmetry.beatlink.Util;
import org.deepsymmetry.beatlink.data.BeatGrid;
import org.deepsymmetry.beatlink.data.CueList;
import org.deepsymmetry.beatlink.data.OverlayPainter;
import org.deepsymmetry.beatlink.data.PlaybackState;
import org.deepsymmetry.beatlink.data.TrackMetadata;
import org.deepsymmetry.beatlink.data.WaveformPreview;
import org.deepsymmetry.beatlink.data.WaveformPreviewComponent;
import org.deepsymmetry.beatlink.data.WaveformFinder.ThreeBandLayer;
import org.deepsymmetry.beatlink.data.WaveformFinder.WaveformStyle;
import org.deepsymmetry.cratedigger.pdb.RekordboxAnlz;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.awt.geom.Path2D;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A drop-in replacement for the beat-link {@link WaveformPreviewComponent} that draws the whole-track overview
 * directly at the display's pixel density instead of stretching a small cached bitmap. That keeps it sharp when
 * the window is maximised or on high-density screens. It also dims the part of the track already played, and
 * draws larger cue markers and an outlined playhead.
 *
 * Geometry matches the parent class, so tool tips, click handling and overlay painters keep working.
 */
public class SharpWaveformPreviewComponent extends WaveformPreviewComponent {

    private static final Logger logger = LoggerFactory.getLogger(SharpWaveformPreviewComponent.class);

    // Geometry matching the beat-link component.
    private static final int CUE_MARKER_TOP = 4;
    private static final int CUE_MARKER_HEIGHT = 4;
    private static final int POSITION_MARKER_TOP = CUE_MARKER_TOP + CUE_MARKER_HEIGHT;
    private static final int WAVEFORM_TOP = POSITION_MARKER_TOP + 2;
    private static final int PLAYBACK_BAR_HEIGHT = 4;
    private static final int MINUTE_MARKER_HEIGHT = 4;
    private static final int WAVEFORM_MARGIN = 4;

    private static final Color PLAYHEAD_HALO = new Color(0, 0, 0, 170);
    private static final Color PLAYBACK_MARKER_PLAYING = new Color(255, 0, 0, 245);
    private static final Color PLAYBACK_MARKER_STOPPED = new Color(255, 255, 255, 245);

    private final AtomicBoolean fallback = new AtomicBoolean(false);
    private transient volatile Samples samples;

    public SharpWaveformPreviewComponent(int player) {
        super(player);
    }

    public SharpWaveformPreviewComponent(WaveformPreview preview, TrackMetadata metadata) {
        super(preview, metadata);
    }

    public SharpWaveformPreviewComponent(WaveformPreview preview, int duration, CueList cueList) {
        super(preview, duration, cueList);
    }

    private int waveformHeight() {
        return getHeight() - POSITION_MARKER_TOP - 9 - PLAYBACK_BAR_HEIGHT - MINUTE_MARKER_HEIGHT;
    }

    private int waveformWidth() {
        return getWidth() - WAVEFORM_MARGIN * 2;
    }

    private int playbackBarTop() {
        return WAVEFORM_TOP + waveformHeight() + 3;
    }

    private int minuteMarkerTop() {
        return playbackBarTop() + PLAYBACK_BAR_HEIGHT + 3;
    }

    private int positionMarkerHeight() {
        return minuteMarkerTop() - POSITION_MARKER_TOP - 1;
    }

    /**
     * The preview data decoded into arrays of layer heights and colors.
     */
    private static final class Samples {
        final WaveformPreview source;
        final WaveformStyle style;
        final float[] back;   // RGB back layer, blue height, or three band cumulative high.
        final float[] front;  // RGB front layer, or three band cumulative mid.
        final float[] low;    // Three band low only.
        final Color[] backColor;
        final Color[] frontColor;

        Samples(WaveformPreview preview) {
            source = preview;
            style = preview.style;
            final int count = preview.segmentCount;
            back = new float[count];
            if (style == WaveformStyle.THREE_BAND) {
                front = new float[count];
                low = new float[count];
                backColor = null;
                frontColor = null;
                for (int i = 0; i < count; i++) {
                    back[i] = preview.segmentHeight(i, ThreeBandLayer.HIGH);
                    front[i] = preview.segmentHeight(i, ThreeBandLayer.MID);
                    low[i] = preview.segmentHeight(i, ThreeBandLayer.LOW);
                }
            } else {
                final boolean rgb = style == WaveformStyle.RGB;
                front = rgb ? new float[count] : null;
                frontColor = rgb ? new Color[count] : null;
                low = null;
                backColor = new Color[count];
                for (int i = 0; i < count; i++) {
                    back[i] = preview.segmentHeight(i, false);
                    backColor[i] = WaveformPaint.coolColor(preview.segmentColor(i, false));
                    if (rgb) {
                        front[i] = preview.segmentHeight(i, true);
                        frontColor[i] = WaveformPaint.coolColor(preview.segmentColor(i, true));
                    }
                }
            }
        }
    }

    private Samples samplesFor(WaveformPreview preview) {
        Samples current = samples;
        if (current == null || current.source != preview) {
            current = new Samples(preview);
            samples = current;
        }
        return current;
    }

    @Override
    protected synchronized void paintComponent(Graphics g) {
        if (fallback.get()) {
            super.paintComponent(g);
            return;
        }
        final int duration;
        final BeatGrid beatGrid;
        final RekordboxAnlz.SongStructureTag songStructure;
        final OverlayPainter painter;
        try {
            duration = WaveformPaint.intRef(this, WaveformPreviewComponent.class, "duration");
            beatGrid = WaveformPaint.ref(this, WaveformPreviewComponent.class, "beatGrid");
            songStructure = WaveformPaint.ref(this, WaveformPreviewComponent.class, "songStructure");
            painter = WaveformPaint.ref(this, WaveformPreviewComponent.class, "overlayPainter");
        } catch (RuntimeException e) {
            logger.warn("Unable to read waveform preview state, falling back to the standard renderer.", e);
            fallback.set(true);
            super.paintComponent(g);
            return;
        }

        final Graphics2D g2 = (Graphics2D) g.create();
        try {
            paintSharp(g2, duration, beatGrid, songStructure);
        } finally {
            g2.dispose();
        }
        if (painter != null) {
            painter.paintOverlay(this, g);
        }
    }

    private void paintSharp(Graphics2D g, int duration, BeatGrid beatGrid,
                            RekordboxAnlz.SongStructureTag songStructure) {
        WaveformPaint.quality(g);
        final Rectangle clip = g.getClipBounds() != null ? g.getClipBounds() : new Rectangle(0, 0, getWidth(), getHeight());
        final Color background = getBackgroundColor();
        final Color indicator = getIndicatorColor();
        final Color emphasis = getEmphasisColor();
        g.setColor(background);
        g.fillRect(clip.x, clip.y, clip.width, clip.height);

        final PlaybackState furthest = getFurthestPlaybackState();
        final long maxPosition = (furthest == null) ? 0 : furthest.position;
        final int playedX = (duration > 0 && furthest != null) ? millisecondsToX(maxPosition) : WAVEFORM_MARGIN;

        final WaveformPreview preview = getWaveformPreview();
        if (preview != null && waveformHeight() > 0 && waveformWidth() > 0) {
            paintWave(g, clip, samplesFor(preview), preview.maxHeight);
            if (playedX > WAVEFORM_MARGIN) {
                // Dim what has already played, so the remaining part of the track stands out.
                g.setColor(WaveformPaint.alpha(background, 110));
                g.fillRect(WAVEFORM_MARGIN, WAVEFORM_TOP, playedX - WAVEFORM_MARGIN, waveformHeight());
            }
        }

        if (duration > 0) {
            paintProgressBar(g, clip, playedX, indicator);
            if (songStructure != null && beatGrid != null) {
                paintPhrases(g, clip, songStructure);
            }
            g.setColor(indicator);
            for (int time = 60; time < duration; time += 60) {
                final int x = millisecondsToX(time * 1000L);
                g.fillRect(x, minuteMarkerTop(), 1, MINUTE_MARKER_HEIGHT + 1);
            }
            paintPlayheads(g, indicator, emphasis);
        }

        final CueList cueList = getCueList();
        if (cueList != null) {
            paintCueList(g, clip, cueList);
        }
    }

    private void paintWave(Graphics2D g, Rectangle clip, Samples s, int dataMaxHeight) {
        final double step = 1.0 / WaveformPaint.deviceScale(g);
        final int width = waveformWidth();
        final int height = waveformHeight();
        final double unit = (double) height / Math.max(1, dataMaxHeight);
        final double bottom = WAVEFORM_TOP + height;
        final double perPixel = (double) s.back.length / width;
        final double left = Math.max(clip.x - 2, WAVEFORM_MARGIN);
        final double right = Math.min(clip.x + clip.width + 2, WAVEFORM_MARGIN + width);
        final int n = Math.max(0, (int) Math.ceil((right - left) / step));
        final boolean threeBand = s.style == WaveformStyle.THREE_BAND;
        final float[] back = new float[n];
        final float[] front = (s.front != null) ? new float[n] : null;
        final float[] low = threeBand ? new float[n] : null;
        final Color[] backColors = threeBand ? null : new Color[n];
        final Color[] frontColors = (!threeBand && s.front != null) ? new Color[n] : null;

        for (int i = 0; i < n; i++) {
            final double x = left + i * step;
            final double start = (x - WAVEFORM_MARGIN) * perPixel;
            final double end = (x + step - WAVEFORM_MARGIN) * perPixel;
            back[i] = (float) Math.min(height, WaveformPaint.peak(s.back, start, end) * unit);
            if (front != null) {
                front[i] = (float) Math.min(height, WaveformPaint.peak(s.front, start, end) * unit);
            }
            if (threeBand) {
                low[i] = (float) Math.min(height, WaveformPaint.peak(s.low, start, end) * unit);
            } else {
                final int b = WaveformPaint.peakIndex(s.back, start, end);
                backColors[i] = (b >= 0) ? s.backColor[b] : null;
                if (frontColors != null) {
                    final int f = WaveformPaint.peakIndex(s.front, start, end);
                    frontColors[i] = (f >= 0) ? s.frontColor[f] : null;
                }
            }
        }

        WaveformPaint.smooth(back, n);
        if (front != null) {
            WaveformPaint.smooth(front, n);
        }
        if (threeBand) {
            WaveformPaint.smooth(low, n);
            WaveformPaint.fillEnvelope(g, ThreeBandLayer.HIGH.color, back, n, left, step, bottom, false);
            WaveformPaint.fillEnvelope(g, ThreeBandLayer.MID.color, front, n, left, step, bottom, false);
            WaveformPaint.fillEnvelope(g, ThreeBandLayer.LOW.color, low, n, left, step, bottom, false);
        } else {
            WaveformPaint.fillEnvelope(g, WaveformPaint.columnPaint(backColors, n, left, step), back, n, left, step,
                    bottom, false);
            if (front != null) {
                WaveformPaint.fillEnvelope(g, WaveformPaint.columnPaint(frontColors, n, left, step), front, n, left,
                        step, bottom, false);
            }
        }
    }

    private void paintProgressBar(Graphics2D g, Rectangle clip, int playedX, Color indicator) {
        final int top = playbackBarTop();
        final int left = WAVEFORM_MARGIN;
        final int right = WAVEFORM_MARGIN + waveformWidth();
        // Played part: an outline. Unplayed part: solid. Same meaning as the CDJ display, but drawn as clean shapes.
        if (playedX > left + 1) {
            g.setColor(WaveformPaint.alpha(indicator, 90));
            g.fillRect(left, top, playedX - 1 - left, 1);
            g.fillRect(left, top + PLAYBACK_BAR_HEIGHT, playedX - 1 - left, 1);
            g.fillRect(left, top, 1, PLAYBACK_BAR_HEIGHT + 1);
        }
        if (right > playedX + 2) {
            g.setColor(WaveformPaint.alpha(indicator, 200));
            g.fillRect(playedX + 2, top, right - playedX - 2, PLAYBACK_BAR_HEIGHT + 1);
        }
    }

    private void paintPhrases(Graphics2D g, Rectangle clip, RekordboxAnlz.SongStructureTag songStructure) {
        for (int i = 0; i < songStructure.lenEntries(); i++) {
            final RekordboxAnlz.SongStructureEntry entry = songStructure.body().entries().get(i);
            final int endBeat = (i == songStructure.lenEntries() - 1) ? songStructure.body().endBeat() :
                    songStructure.body().entries().get(i + 1).beat();
            final int x1 = getXForBeat(entry.beat());
            final int x2 = getXForBeat(endBeat) - 1;
            if (x2 < clip.x || x1 > clip.x + clip.width) {
                continue;
            }
            g.setColor(Util.phraseColor(entry));
            g.fillRect(x1, minuteMarkerTop() - 1, x2 - x1, MINUTE_MARKER_HEIGHT - 1);
        }
    }

    private void paintPlayheads(Graphics2D g, Color indicator, Color emphasis) {
        final int height = positionMarkerHeight();
        for (int pass = 0; pass < 2; pass++) {
            final boolean playing = pass == 1;
            final Color color = playing ? Util.buildColor(emphasis, PLAYBACK_MARKER_PLAYING) :
                    Util.buildColor(indicator, PLAYBACK_MARKER_STOPPED);
            for (PlaybackState state : getPlaybackState()) {
                if (state.playing == playing) {
                    final int x = millisecondsToX(state.position) - 1;
                    g.setColor(PLAYHEAD_HALO);
                    g.fillRect(x - 1, POSITION_MARKER_TOP, 4, height);
                    g.setColor(color);
                    g.fillRect(x, POSITION_MARKER_TOP, 2, height);
                }
            }
        }
    }

    private void paintCueList(Graphics2D g, Rectangle clip, CueList cueList) {
        final Path2D.Double triangle = new Path2D.Double();
        for (CueList.Entry entry : cueList.entries) {
            final int x = millisecondsToX(entry.cueTime);
            if (x < clip.x - 6 || x > clip.x + clip.width + 6) {
                continue;
            }
            triangle.reset();
            triangle.moveTo(x - 4, CUE_MARKER_TOP - 1);
            triangle.lineTo(x + 5, CUE_MARKER_TOP - 1);
            triangle.lineTo(x + 0.5, CUE_MARKER_TOP + CUE_MARKER_HEIGHT + 1);
            triangle.closePath();
            g.setColor(entry.getColor());
            g.fill(triangle);
        }
    }
}

package com.takparcels.plugin.overlay;

import android.opengl.GLES30;
import android.os.SystemClock;
import android.util.Pair;

import com.atakmap.map.MapRenderer;
import com.atakmap.map.layer.AbstractLayer;
import com.atakmap.map.layer.Layer;
import com.atakmap.map.layer.feature.Feature;
import com.atakmap.map.layer.opengl.GLAbstractLayer2;
import com.atakmap.map.layer.opengl.GLLayer2;
import com.atakmap.map.layer.opengl.GLLayerSpi2;
import com.atakmap.map.opengl.GLAntiAliasedLine;
import com.atakmap.map.opengl.GLMapView;

import java.nio.DoubleBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;

/**
 * Shows parcel outlines through 3D buildings.
 *
 * ATAK paints the outlines of map items onto the ground, so anything standing on the ground
 * covers them. This layer draws the same outlines again after the buildings, but only the parts
 * that are hidden. It must sit above the building layers and below the map items.
 */
final class HiddenOutlines extends AbstractLayer {

    /** A piece of the outlines, small enough to prepare within one frame. */
    static final class Chunk {
        final double[] segments;   // see OutlineGeometry
        final int color;
        final float width;

        Chunk(double[] segments, int color, float width) {
            this.segments = segments;
            this.color = color;
            this.width = width;
        }
    }

    private static final int CHUNK_LENGTH = 1500 * 6;

    /** Wait at least this long between two updates for terrain that is still loading. */
    private static final long TERRAIN_CHECK_MS = 2000;

    private final Runnable onTerrainChanged;
    private volatile List<Chunk> chunks = Collections.emptyList();
    private volatile int terrainVersion;

    /** @param onTerrainChanged called on the GL thread when the outlines need new altitudes */
    HiddenOutlines(String name, Runnable onTerrainChanged) {
        super(name);
        this.onTerrainChanged = onTerrainChanged;
    }

    /** Adds segments to a list for {@link #show}, in pieces of a suitable size. */
    static void addChunks(List<Chunk> to, double[] segments, int color, double width) {
        for (int i = 0; i < segments.length; i += CHUNK_LENGTH) {
            to.add(new Chunk(Arrays.copyOfRange(segments, i,
                    Math.min(segments.length, i + CHUNK_LENGTH)), color, (float) width));
        }
    }

    /** Replaces what is drawn. Any thread; the caller asks the map for a new frame. */
    void show(List<Chunk> next, int terrain) {
        terrainVersion = terrain;
        chunks = next;
    }

    /** Notes that the altitudes are still right for this version of the terrain. */
    void terrainChecked(int terrain) {
        terrainVersion = terrain;
    }

    static final GLLayerSpi2 SPI = new GLLayerSpi2() {
        @Override
        public int getPriority() {
            return 1;
        }

        @Override
        public GLLayer2 create(Pair<MapRenderer, Layer> arg) {
            return arg.second instanceof HiddenOutlines
                    ? new Renderer(arg.first, (HiddenOutlines) arg.second) : null;
        }
    };

    /** Everything here runs on the GL thread. */
    private static final class Renderer extends GLAbstractLayer2 {

        private static final class Line {
            final GLAntiAliasedLine gl = new GLAntiAliasedLine();
            final Chunk chunk;

            Line(Chunk chunk) {
                this.chunk = chunk;
                gl.setLineData(DoubleBuffer.wrap(chunk.segments), 3,
                        GLAntiAliasedLine.ConnectionType.SEGMENTS, Feature.AltitudeMode.Absolute);
            }

            void draw(GLMapView view) {
                int c = chunk.color;
                gl.draw(view, (c >> 16 & 0xFF) / 255f, (c >> 8 & 0xFF) / 255f, (c & 0xFF) / 255f,
                        (c >>> 24) / 255f, chunk.width);
            }
        }

        private final HiddenOutlines layer;
        private List<Chunk> accepted = Collections.emptyList();
        private List<Line> lines = new ArrayList<>();
        // The next outlines. Their first drawing is the slow one, so they join one per frame, and
        // the old ones stay until all are in.
        private final Deque<Chunk> incoming = new ArrayDeque<>();
        private List<Line> arrived = new ArrayList<>();
        private long terrainCheckedAt;

        Renderer(MapRenderer context, HiddenOutlines layer) {
            super(context, layer, GLMapView.RENDER_PASS_SPRITES);
            this.layer = layer;
        }

        @Override
        protected void drawImpl(GLMapView view, int renderPass) {
            if ((renderPass & GLMapView.RENDER_PASS_SPRITES) == 0) return;
            List<Chunk> latest = layer.chunks;
            if (latest != accepted) {
                accepted = latest;
                releaseAll(arrived);
                incoming.clear();
                incoming.addAll(latest);
                if (latest.isEmpty()) releaseAll(lines);
            }
            if (lines.isEmpty() && incoming.isEmpty()) return;
            checkTerrain(view);

            view.scratch.depth.save();
            try {
                GLES30.glDepthMask(false);
                if (view.currentPass.drawTilt > 0) {
                    GLES30.glEnable(GLES30.GL_DEPTH_TEST);
                    GLES30.glDepthFunc(GLES30.GL_GREATER);   // only what is behind something
                } else {
                    // Seen from straight above, both drawings fall on the same spot.
                    GLES30.glDisable(GLES30.GL_DEPTH_TEST);
                }
                for (Line l : lines) l.draw(view);
                if (!incoming.isEmpty()) arrived.add(new Line(incoming.poll()));
                for (Line l : arrived) l.draw(view);
            } finally {
                view.scratch.depth.restore();
            }

            if (!incoming.isEmpty()) {
                view.requestRefresh();
            } else if (!arrived.isEmpty()) {
                releaseAll(lines);
                lines = arrived;
                arrived = new ArrayList<>();
            }
        }

        private void checkTerrain(GLMapView view) {
            if (view.getTerrainVersion() == layer.terrainVersion) return;
            long now = SystemClock.uptimeMillis();
            if (now - terrainCheckedAt < TERRAIN_CHECK_MS) return;
            terrainCheckedAt = now;
            layer.onTerrainChanged.run();
        }

        private static void releaseAll(List<Line> list) {
            for (Line l : list) l.gl.release();
            list.clear();
        }

        @Override
        public void release() {
            releaseAll(lines);
            releaseAll(arrived);
            incoming.clear();
            accepted = Collections.emptyList();   // drawn again if the map comes back
            super.release();
        }
    }
}

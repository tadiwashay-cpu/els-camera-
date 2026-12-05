package net.sourceforge.opencamera.cameracontroller;

/** ELS: the geometry of the stabilization warp. Plain Java so it can be unit tested on a PC.
 *
 *  The camera writes an input frame (e.g. 2560x1440). The recording shows a centred crop of it,
 *  cropZoom times smaller (e.g. 1.2), seen from a "virtual" camera: the steady camera that the
 *  smoothed path says we should have had. Its rotation relative to the real camera decides which
 *  part of the input each output pixel comes from. The spare pixels round the crop are the margin
 *  the correction can use.
 *
 *  Coordinates:
 *  - Input pixels: x right, y down, 0..inputWidth and 0..inputHeight (pixel edges, not centres).
 *  - Output "uv", as drawn by OpenGL: u right and v UP, both 0..1.
 *  - Texture coordinates of the stored input frame: s right and t UP, both 0..1. ElsRenderer
 *    stores frames so that t = 1 - y / inputHeight.
 *  - Camera rays: x right, y down, z forward, as in ElsMath.
 *
 *  The output is drawn as a mesh of GRID x GRID cells.
 *
 *  Rolling shutter: the sensor reads its rows one after another, top to bottom, over the
 *  readout time, so while the camera turns each row sees from a slightly different direction
 *  (straight lines lean, and shake makes the picture wobble like jelly). The frame's rotation
 *  (from the path smoother) is the camera's at the middle row; a row read a fraction a of a
 *  frame interval later was seen by the camera turned on by a times the per-frame rotation
 *  rate w. Its camera-to-world orientation is Q exp(-a w), so its correction is exp(a w) * R,
 *  where R is the frame's correction. Which input row an output pixel comes from depends on
 *  that row's own correction, so each mesh vertex solves for it by iterating.
 */
public class ElsWarp {
    public static final int GRID = 16;
    // keep the crop this many input pixels inside the frame, so bilinear filtering never reads
    // past the edge
    private static final double EDGE_MARGIN = 1.0;

    private final int inputWidth, inputHeight;
    private final double focal; // focal length in input pixels
    private final double cx, cy;
    private final double cropWidth, cropHeight;
    private final double cropZoom;
    private double readoutFraction = 0.0; // readout time / frame interval; 0 = no rolling-shutter correction

    /**
     * @param inputWidth     Size of the frames the camera writes.
     * @param inputHeight    Size of the frames the camera writes.
     * @param focalNorm      Focal length divided by the image width (about 0.65 for a 75 degree
     *                       wide lens). Only needs to be roughly right: the correction is
     *                       measured and applied with the same value, so errors mostly cancel.
     * @param cropZoom       How much smaller the recorded view is than the input (at least 1).
     */
    public ElsWarp(int inputWidth, int inputHeight, double focalNorm, double cropZoom) {
        if( inputWidth <= 0 || inputHeight <= 0 )
            throw new IllegalArgumentException("bad input size");
        this.inputWidth = inputWidth;
        this.inputHeight = inputHeight;
        this.focal = focalNorm * inputWidth;
        this.cx = 0.5 * inputWidth;
        this.cy = 0.5 * inputHeight;
        this.cropZoom = Math.max(1.0, cropZoom);
        this.cropWidth = inputWidth / this.cropZoom;
        this.cropHeight = inputHeight / this.cropZoom;
    }

    public double getCropZoom() {
        return cropZoom;
    }

    /** Focal length in input pixels. */
    public double getFocal() {
        return focal;
    }

    /**
     * @param fraction The sensor's readout time (first row to last row) divided by the time
     *                 between frames, or 0 for no rolling-shutter correction.
     */
    public void setReadoutFraction(double fraction) {
        this.readoutFraction = Math.max(0.0, Math.min(1.0, fraction));
    }

    public double getReadoutFraction() {
        return readoutFraction;
    }

    /** Half the recorded view's width, as the tangent of the angle from its centre. */
    public double viewTanX() {
        return 0.5 * cropWidth / focal;
    }

    /** Half the recorded view's height, as the tangent of the angle from its centre. */
    public double viewTanY() {
        return 0.5 * cropHeight / focal;
    }

    /**
     * Where the output pixel at (u, v) comes from, allowing for the rolling shutter.
     * @param rotation The frame's correction, a quaternion (virtual rays to real rays at the
     *                 middle row).
     * @param matrix   The same as a matrix (ElsMath.toMatrix(rotation)), passed in for speed.
     * @param rate     The camera's rotation per frame, as a rotation vector of the frame-to-frame
     *                 motion (see ElsPathSmoother.getLastRate()).
     * @param out      Receives x, y.
     * @return false if the point is behind the camera (only for absurd rotations).
     */
    public boolean mapToInput(double[] rotation, double[] matrix, double[] rate, double u, double v, double[] out) {
        if( !mapToInput(matrix, u, v, out) )
            return false;
        if( readoutFraction <= 0.0 || rate == null || (rate[0] == 0.0 && rate[1] == 0.0 && rate[2] == 0.0) )
            return true;
        // the row depends on the row's correction, which depends on the row: two rounds settle it
        // (the rows move by a small fraction of the image per round)
        for(int round = 0; round < 2; round++) {
            double a = (out[1] / inputHeight - 0.5) * readoutFraction;
            double[] row = ElsMath.mul(ElsMath.fromRotationVector(a * rate[0], a * rate[1], a * rate[2]), rotation);
            if( !mapToInput(ElsMath.toMatrix(row), u, v, out) )
                return false;
        }
        return true;
    }

    /**
     * Where the output pixel at (u, v) comes from in the input, in input pixels.
     * @param rotation Row-major matrix of the rotation that takes virtual camera rays to real
     *                 camera rays (see ElsPathSmoother.correction()).
     * @param out      Receives x, y.
     * @return false if the point is behind the camera (only for absurd rotations).
     */
    public boolean mapToInput(double[] rotation, double u, double v, double[] out) {
        // the point in the virtual camera's image (y down)
        double px = cx + (u - 0.5) * cropWidth;
        double py = cy + (0.5 - v) * cropHeight;
        double rx = (px - cx) / focal;
        double ry = (py - cy) / focal;
        double[] m = rotation;
        double x = m[0] * rx + m[1] * ry + m[2];
        double y = m[3] * rx + m[4] * ry + m[5];
        double z = m[6] * rx + m[7] * ry + m[8];
        if( z < 1.0e-6 )
            return false;
        out[0] = cx + focal * x / z;
        out[1] = cy + focal * y / z;
        return true;
    }

    /**
     * Fills texCoords with the stored-frame texture coordinates (s, t) of the
     * (GRID + 1) x (GRID + 1) mesh vertices, row by row from v = 0 (bottom) up, each row from
     * u = 0 to 1.
     * @param rotation Quaternion: virtual camera rays to real camera rays.
     */
    public void meshTexCoords(double[] rotation, float[] texCoords) {
        meshTexCoords(rotation, null, texCoords);
    }

    /** As meshTexCoords(rotation, texCoords), with the rolling-shutter correction for this rate
     *  of rotation (see mapToInput(rotation, matrix, rate, ...)); null for none.
     */
    public void meshTexCoords(double[] rotation, double[] rate, float[] texCoords) {
        double[] m = ElsMath.toMatrix(rotation);
        double[] p = new double[2];
        int i = 0;
        for(int row = 0; row <= GRID; row++) {
            double v = row / (double)GRID;
            for(int col = 0; col <= GRID; col++) {
                double u = col / (double)GRID;
                if( !mapToInput(rotation, m, rate, u, v, p) ) {
                    // can't happen for rotations that fit(); fall back to no correction
                    p[0] = cx + (u - 0.5) * cropWidth;
                    p[1] = cy + (0.5 - v) * cropHeight;
                }
                // fitFraction() keeps the outline inside; this only matters if even no
                // correction doesn't fit (rolling shutter in a violent shake)
                p[0] = Math.max(EDGE_MARGIN, Math.min(inputWidth - EDGE_MARGIN, p[0]));
                p[1] = Math.max(EDGE_MARGIN, Math.min(inputHeight - EDGE_MARGIN, p[1]));
                texCoords[i++] = (float)(p[0] / inputWidth);
                texCoords[i++] = (float)(1.0 - p[1] / inputHeight);
            }
        }
    }

    /** The clip-space positions (x, y from -1 to 1) of the mesh vertices, in the same order as
     *  meshTexCoords().
     */
    public static float[] meshPositions() {
        float[] positions = new float[(GRID + 1) * (GRID + 1) * 2];
        int i = 0;
        for(int row = 0; row <= GRID; row++) {
            for(int col = 0; col <= GRID; col++) {
                positions[i++] = -1.0f + 2.0f * col / GRID;
                positions[i++] = -1.0f + 2.0f * row / GRID;
            }
        }
        return positions;
    }

    /** Triangle indices for the mesh (two triangles per cell). */
    public static short[] meshIndices() {
        short[] indices = new short[GRID * GRID * 6];
        int i = 0;
        for(int row = 0; row < GRID; row++) {
            for(int col = 0; col < GRID; col++) {
                int a = row * (GRID + 1) + col;
                int b = a + 1;
                int c = a + GRID + 1;
                int d = c + 1;
                indices[i++] = (short)a;
                indices[i++] = (short)b;
                indices[i++] = (short)c;
                indices[i++] = (short)b;
                indices[i++] = (short)d;
                indices[i++] = (short)c;
            }
        }
        return indices;
    }

    // points of the output's outline checked by fits(): corners and edge midpoints
    private static final double[] OUTLINE_U = {0.0, 1.0, 0.0, 1.0, 0.5, 0.5, 0.0, 1.0};
    private static final double[] OUTLINE_V = {0.0, 0.0, 1.0, 1.0, 0.0, 1.0, 0.5, 0.5};

    /** Whether the whole output stays inside the input with this correction. With one rotation
     *  the output's outline maps to a convex quadrilateral, so its corners are enough; the
     *  rolling-shutter correction bends the sides slightly, so their midpoints are checked too.
     */
    public boolean fits(double[] rotation) {
        return fits(rotation, null);
    }

    /** As fits(rotation), with the rolling-shutter correction for this rate (null for none). */
    public boolean fits(double[] rotation, double[] rate) {
        double[] m = ElsMath.toMatrix(rotation);
        double[] p = new double[2];
        int points = rate == null || readoutFraction <= 0.0 ? 4 : OUTLINE_U.length;
        for(int i = 0; i < points; i++) {
            if( !mapToInput(rotation, m, rate, OUTLINE_U[i], OUTLINE_V[i], p) )
                return false;
            if( p[0] < EDGE_MARGIN || p[0] > inputWidth - EDGE_MARGIN || p[1] < EDGE_MARGIN || p[1] > inputHeight - EDGE_MARGIN )
                return false;
        }
        return true;
    }

    /** The largest fraction t in [0, 1] such that ElsMath.scale(rotation, t) fits(). */
    public double fitFraction(double[] rotation) {
        return fitFraction(rotation, null);
    }

    /** The largest fraction t in [0, 1] such that ElsMath.scale(rotation, t) fits(.., rate):
     *  the rolling-shutter correction is always kept whole, as scaling it would leave wobble.
     */
    public double fitFraction(double[] rotation, double[] rate) {
        if( fits(rotation, rate) )
            return 1.0;
        if( !fits(ElsMath.identity(), rate) )
            return 0.0; // no margin at all
        double lo = 0.0, hi = 1.0;
        for(int i = 0; i < 14; i++) {
            double mid = 0.5 * (lo + hi);
            if( fits(ElsMath.scale(rotation, mid), rate) )
                lo = mid;
            else
                hi = mid;
        }
        return lo;
    }

    /** The largest roll (rotation about the view axis, radians) that fits on its own. */
    public double maxRoll() {
        double lo = 0.0, hi = Math.toRadians(45.0);
        for(int i = 0; i < 20; i++) {
            double mid = 0.5 * (lo + hi);
            if( fits(ElsMath.fromRotationVector(0.0, 0.0, mid)) )
                lo = mid;
            else
                hi = mid;
        }
        return lo;
    }
}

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
 *  The output is drawn as a mesh of GRID x GRID cells. For now every vertex uses the same
 *  rotation (one per frame); the rolling-shutter stage will give each row of the mesh its own.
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
        double[] m = ElsMath.toMatrix(rotation);
        double[] p = new double[2];
        int i = 0;
        for(int row = 0; row <= GRID; row++) {
            double v = row / (double)GRID;
            for(int col = 0; col <= GRID; col++) {
                double u = col / (double)GRID;
                if( !mapToInput(m, u, v, p) ) {
                    // can't happen for rotations that fit(); fall back to no correction
                    p[0] = cx + (u - 0.5) * cropWidth;
                    p[1] = cy + (0.5 - v) * cropHeight;
                }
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

    /** Whether the whole output stays inside the input with this correction. The output's
     *  outline maps to a convex quadrilateral, so checking its corners is enough.
     */
    public boolean fits(double[] rotation) {
        double[] m = ElsMath.toMatrix(rotation);
        double[] p = new double[2];
        for(int corner = 0; corner < 4; corner++) {
            double u = (corner & 1);
            double v = (corner >> 1);
            if( !mapToInput(m, u, v, p) )
                return false;
            if( p[0] < EDGE_MARGIN || p[0] > inputWidth - EDGE_MARGIN || p[1] < EDGE_MARGIN || p[1] > inputHeight - EDGE_MARGIN )
                return false;
        }
        return true;
    }

    /** The largest fraction t in [0, 1] such that ElsMath.scale(rotation, t) fits(). */
    public double fitFraction(double[] rotation) {
        if( fits(rotation) )
            return 1.0;
        if( !fits(ElsMath.identity()) )
            return 0.0; // no margin at all
        double lo = 0.0, hi = 1.0;
        for(int i = 0; i < 14; i++) {
            double mid = 0.5 * (lo + hi);
            if( fits(ElsMath.scale(rotation, mid)) )
                lo = mid;
            else
                hi = mid;
        }
        return lo;
    }
}

package net.sourceforge.opencamera.cameracontroller;

/** ELS: small rotation maths used by the stabilizer. Plain Java (no Android classes) so it can be
 *  unit tested on a PC.
 *
 *  Camera coordinates follow the image: x to the right, y down, z forward (out of the lens).
 *  Rotations are unit quaternions stored as double[4] {w, x, y, z}. A rotation vector is the axis
 *  times the angle in radians.
 */
public final class ElsMath {
    private ElsMath() {
    }

    public static double[] identity() {
        return new double[]{1.0, 0.0, 0.0, 0.0};
    }

    /** Returns a * b (apply b first, then a). */
    public static double[] mul(double[] a, double[] b) {
        return new double[]{
                a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
                a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
                a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
                a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0]};
    }

    /** The inverse of a unit quaternion. */
    public static double[] conj(double[] q) {
        return new double[]{q[0], -q[1], -q[2], -q[3]};
    }

    public static double[] normalize(double[] q) {
        double n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
        if( n < 1.0e-12 )
            return identity();
        // keep w >= 0 so the same rotation always has the same representation
        double s = q[0] < 0.0 ? -1.0 / n : 1.0 / n;
        return new double[]{q[0] * s, q[1] * s, q[2] * s, q[3] * s};
    }

    public static double[] fromRotationVector(double x, double y, double z) {
        double angle = Math.sqrt(x * x + y * y + z * z);
        if( angle < 1.0e-12 )
            return normalize(new double[]{1.0, 0.5 * x, 0.5 * y, 0.5 * z});
        double s = Math.sin(0.5 * angle) / angle;
        return new double[]{Math.cos(0.5 * angle), x * s, y * s, z * s};
    }

    /** The rotation vector (axis * angle) of q, with the angle in [0, pi]. */
    public static double[] toRotationVector(double[] q) {
        double w = q[0], x = q[1], y = q[2], z = q[3];
        if( w < 0.0 ) {
            w = -w;
            x = -x;
            y = -y;
            z = -z;
        }
        double s = Math.sqrt(x * x + y * y + z * z);
        if( s < 1.0e-12 )
            return new double[]{2.0 * x, 2.0 * y, 2.0 * z};
        double angle = 2.0 * Math.atan2(s, w);
        double k = angle / s;
        return new double[]{x * k, y * k, z * k};
    }

    /** The rotation angle of q in radians. */
    public static double angle(double[] q) {
        double[] v = toRotationVector(q);
        return Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
    }

    /** Row-major 3x3 rotation matrix of a unit quaternion. */
    public static double[] toMatrix(double[] q) {
        double w = q[0], x = q[1], y = q[2], z = q[3];
        return new double[]{
                1.0 - 2.0 * (y * y + z * z), 2.0 * (x * y - w * z), 2.0 * (x * z + w * y),
                2.0 * (x * y + w * z), 1.0 - 2.0 * (x * x + z * z), 2.0 * (y * z - w * x),
                2.0 * (x * z - w * y), 2.0 * (y * z + w * x), 1.0 - 2.0 * (x * x + y * y)};
    }

    /** Unit quaternion of a row-major 3x3 rotation matrix. */
    public static double[] fromMatrix(double[] m) {
        double trace = m[0] + m[4] + m[8];
        double w, x, y, z;
        if( trace > 0.0 ) {
            double s = 0.5 / Math.sqrt(trace + 1.0);
            w = 0.25 / s;
            x = (m[7] - m[5]) * s;
            y = (m[2] - m[6]) * s;
            z = (m[3] - m[1]) * s;
        }
        else if( m[0] > m[4] && m[0] > m[8] ) {
            double s = 2.0 * Math.sqrt(1.0 + m[0] - m[4] - m[8]);
            w = (m[7] - m[5]) / s;
            x = 0.25 * s;
            y = (m[1] + m[3]) / s;
            z = (m[2] + m[6]) / s;
        }
        else if( m[4] > m[8] ) {
            double s = 2.0 * Math.sqrt(1.0 + m[4] - m[0] - m[8]);
            w = (m[2] - m[6]) / s;
            x = (m[1] + m[3]) / s;
            y = 0.25 * s;
            z = (m[5] + m[7]) / s;
        }
        else {
            double s = 2.0 * Math.sqrt(1.0 + m[8] - m[0] - m[4]);
            w = (m[3] - m[1]) / s;
            x = (m[2] + m[6]) / s;
            y = (m[5] + m[7]) / s;
            z = 0.25 * s;
        }
        return normalize(new double[]{w, x, y, z});
    }

    /** Rotates the vector v (length 3) by the row-major matrix m. */
    public static double[] apply(double[] m, double[] v) {
        return new double[]{
                m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
                m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
                m[6] * v[0] + m[7] * v[1] + m[8] * v[2]};
    }

    /** The rotation by fraction t of q (t = 0 gives identity, t = 1 gives q). */
    public static double[] scale(double[] q, double t) {
        double[] v = toRotationVector(q);
        return fromRotationVector(v[0] * t, v[1] * t, v[2] * t);
    }

    /**
     * TRIAD: the rotation R with b1 = R a1 exactly and b2 as close to R a2 as possible. The inputs
     * are unit vectors; returns null if either pair is (nearly) parallel.
     */
    public static double[] triad(double[] a1, double[] a2, double[] b1, double[] b2) {
        double[] ta = frame(a1, a2);
        double[] tb = frame(b1, b2);
        if( ta == null || tb == null )
            return null;
        // R = Tb * Ta^T, where the columns of T are the frame's axes; ta and tb hold the axes as rows
        double[] r = new double[9];
        for(int i = 0; i < 3; i++) {
            for(int j = 0; j < 3; j++) {
                r[i * 3 + j] = tb[i] * ta[j] + tb[3 + i] * ta[3 + j] + tb[6 + i] * ta[6 + j];
            }
        }
        return fromMatrix(r);
    }

    /** An orthonormal frame (three axes stored one after the other) from two unit vectors. */
    private static double[] frame(double[] v1, double[] v2) {
        double cx = v1[1] * v2[2] - v1[2] * v2[1];
        double cy = v1[2] * v2[0] - v1[0] * v2[2];
        double cz = v1[0] * v2[1] - v1[1] * v2[0];
        double n = Math.sqrt(cx * cx + cy * cy + cz * cz);
        if( n < 1.0e-9 )
            return null;
        cx /= n;
        cy /= n;
        cz /= n;
        double ex = cy * v1[2] - cz * v1[1];
        double ey = cz * v1[0] - cx * v1[2];
        double ez = cx * v1[1] - cy * v1[0];
        return new double[]{v1[0], v1[1], v1[2], cx, cy, cz, ex, ey, ez};
    }

    /** Solves the symmetric 3x3 system a x = b (a row-major). Returns null if a is singular. */
    public static double[] solve3(double[] a, double[] b) {
        double c00 = a[4] * a[8] - a[5] * a[7];
        double c01 = a[5] * a[6] - a[3] * a[8];
        double c02 = a[3] * a[7] - a[4] * a[6];
        double det = a[0] * c00 + a[1] * c01 + a[2] * c02;
        if( Math.abs(det) < 1.0e-18 )
            return null;
        double c10 = a[2] * a[7] - a[1] * a[8];
        double c11 = a[0] * a[8] - a[2] * a[6];
        double c12 = a[1] * a[6] - a[0] * a[7];
        double c20 = a[1] * a[5] - a[2] * a[4];
        double c21 = a[2] * a[3] - a[0] * a[5];
        double c22 = a[0] * a[4] - a[1] * a[3];
        double inv = 1.0 / det;
        return new double[]{
                (c00 * b[0] + c10 * b[1] + c20 * b[2]) * inv,
                (c01 * b[0] + c11 * b[1] + c21 * b[2]) * inv,
                (c02 * b[0] + c12 * b[1] + c22 * b[2]) * inv};
    }
}

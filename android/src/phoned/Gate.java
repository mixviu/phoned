// Gate: a noise gate on the desk mic before it goes into the call.
//
// In CALL_REDIRECT mode Android's echo canceller is out of the path, so the
// little of the caller's voice that leaks from the headphones into the desk
// mic goes straight back to them as an echo, along with the mic's hiss.
// Measured on a live call: speech -15..-25 dBFS, hiss about -53, headphone
// leak -42..-48. Swept over recordings of both (talking; silent while the
// caller talked): -33/-39 leaves speech untouched (-23.3 -> -23.4 dBFS) and
// holds the leak down, where -38 still opened on it 12% of the time.
// So: full level while the chunk is above OPEN, and after
// HOLD of quieter chunks, ease down to CLOSED_GAIN (-24 dB, not silence,
// so the far end doesn't hear the line die between words).
package phoned;

final class Gate {
    final double OPEN, CLOSE;

    Gate() {
        this(-33, -39);
    }

    Gate(double openDb, double closeDb) {
        OPEN = 32768 * Math.pow(10, openDb / 20.0);
        CLOSE = 32768 * Math.pow(10, closeDb / 20.0);
    }
    static final double CLOSED_GAIN = Math.pow(10, -24 / 20.0);
    static final int HOLD_CHUNKS = 15;                              // 300 ms of 20 ms chunks

    boolean open = false;
    int hold = 0;
    double gain = CLOSED_GAIN;
    long opened = 0;

    /** Gate one chunk of s16le mono in place. */
    void apply(byte[] b) {
        int n = b.length / 2;
        if (n == 0) return;
        double sumSq = 0;
        for (int i = 0; i < n; i++) {
            int s = (short) ((b[2 * i] & 0xff) | (b[2 * i + 1] << 8));
            sumSq += (double) s * s;
        }
        double rms = Math.sqrt(sumSq / n);
        if (rms >= OPEN) {
            if (!open) opened++;
            open = true;
            hold = HOLD_CHUNKS;
        } else if (open && rms < CLOSE) {
            if (--hold <= 0) open = false;
        } else if (open) {
            hold = HOLD_CHUNKS;
        }
        double target = open ? 1.0 : CLOSED_GAIN;
        // Ramp across the chunk so a gain change never clicks.
        double start = gain;
        for (int i = 0; i < n; i++) {
            double g = start + (target - start) * (i + 1) / n;
            int s = (short) ((b[2 * i] & 0xff) | (b[2 * i + 1] << 8));
            int v = (int) Math.round(s * g);
            b[2 * i] = (byte) v;
            b[2 * i + 1] = (byte) (v >> 8);
        }
        gain = target;
    }
}

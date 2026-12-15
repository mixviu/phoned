// CallStats: what the call mic did, for judging quality against the far
// end's verdict. Logged every 30 s and at call end:
//   level  - loudest 1 s RMS and the peak, in dBFS, of the audio sent;
//   clipped - samples at or near full scale (distortion at the source);
//   drift  - 20 ms chunks dropped because the desk mic ran ahead of the
//            phone (clock drift; each one is a possible tiny click);
//   starved - 50 ms waits with nothing from the desk while in a call
//            (the desk side ran late: a gap the far end hears as silence);
//   underruns - AudioTrack underruns reported by Android (the modem side
//            asked for audio we didn't have in time).
package phoned;

import android.media.AudioTrack;

final class CallStats {
    static final int RATE = 48000;
    static final int CLIP = 32000;

    // Whole call.
    long drift, starved, clipped, samples;
    double peak;
    int underrunBase = -1;
    // Current 1 s block and 30 s window.
    double blockSumSq;
    int blockN;
    double windowLoudest, windowPeak;
    long windowClipped;

    synchronized void dropped() {
        drift++;
    }

    synchronized void reset(AudioTrack t) {
        drift = starved = clipped = samples = 0;
        peak = 0;
        blockSumSq = 0;
        blockN = 0;
        windowLoudest = windowPeak = 0;
        windowClipped = 0;
        underrunBase = underruns(t, 0);
    }

    synchronized void starve() {
        starved++;
    }

    synchronized void add(byte[] b) {
        for (int i = 0; i + 1 < b.length; i += 2) {
            int s = (short) ((b[i] & 0xff) | (b[i + 1] << 8));
            int a = Math.abs(s);
            if (a > windowPeak) windowPeak = a;
            if (a > peak) peak = a;
            if (a >= CLIP) { clipped++; windowClipped++; }
            blockSumSq += (double) s * s;
            if (++blockN == RATE) {
                double rms = Math.sqrt(blockSumSq / blockN);
                if (rms > windowLoudest) windowLoudest = rms;
                blockSumSq = 0;
                blockN = 0;
            }
        }
        samples += b.length / 2;
    }

    static String db(double v) {
        if (v <= 0) return "-inf";
        return String.format(java.util.Locale.ROOT, "%.1f", 20 * Math.log10(v / 32768.0));
    }

    static int underruns(AudioTrack t, int dflt) {
        try {
            return t == null ? dflt : t.getUnderrunCount();
        } catch (Throwable e) {
            return dflt;
        }
    }

    /** The 30 s line; starts a new window. */
    synchronized String window(AudioTrack t) {
        String s = "level loudest " + db(windowLoudest) + " dBFS rms, peak " + db(windowPeak)
                + " dBFS, clipped " + windowClipped + "; " + totals(t);
        windowLoudest = windowPeak = 0;
        windowClipped = 0;
        return s;
    }

    synchronized String totals(AudioTrack t) {
        int u = underruns(t, underrunBase);
        return "drift drops " + drift + ", starved " + starved + ", underruns "
                + (underrunBase < 0 ? "?" : Integer.toString(u - underrunBase))
                + ", clipped total " + clipped + ", peak " + db(peak) + " dBFS";
    }
}

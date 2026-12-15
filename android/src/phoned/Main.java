// phoned: the phone-side agent. First job: put desk audio into the outgoing
// side of a phone call ("call mic").
//
// Lab prototype. Runs on the phone as the adb shell user, the way scrcpy's
// server does (no root, no installed app):
//   adb push phoned.jar /data/local/tmp/
//   adb shell CLASSPATH=/data/local/tmp/phoned.jar app_process / phoned.Main probe
//   adb shell CLASSPATH=/data/local/tmp/phoned.jar app_process / phoned.Main tone [secs] [--redirect]
//   parec ... | adb shell -T CLASSPATH=/data/local/tmp/phoned.jar app_process / phoned.Main stdin [--redirect]
//   parec ... | adb shell -T ... phoned.Main watch [--redirect] [--beep]
//     watch stays running and hooks stdin into each call as it connects;
//     --beep plays a short 880 Hz beep to the caller when it hooks in.
//     --no-gate sends the desk mic ungated (see Gate.java).
//   adb shell ... phoned.Main serve          the Bus agent (Agent.java)
//   adb shell ... phoned.Main exec ID [JSON] run one action and print the result
//
// It uses Android's call-audio interception system API (Android 13+):
// AudioManager.isPstnCallAudioInterceptable() and
// getCallUplinkInjectionAudioTrack(), which need CALL_AUDIO_INTERCEPTION. The
// shell user holds that permission on a Pixel 9 Pro XL (Android 17).
// --redirect first switches the audio mode to MODE_CALL_REDIRECT, which
// should hand the call's audio paths to us (phone mic and earpiece off). The
// mode is tied to this process and Android drops it when the process exits.
//
// stdin format: raw PCM, signed 16-bit little endian, 48000 Hz, mono.
// Log lines go to stderr and to `adb logcat -s phoned`.
package phoned;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Looper;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

public final class Main {
    static final int RATE = 48000;
    static final String PKG = "com.android.shell";

    static void log(String s) {
        System.err.println("phoned: " + s);
        System.err.flush();
        android.util.Log.i("phoned", s);
    }

    static Context systemContext() throws Exception {
        Looper.prepareMainLooper();
        Class<?> at = Class.forName("android.app.ActivityThread");
        Constructor<?> c = at.getDeclaredConstructor();
        c.setAccessible(true);
        Object thread = c.newInstance();
        Field cur = at.getDeclaredField("sCurrentActivityThread");
        cur.setAccessible(true);
        cur.set(null, thread);
        Field sys = at.getDeclaredField("mSystemThread");
        sys.setAccessible(true);
        sys.setBoolean(thread, true);
        Method gsc = at.getDeclaredMethod("getSystemContext");
        Context base = (Context) gsc.invoke(thread);
        badge(base);
        telephonyInit();
        return base;
    }

    // An app process gets its telephony service registry from
    // ActivityThread's startup; a bare app_process never does, so SmsManager
    // and friends hit a null TelephonyServiceManager. Do what startup does.
    static void telephonyInit() {
        try {
            Class<?> tsm = Class.forName("android.os.TelephonyServiceManager");
            Constructor<?> k = tsm.getDeclaredConstructor();
            k.setAccessible(true);
            Class<?> tfi = Class.forName("android.telephony.TelephonyFrameworkInitializer");
            Method set = tfi.getDeclaredMethod("setTelephonyServiceManager", tsm);
            set.setAccessible(true);
            set.invoke(null, k.newInstance());
        } catch (Throwable t) {
            log("telephony init: " + t);
        }
    }

    // System managers (clipboard, location, SMS...) take their caller identity
    // from the context they are created on. The system context says package
    // "android", which uid 2000 doesn't own, so re-badge it as the shell
    // package before any manager is made.
    static void badge(Context base) {
        AttributionSource as = new AttributionSource.Builder(2000).setPackageName(PKG).build();
        for (String f : new String[]{"mBasePackageName", "mOpPackageName"}) {
            try {
                Field fl = base.getClass().getDeclaredField(f);
                fl.setAccessible(true);
                fl.set(base, PKG);
            } catch (Throwable ignored) {
            }
        }
        try {
            Field fl = base.getClass().getDeclaredField("mAttributionSource");
            fl.setAccessible(true);
            fl.set(base, as);
        } catch (Throwable e) {
            log("could not re-badge the system context: " + e);
        }
    }

    static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) { super(base); }
        @Override public String getPackageName() { return PKG; }
        @Override public String getOpPackageName() { return PKG; }
        @Override public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(2000).setPackageName(PKG).build();
        }
        @Override public Context getApplicationContext() { return this; }
    }

    static Context CTX;

    static AudioManager audioManager() throws Exception {
        Context ctx = new ShellContext(systemContext());
        CTX = ctx;
        try {
            Constructor<AudioManager> c = AudioManager.class.getDeclaredConstructor(Context.class);
            c.setAccessible(true);
            return c.newInstance(ctx);
        } catch (Exception e) {
            log("AudioManager(Context) failed (" + e + "), using getSystemService");
            return (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        }
    }

    static boolean interceptable(AudioManager am) throws Exception {
        Method m = AudioManager.class.getMethod("isPstnCallAudioInterceptable");
        return (Boolean) m.invoke(am);
    }

    static AudioTrack uplinkTrack(AudioManager am) throws Exception {
        AudioFormat fmt = new AudioFormat.Builder()
                .setSampleRate(RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build();
        Method m = AudioManager.class.getMethod("getCallUplinkInjectionAudioTrack", AudioFormat.class);
        return (AudioTrack) m.invoke(am, fmt);
    }

    static int redirectMode() {
        try {
            return AudioManager.class.getField("MODE_CALL_REDIRECT").getInt(null);
        } catch (Exception e) {
            return 5;
        }
    }

    static String modeName(int m) {
        switch (m) {
            case 0: return "NORMAL";
            case 1: return "RINGTONE";
            case 2: return "IN_CALL";
            case 3: return "IN_COMMUNICATION";
            case 4: return "CALL_SCREENING";
            case 5: return "CALL_REDIRECT";
            case 6: return "COMMUNICATION_REDIRECT";
            default: return "mode " + m;
        }
    }

    static void probe(AudioManager am) throws Exception {
        log("mode=" + modeName(am.getMode()));
        try {
            log("isPstnCallAudioInterceptable=" + interceptable(am));
        } catch (java.lang.reflect.InvocationTargetException e) {
            log("isPstnCallAudioInterceptable threw " + e.getCause());
        }
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_ALL)) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_TELEPHONY) {
                log("device TELEPHONY id=" + d.getId() + " sink=" + d.isSink() + " source=" + d.isSource());
            }
        }
    }

    static void maybeRedirect(AudioManager am, boolean redirect) {
        if (!redirect) return;
        int before = am.getMode();
        am.setMode(redirectMode());
        log("setMode CALL_REDIRECT: " + modeName(before) + " -> " + modeName(am.getMode()));
    }

    static AudioTrack openTrack(AudioManager am) throws Exception {
        try {
            AudioTrack t = uplinkTrack(am);
            log("uplink track open: state=" + t.getState() + " rate=" + t.getSampleRate()
                    + " buffer=" + t.getBufferSizeInFrames() + " frames");
            return t;
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw new RuntimeException("getCallUplinkInjectionAudioTrack threw " + e.getCause(), e.getCause());
        }
    }

    static void tone(AudioManager am, int secs, boolean redirect) throws Exception {
        probe(am);
        maybeRedirect(am, redirect);
        AudioTrack t = openTrack(am);
        t.play();
        short[] buf = new short[RATE / 50];
        long n = 0;
        long total = (long) RATE * secs;
        while (n < total) {
            for (int i = 0; i < buf.length; i++, n++) {
                // 440 Hz, beeping on and off every half second, about -12 dBFS.
                boolean on = (n / (RATE / 2)) % 2 == 0;
                buf[i] = on ? (short) (8000 * Math.sin(2 * Math.PI * 440 * n / RATE)) : 0;
            }
            t.write(buf, 0, buf.length);
        }
        t.stop();
        t.release();
        log("tone done");
    }

    static void stdin(AudioManager am, boolean redirect) throws Exception {
        probe(am);
        maybeRedirect(am, redirect);
        AudioTrack t = openTrack(am);
        t.play();
        InputStream in = System.in;
        byte[] buf = new byte[RATE / 50 * 2];
        long bytes = 0;
        int r;
        while ((r = in.read(buf)) > 0) {
            int off = 0;
            while (off < r) {
                int w = t.write(buf, off, r - off);
                if (w < 0) throw new RuntimeException("AudioTrack.write " + w);
                off += w;
            }
            bytes += r;
            if (bytes % (RATE * 2 * 10) < r) log("streamed " + (bytes / (RATE * 2)) + " s");
        }
        t.stop();
        t.release();
        log("stdin closed after " + (bytes / (RATE * 2)) + " s");
    }

    // ---- watch: stay running, hook stdin into every call as it connects ----

    // Telephony call state (0 idle, 1 ringing, 2 offhook), or -1 if we can't
    // read it. Android 17 logs "skip global setMode for sessionPerCall", so the
    // global audio mode may not say IN_CALL; this is the second opinion.
    static int callState() {
        try {
            Object tm = CTX.getSystemService(Context.TELEPHONY_SERVICE);
            return (Integer) tm.getClass().getMethod("getCallState").invoke(tm);
        } catch (Throwable e) {
            return -1;
        }
    }

    // The telephony call state when it is readable; the audio mode only as a
    // fallback, since it lingers in IN_CALL for a moment while a call tears
    // down (seen: a 0.4 s re-hook right after hang-up).
    static boolean inCall(AudioManager am) {
        int cs = callState();
        if (cs >= 0) return cs == 2;
        int m = am.getMode();
        return m == 2 || m == 4 || m == 5;
    }

    static void beep(AudioTrack t) {
        short[] buf = new short[RATE / 50];
        long total = RATE * 3 / 2;
        for (long n = 0; n < total; ) {
            for (int i = 0; i < buf.length; i++, n++) {
                boolean on = (n / (RATE / 4)) % 2 == 0;
                buf[i] = on ? (short) (8000 * Math.sin(2 * Math.PI * 880 * n / RATE)) : 0;
            }
            t.write(buf, 0, buf.length);
        }
    }

    static void watch(AudioManager am, boolean redirect, boolean withBeep, boolean useGate) throws Exception {
        probe(am);
        log("callState=" + callState() + " (-1 = unreadable); watching for calls");
        // Reader thread: always drain stdin (so parec never stalls) into a
        // short queue; drop the oldest chunk when full, so latency can't creep
        // past ~200 ms from clock drift between the iD4 and the modem.
        final java.util.concurrent.ArrayBlockingQueue<byte[]> q =
                new java.util.concurrent.ArrayBlockingQueue<>(10);
        final boolean[] eof = {false};
        final CallStats stats = new CallStats();
        Gate gate = null;
        Thread reader = new Thread(() -> {
            try {
                InputStream in = System.in;
                int chunk = RATE / 50 * 2;
                while (true) {
                    byte[] b = new byte[chunk];
                    int off = 0;
                    while (off < chunk) {
                        int r = in.read(b, off, chunk - off);
                        if (r < 0) { eof[0] = true; return; }
                        off += r;
                    }
                    while (!q.offer(b)) {
                        q.poll();
                        stats.dropped();
                    }
                }
            } catch (Exception e) {
                log("stdin reader: " + e);
                eof[0] = true;
            }
        });
        reader.setDaemon(true);
        reader.start();

        AudioTrack t = null;
        long callBytes = 0;
        long lastCheck = 0;
        long lastFail = 0;
        while (!eof[0]) {
            long now = System.currentTimeMillis();
            if (now - lastCheck >= 250) {
                lastCheck = now;
                // Once we have switched to CALL_REDIRECT ourselves, the mode
                // says "call" for as long as we hold it, so only the
                // telephony call state can say the call has ended.
                boolean call = (t != null && redirect && callState() >= 0) ? callState() == 2 : inCall(am);
                if (call && t == null && now - lastFail >= 2000) {
                    log("call up: mode=" + modeName(am.getMode()) + " callState=" + callState());
                    try {
                        maybeRedirect(am, redirect);
                        t = openTrack(am);
                        t.play();
                        if (withBeep) beep(t);
                        q.clear();
                        stats.reset(t);
                        gate = useGate ? new Gate() : null;
                        callBytes = 0;
                        log("injecting desk audio into the call");
                    } catch (Throwable e) {
                        log("could not hook the call: " + e.getMessage());
                        lastFail = now;
                        t = null;
                    }
                } else if (!call && t != null) {
                    log("call totals: " + stats.totals(t) + (gate != null ? ", gate opened " + gate.opened + " times" : ", no gate"));
                    t.stop();
                    t.release();
                    t = null;
                    if (redirect) {
                        am.setMode(AudioManager.MODE_NORMAL);
                        log("setMode back to " + modeName(am.getMode()));
                    }
                    log("call ended after " + (callBytes / (RATE * 2)) + " s of injection");
                }
            }
            byte[] b = q.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (b == null && t != null) stats.starve();
            if (b == null || t == null) continue;
            int off = 0;
            while (off < b.length) {
                int w = t.write(b, off, b.length - off);
                if (w < 0) {
                    log("AudioTrack.write " + w + "; dropping the track");
                    t.release();
                    t = null;
                    break;
                }
                off += w;
            }
            if (t == null) continue;
            stats.add(b);
            if (gate != null) gate.apply(b);
            callBytes += b.length;
            if (callBytes % (RATE * 2 * 30) < b.length) log("injected " + (callBytes / (RATE * 2)) + " s; " + stats.window(t));
        }
        if (t != null) { t.stop(); t.release(); }
        log("stdin closed; watch ends");
    }

    public static void main(String[] args) {
        String cmd = args.length > 0 ? args[0] : "probe";
        if (cmd.equals("serve") || cmd.equals("exec")) {
            try {
                Agent agent = new Agent(audioManager());
                if (cmd.equals("serve")) agent.serve();
                else agent.execCli(args.length > 1 ? args[1] : "actions", args.length > 2 ? args[2] : null);
                System.exit(0);
            } catch (Throwable e) {
                log("FAILED: " + e);
                e.printStackTrace();
                System.exit(1);
            }
        }
        boolean redirect = false;
        boolean withBeep = false;
        boolean useGate = true;
        int secs = 10;
        for (int i = 1; i < args.length; i++) {
            if (args[i].isEmpty()) continue;
            if (args[i].equals("--redirect")) redirect = true;
            else if (args[i].equals("--beep")) withBeep = true;
            else if (args[i].equals("--no-gate")) useGate = false;
            else secs = Integer.parseInt(args[i]);
        }
        try {
            AudioManager am = audioManager();
            switch (cmd) {
                case "probe": probe(am); break;
                case "tone": tone(am, secs, redirect); break;
                case "stdin": stdin(am, redirect); break;
                case "watch": watch(am, redirect, withBeep, useGate); break;
                default: log("unknown command " + cmd); System.exit(2);
            }
            System.exit(0);
        } catch (Throwable e) {
            log("FAILED: " + e);
            e.printStackTrace();
            System.exit(1);
        }
    }
}

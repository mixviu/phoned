// Agent: the phone side of the `phone` Bus service.
//
// Serves the MixViu Bus application contract's two calls over a tiny HTTP
// server on the Android local socket "phoned" (reach it from the desk with
// `adb forward tcp:PORT localabstract:phoned`):
//   POST /actions            -> {actions: [row, ...]}
//   POST /execute {id, params} -> {ok: true, result} | {ok: false, error_code, message}
//   POST /events {since, run}  -> {run, seq, events: [...], dropped: {source: n}} (Events.java)
// The desk adapter (desk/phone.mix) turns these into phone.actions and
// phone.execute on the Bus. For testing without the server:
//   adb shell CLASSPATH=... app_process / phoned.Main exec ID '{"k":"v"}'
//
// Every action runs as the adb shell user. Actions marked "class": "intent"
// change something on the phone or in the world (a call, an SMS); the rest
// are queries.
package phoned;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.BatteryManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Agent {
    static final String SOCKET = "phoned";

    /** A failure the caller should see as {error_code, message}. */
    static final class Fail extends Exception {
        final String code;
        Fail(String code, String message) { super(message); this.code = code; }
    }

    interface Run { Object run(JSONObject p) throws Exception; }

    static final class Action {
        final String id, label, cls;
        final JSONObject schema;
        final Run run;
        Action(String id, String label, String cls, JSONObject schema, Run run) {
            this.id = id; this.label = label; this.cls = cls; this.schema = schema; this.run = run;
        }
    }

    final Map<String, Action> actions = new LinkedHashMap<>();
    final AudioManager am;
    final Context ctx;

    Agent(AudioManager am) {
        this.am = am;
        this.ctx = Main.CTX;
        register();
    }

    // ---- schema helpers: "name:type" required, "name:type?" optional ----

    static JSONObject schema(String... fields) {
        if (fields.length == 0) return null;
        try {
            JSONObject props = new JSONObject();
            JSONArray req = new JSONArray();
            for (String f : fields) {
                String[] nt = f.split(":");
                String type = nt[1];
                boolean opt = type.endsWith("?");
                if (opt) type = type.substring(0, type.length() - 1);
                props.put(nt[0], new JSONObject().put("type", type));
                if (!opt) req.put(nt[0]);
            }
            JSONObject s = new JSONObject().put("type", "object").put("properties", props)
                    .put("additionalProperties", false);
            if (req.length() > 0) s.put("required", req);
            return s;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    void add(String id, String label, String cls, JSONObject schema, Run run) {
        actions.put(id, new Action(id, label, cls, schema, run));
    }

    static String str(JSONObject p, String k) throws Fail {
        String v = p.optString(k, null);
        if (v == null || v.isEmpty()) throw new Fail("ARGUMENT", "missing " + k);
        return v;
    }

    // ---- the actions ----

    void register() {
        add("device.info", "Phone model, Android version and battery", "query", null, p -> {
            BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
            return new JSONObject()
                    .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
                    .put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT)
                    .put("battery", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
                    .put("charging", bm.isCharging());
        });

        add("call.state", "Whether a phone call is up", "query", null, p -> {
            int cs = Main.callState();
            String[] names = {"idle", "ringing", "offhook"};
            return new JSONObject().put("state", cs >= 0 && cs < 3 ? names[cs] : "unknown")
                    .put("audio_mode", Main.modeName(am.getMode()));
        });
        add("call.dial", "Place a phone call", "intent", schema("number:string"), p ->
                shell("am", "start", "-a", "android.intent.action.CALL", "-d", "tel:" + str(p, "number")));
        add("call.answer", "Answer the ringing call", "intent", null, p -> {
            telecom("acceptRingingCall");
            return "answered";
        });
        add("call.end", "Hang up the current call", "intent", null, p -> {
            Object r = telecom("endCall");
            return new JSONObject().put("ended", r);
        });

        add("clipboard.get", "Text on the phone's clipboard", "query", null, p -> {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData c = cm.getPrimaryClip();
            if (c == null || c.getItemCount() == 0) return new JSONObject().put("text", JSONObject.NULL);
            CharSequence t = c.getItemAt(0).coerceToText(ctx);
            return new JSONObject().put("text", t == null ? JSONObject.NULL : t.toString());
        });
        add("clipboard.set", "Put text on the phone's clipboard", "intent", schema("text:string"), p -> {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("phoned", p.getString("text")));
            return "set";
        });

        add("sms.list", "Recent SMS messages", "query", schema("box:string?", "limit:integer?"), p -> {
            String box = p.optString("box", "inbox");
            String uri = box.equals("all") ? "content://sms" : "content://sms/" + box;
            return Content.query(uri, new String[]{"_id", "thread_id", "address", "date", "type", "read", "body"},
                    null, "date DESC", p.optInt("limit", 20));
        });
        add("sms.send", "Send an SMS", "intent", schema("to:string", "text:string"), p -> {
            String to = str(p, "to");
            String text = str(p, "text");
            android.telephony.SmsManager sm = ctx.getSystemService(android.telephony.SmsManager.class);
            if (sm == null) sm = android.telephony.SmsManager.getDefault();
            ArrayList<String> parts = sm.divideMessage(text);
            sm.sendMultipartTextMessage(to, null, parts, null, null);
            return new JSONObject().put("to", to).put("parts", parts.size());
        });

        add("contacts.search", "Find contacts and their phone numbers", "query",
                schema("query:string?", "limit:integer?"), p -> {
            String q = p.optString("query", "");
            String where = q.isEmpty() ? null : "display_name LIKE '%" + q.replace("'", "''") + "%'";
            return Content.query("content://com.android.contacts/data/phones",
                    new String[]{"contact_id", "display_name", "data1", "data2"}, where, "display_name ASC",
                    p.optInt("limit", 50));
        });
        add("calls.list", "Recent calls from the call log", "query", schema("limit:integer?"), p ->
                Content.query("content://call_log/calls",
                        new String[]{"_id", "number", "name", "type", "date", "duration"}, null, "date DESC",
                        p.optInt("limit", 20)));

        add("notify.list", "Notifications showing on the phone", "query", null, p -> Notify.list());

        add("apps.list", "Launchable apps", "query", null, p -> {
            PackageManager pm = ctx.getPackageManager();
            JSONArray out = new JSONArray();
            for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
                if (pm.getLaunchIntentForPackage(ai.packageName) == null) continue;
                out.put(new JSONObject().put("package", ai.packageName)
                        .put("label", String.valueOf(ai.loadLabel(pm))));
            }
            return out;
        });
        add("app.launch", "Open an app by package name", "intent", schema("package:string"), p -> {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(str(p, "package"));
            if (i == null || i.getComponent() == null) throw new Fail("ARGUMENT", "no launchable app " + p.getString("package"));
            return shell("am", "start", "-n", i.getComponent().flattenToShortString());
        });
        add("url.open", "Open a URL on the phone", "intent", schema("url:string"), p ->
                shell("am", "start", "-a", "android.intent.action.VIEW", "-d", str(p, "url")));

        add("location.get", "Last known location", "query", null, p -> {
            // ILocationManager directly: LocationManager takes the package
            // name from the context's LoadedApk, which still says "android".
            Object ilm = Binder.asInterface("android.location.ILocationManager", Binder.service("location"));
            java.lang.reflect.Method get = null;
            for (java.lang.reflect.Method m : ilm.getClass().getMethods()) {
                if (m.getName().equals("getLastLocation")) get = m;
            }
            if (get == null) throw new Fail("UNAVAILABLE", "no ILocationManager.getLastLocation");
            Class<?>[] pt = get.getParameterTypes();
            Location best = null;
            for (String prov : new String[]{"fused", "gps", "network"}) {
                Object[] a = new Object[pt.length];
                for (int i = 0; i < pt.length; i++) {
                    if (i == 0) a[i] = prov;
                    else if (pt[i] == String.class && a[i - 1] != null && i == 2) a[i] = Main.PKG;
                    else if (pt[i] == String.class) a[i] = null;
                    else if (pt[i].getSimpleName().equals("LastLocationRequest")) {
                        Class<?> b = Class.forName("android.location.LastLocationRequest$Builder");
                        Object bl = b.getConstructor().newInstance();
                        a[i] = b.getMethod("build").invoke(bl);
                    }
                }
                Location l;
                try {
                    l = (Location) get.invoke(ilm, a);
                } catch (java.lang.reflect.InvocationTargetException e) {
                    if (e.getCause() instanceof IllegalArgumentException) continue;  // no such provider
                    throw e;
                }
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            if (best == null) return JSONObject.NULL;
            return new JSONObject().put("lat", best.getLatitude()).put("lon", best.getLongitude())
                    .put("accuracy_m", best.getAccuracy()).put("time", best.getTime())
                    .put("provider", best.getProvider());
        });

        add("key.press", "Press a key on the phone (Android keycode name or number, e.g. HOME, BACK, WAKEUP)",
                "input", schema("key:string"), p -> shell("input", "keyevent", str(p, "key")));
        add("text.type", "Type text into the focused field", "input", schema("text:string"), p ->
                shell("input", "text", str(p, "text").replace(" ", "%s")));

        add("binder.services", "Every Binder system service on the phone", "query", null, p -> Binder.services());
        add("binder.describe", "A Binder service's interface and its methods", "query",
                schema("service:string"), p -> Binder.describe(str(p, "service")));
        add("binder.call", "Call a method on a Binder service (simple argument types only)", "intent",
                schema("service:string", "method:string", "args:array?"), p ->
                Binder.call(str(p, "service"), str(p, "method"), p.optJSONArray("args")));
    }

    Object telecom(String method) throws Exception {
        Object tm = ctx.getSystemService(Context.TELECOM_SERVICE);
        return tm.getClass().getMethod(method).invoke(tm);
    }

    /** Run a program as the shell user; its output is the result. */
    static Object shell(String... argv) throws Exception {
        Process pr = new ProcessBuilder(argv).redirectErrorStream(true).start();
        byte[] out = readAll(pr.getInputStream());
        int rc = pr.waitFor();
        String s = new String(out, StandardCharsets.UTF_8).trim();
        if (rc != 0) throw new Fail("UNAVAILABLE", argv[0] + " exited " + rc + ": " + s);
        return new JSONObject().put("output", s);
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) > 0) b.write(buf, 0, r);
        return b.toByteArray();
    }

    // ---- the contract ----

    JSONObject actionsReply() throws Exception {
        JSONArray rows = new JSONArray();
        for (Action a : actions.values()) {
            rows.put(new JSONObject().put("id", a.id).put("label", a.label)
                    .put("menu", JSONObject.NULL).put("shortcut", JSONObject.NULL)
                    .put("enabled", true).put("reason", JSONObject.NULL)
                    .put("checked", JSONObject.NULL).put("class", a.cls)
                    .put("schema", a.schema == null ? JSONObject.NULL : a.schema));
        }
        return new JSONObject().put("actions", rows);
    }

    JSONObject execute(String id, JSONObject params) {
        try {
            Action a = actions.get(id);
            if (a == null) throw new Fail("UNKNOWN_ACTION", "no action " + id);
            Object r = a.run.run(params == null ? new JSONObject() : params);
            return new JSONObject().put("ok", true).put("result", r == null ? JSONObject.NULL : Json.of(r));
        } catch (Throwable e) {
            Throwable c = e;
            while (c instanceof java.lang.reflect.InvocationTargetException && c.getCause() != null) c = c.getCause();
            String code = c instanceof Fail ? ((Fail) c).code
                    : c instanceof SecurityException ? "DENIED" : "FAILED";
            Main.log("execute " + id + ": " + code + ": " + c);
            try {
                return new JSONObject().put("ok", false).put("error_code", code).put("message", String.valueOf(c.getMessage() != null ? c.getMessage() : c));
            } catch (Exception x) {
                throw new RuntimeException(x);
            }
        }
    }

    // ---- the server: one tiny HTTP/1.0 exchange per connection ----

    Events events;

    void serve() throws Exception {
        LocalServerSocket server = new LocalServerSocket(SOCKET);
        events = new Events();
        Thread et = new Thread(events, "phoned-events");
        et.setDaemon(true);
        et.start();
        Main.log("serving " + actions.size() + " actions on localabstract:" + SOCKET);
        while (true) {
            LocalSocket s = server.accept();
            Thread t = new Thread(() -> handle(s));
            t.setDaemon(true);
            t.start();
        }
    }

    void handle(LocalSocket s) {
        try (LocalSocket sock = s) {
            InputStream in = sock.getInputStream();
            String requestLine = line(in);
            int len = 0;
            String h;
            while (!(h = line(in)).isEmpty()) {
                int c = h.indexOf(':');
                if (c > 0 && h.substring(0, c).trim().equalsIgnoreCase("content-length")) {
                    len = Integer.parseInt(h.substring(c + 1).trim());
                }
            }
            byte[] body = new byte[len];
            int off = 0;
            while (off < len) {
                int r = in.read(body, off, len - off);
                if (r < 0) break;
                off += r;
            }
            String path = requestLine.split(" ").length > 1 ? requestLine.split(" ")[1] : "/";
            JSONObject req = len > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
            JSONObject reply;
            if (path.equals("/actions")) {
                reply = actionsReply();
            } else if (path.equals("/events")) {
                reply = events == null ? new JSONObject().put("run", "").put("seq", 0).put("events", new JSONArray())
                        : events.since(req.optLong("since", 0), req.optString("run", ""));
            } else if (path.equals("/execute")) {
                reply = execute(req.optString("id"), req.optJSONObject("params"));
            } else {
                reply = new JSONObject().put("ok", false).put("error_code", "UNKNOWN_ACTION").put("message", "no path " + path);
            }
            byte[] out = reply.toString().getBytes(StandardCharsets.UTF_8);
            OutputStream os = sock.getOutputStream();
            os.write(("HTTP/1.0 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + out.length
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            os.write(out);
            os.flush();
        } catch (Throwable e) {
            Main.log("connection: " + e);
        }
    }

    static String line(InputStream in) throws Exception {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) >= 0 && c != '\n') {
            if (c != '\r') b.append((char) c);
        }
        return b.toString();
    }

    // ---- CLI entry points ----

    void execCli(String id, String params) throws Exception {
        JSONObject r = id.equals("actions") ? actionsReply()
                : execute(id, params == null || params.isEmpty() ? new JSONObject() : new JSONObject(params));
        System.out.println(r.toString(2));
    }
}

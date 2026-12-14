// Notify: the notifications showing on the phone, through the notification
// service's Binder interface (INotificationManager).
package phoned;

import android.app.Notification;
import android.os.IBinder;
import android.service.notification.StatusBarNotification;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;

final class Notify {
    private Notify() {}

    static JSONArray list() throws Exception {
        try {
            return viaBinder();
        } catch (Throwable e) {
            Throwable c = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null ? e.getCause() : e;
            if (!(c instanceof SecurityException)) throw e;
            // The shell user lacks ACCESS_NOTIFICATIONS but may dump.
            return viaDumpsys();
        }
    }

    // `dumpsys notification --noredact`: one "NotificationRecord(... pkg=P ...
    // key=K: Notification(...category=C...))" line per notification, then its
    // extras as indented "android.title=Type (value)" lines; a value can run
    // over several lines and ends with ")".
    static JSONArray viaDumpsys() throws Exception {
        Process pr = new ProcessBuilder("dumpsys", "notification", "--noredact").redirectErrorStream(true).start();
        String text = new String(Agent.readAll(pr.getInputStream()), java.nio.charset.StandardCharsets.UTF_8);
        pr.waitFor();
        JSONArray out = new JSONArray();
        JSONObject cur = null;
        String field = null;
        StringBuilder val = null;
        boolean inList = false;
        for (String line : text.split("\n")) {
            if (line.startsWith("  Notification List:")) { inList = true; continue; }
            if (!inList) continue;
            if (line.startsWith("  ") && !line.startsWith("   ")) break;  // next top-level section
            String t = line.trim();
            if (t.startsWith("NotificationRecord(")) {
                finish(cur, field, val);
                field = null;
                cur = new JSONObject();
                cur.put("package", pick(t, " pkg=", " "));
                cur.put("key", pick(t, " key=", ": Notification("));
                String flags = pick(t, " flags=", " ");
                cur.put("ongoing", flags != null && flags.contains("ONGOING_EVENT"));
                cur.put("summary", flags != null && flags.contains("GROUP_SUMMARY"));
                String cat = pick(t, " category=", " ");
                cur.put("category", cat == null ? JSONObject.NULL : cat);
                cur.put("title", JSONObject.NULL).put("text", JSONObject.NULL);
                out.put(cur);
                continue;
            }
            if (cur == null) continue;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^(android\\.(?:title|text|bigText))=(\\w+)(?: \\((.*))?$").matcher(t);
            if (m.find()) {
                finish(cur, field, val);
                field = m.group(1);
                val = m.group(3) == null ? null : new StringBuilder(m.group(3));
                if (val != null && t.endsWith(")")) { finish(cur, field, val); field = null; }
                continue;
            }
            if (field != null && val != null) {
                if (t.matches("^[A-Za-z][\\w.]*=.*")) { finish(cur, field, val); field = null; continue; }
                val.append('\n').append(line.trim());
                if (t.endsWith(")")) { finish(cur, field, val); field = null; }
            }
        }
        finish(cur, field, val);
        return out;
    }

    static void finish(JSONObject cur, String field, StringBuilder val) throws Exception {
        if (cur == null || field == null || val == null) return;
        String v = val.toString();
        if (v.endsWith(")")) v = v.substring(0, v.length() - 1);
        if (field.equals("android.title")) cur.put("title", v);
        else if (field.equals("android.bigText") || cur.isNull("text")) cur.put("text", v);
    }

    static String pick(String s, String start, String end) {
        int a = s.indexOf(start);
        if (a < 0) return null;
        a += start.length();
        int b = s.indexOf(end, a);
        return b < 0 ? s.substring(a) : s.substring(a, b);
    }

    static JSONArray viaBinder() throws Exception {
        IBinder b = Binder.service("notification");
        Object nm = Binder.asInterface("android.app.INotificationManager", b);
        Object res = null;
        Exception last = null;
        for (Method m : nm.getClass().getMethods()) {
            if (!m.getName().equals("getActiveNotificationsWithAttribution")
                    && !m.getName().equals("getActiveNotifications")) continue;
            try {
                Object[] args = new Object[m.getParameterCount()];
                Class<?>[] pt = m.getParameterTypes();
                for (int i = 0; i < args.length; i++) args[i] = pt[i] == String.class && i == 0 ? Main.PKG : null;
                res = m.invoke(nm, args);
                break;
            } catch (Exception e) {
                last = e;
            }
        }
        if (res == null) {
            if (last != null) throw last;
            throw new Agent.Fail("UNAVAILABLE", "no getActiveNotifications on INotificationManager");
        }
        JSONArray out = new JSONArray();
        for (StatusBarNotification sbn : (StatusBarNotification[]) res) {
            Notification n = sbn.getNotification();
            CharSequence title = n.extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence text = n.extras.getCharSequence(Notification.EXTRA_TEXT);
            CharSequence big = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
            out.put(new JSONObject()
                    .put("key", sbn.getKey())
                    .put("package", sbn.getPackageName())
                    .put("posted", sbn.getPostTime())
                    .put("title", title == null ? JSONObject.NULL : title.toString())
                    .put("text", big != null ? big.toString() : text == null ? JSONObject.NULL : text.toString())
                    .put("ongoing", sbn.isOngoing())
                    .put("category", n.category == null ? JSONObject.NULL : n.category));
        }
        return out;
    }
}

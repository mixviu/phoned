// Events: notice what happens on the phone (calls, SMS, notifications) and
// queue it for the desk to collect with POST /events {since, run}.
//
// Built not to flood the Bus with Android chatter:
// - nothing from the starting snapshot is reported, only changes after it;
// - notifications: no ongoing ones, none without a title or text, no
//   re-posts with unchanged content, none from packages on the ignore list
//   (by default the system UI and the SMS and phone apps, whose news arrives
//   as sms.received and call.changed; Messages notifications are only used
//   as the RCS fallback, see messagesNote);
// - a rate limit per source (calls are never limited), and a global cap;
//   whatever is dropped is counted and reported with the next delivery;
// - a bounded queue: the oldest events go first if the desk stops collecting.
// Detection polls cheap sources: call state every second, the SMS inbox every
// 5 s, the notification list every 10 s.
package phoned;

import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class Events implements Runnable {
    static final int QUEUE_MAX = 200;
    static final int PER_SOURCE_PER_MIN = 4;
    static final int GLOBAL_PER_MIN = 30;

    final String run = UUID.randomUUID().toString();
    final ArrayDeque<JSONObject> queue = new ArrayDeque<>();
    final Map<String, Integer> dropped = new HashMap<>();
    long seq = 0;

    final Map<String, ArrayDeque<Long>> recent = new HashMap<>();
    final ArrayDeque<Long> recentAll = new ArrayDeque<>();
    final Set<String> ignore = new HashSet<>();
    final Map<String, String> labels = new HashMap<>();
    final Map<String, String> names = new HashMap<>();

    Events() {
        String env = System.getenv("PHONED_NOTIFY_IGNORE");
        String list = env != null ? env
                : "android,com.android.systemui,com.google.android.apps.messaging,com.google.android.dialer,"
                + "com.android.phone,com.android.server.telecom,com.google.android.gms";
        for (String p : list.split(",")) if (!p.trim().isEmpty()) ignore.add(p.trim());
    }

    // ---- the queue ----

    synchronized void add(String type, String source, JSONObject data, boolean limited) {
        long now = System.currentTimeMillis();
        if (limited) {
            ArrayDeque<Long> r = recent.computeIfAbsent(source, k -> new ArrayDeque<>());
            while (!r.isEmpty() && now - r.peekFirst() > 60_000) r.pollFirst();
            while (!recentAll.isEmpty() && now - recentAll.peekFirst() > 60_000) recentAll.pollFirst();
            if (r.size() >= PER_SOURCE_PER_MIN || recentAll.size() >= GLOBAL_PER_MIN) {
                dropped.merge(source, 1, Integer::sum);
                return;
            }
            r.addLast(now);
            recentAll.addLast(now);
        }
        try {
            queue.addLast(new JSONObject().put("seq", ++seq).put("type", type).put("at_ms", now).put("data", data));
        } catch (Exception e) {
            return;
        }
        while (queue.size() > QUEUE_MAX) {
            queue.pollFirst();
            dropped.merge("queue", 1, Integer::sum);
        }
    }

    /** Events after `since` (from this run; a different run means start over). */
    synchronized JSONObject since(long since, String fromRun) throws Exception {
        if (!run.equals(fromRun)) since = 0;
        JSONArray ev = new JSONArray();
        for (JSONObject e : queue) if (e.getLong("seq") > since) ev.put(e);
        JSONObject d = new JSONObject();
        for (Map.Entry<String, Integer> e : dropped.entrySet()) d.put(e.getKey(), e.getValue());
        dropped.clear();
        return new JSONObject().put("run", run).put("seq", seq).put("events", ev).put("dropped", d);
    }

    // ---- detection ----

    int lastCall = -1;
    long lastSmsId = -1;
    final Map<String, String> seenNotes = new HashMap<>();
    boolean notesPrimed = false;

    @Override
    public void run() {
        long tick = 0;
        while (true) {
            try {
                pollCall();
                if (tick % 5 == 0) pollSms();
                if (tick % 10 == 0) pollNotifications();
            } catch (Throwable e) {
                Main.log("events: " + e);
            }
            tick++;
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    void pollCall() throws Exception {
        int cs = Main.callState();
        if (cs < 0) return;
        if (lastCall < 0) { lastCall = cs; return; }
        if (cs == lastCall) return;
        String[] n = {"idle", "ringing", "offhook"};
        JSONObject d = new JSONObject().put("state", n[cs]).put("previous", n[lastCall]);
        if (cs == 1) {
            String num = incomingNumber();
            if (num != null && !num.isEmpty()) {
                d.put("number", num);
                String who = contactName(num);
                if (who != null) d.put("name", who);
            }
        }
        lastCall = cs;
        add("call.changed", "call", d, false);
    }

    static String incomingNumber() throws Exception {
        Process pr = new ProcessBuilder("dumpsys", "telephony.registry").redirectErrorStream(true).start();
        String text = new String(Agent.readAll(pr.getInputStream()), java.nio.charset.StandardCharsets.UTF_8);
        pr.waitFor();
        for (String l : text.split("\n")) {
            String t = l.trim();
            if (t.startsWith("mCallIncomingNumber=") && t.length() > 20) return t.substring(20);
        }
        return null;
    }

    String contactName(String number) {
        if (names.containsKey(number)) return names.get(number);
        String name = null;
        try {
            JSONArray r = Content.shellQuery("content://com.android.contacts/phone_lookup/" + android.net.Uri.encode(number),
                    new String[]{"display_name"}, null, null, 1);
            if (r.length() > 0 && !r.getJSONObject(0).isNull("display_name")) name = r.getJSONObject(0).getString("display_name");
        } catch (Throwable ignored) {
        }
        names.put(number, name);
        return name;
    }

    void pollSms() throws Exception {
        if (lastSmsId < 0) {
            JSONArray top = Content.shellQuery("content://sms/inbox", new String[]{"_id"}, null, "_id DESC", 1);
            lastSmsId = top.length() > 0 ? Long.parseLong(top.getJSONObject(0).getString("_id")) : 0;
            return;
        }
        JSONArray rows = Content.shellQuery("content://sms/inbox", new String[]{"_id", "address", "date", "body"},
                "_id>" + lastSmsId, "_id ASC", 20);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            lastSmsId = Math.max(lastSmsId, Long.parseLong(r.getString("_id")));
            String from = r.optString("address", "");
            JSONObject d = new JSONObject().put("id", r.get("_id")).put("from", from)
                    .put("date", r.opt("date")).put("text", r.opt("body"));
            String who = contactName(from);
            if (who != null) d.put("name", who);
            rememberStoreText(r.optString("body", ""));
            add("sms.received", "sms:" + from, d, true);
        }
    }

    String label(String pkg) {
        String l = labels.get(pkg);
        if (l != null) return l;
        try {
            PackageManager pm = Main.CTX.getPackageManager();
            l = String.valueOf(pm.getApplicationInfo(pkg, 0).loadLabel(pm));
        } catch (Throwable e) {
            l = pkg;
        }
        labels.put(pkg, l);
        return l;
    }

    void pollNotifications() throws Exception {
        JSONArray list = Notify.viaDumpsys();
        Map<String, String> now = new HashMap<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject n = list.getJSONObject(i);
            String key = n.optString("key");
            String sig = n.optString("title") + "\u0000" + n.optString("text");
            now.put(key, sig);
            if (!notesPrimed) continue;
            String pkg = n.optString("package");
            if (pkg.equals(MESSAGES)) {
                if (!n.optBoolean("ongoing") && !n.optBoolean("summary") && !n.isNull("text")
                        && !sig.equals(seenNotes.get(key))) messagesNote(n);
                continue;
            }
            if (ignore.contains(pkg) || n.optBoolean("ongoing")) continue;
            if (n.isNull("title") && n.isNull("text")) continue;
            if (sig.equals(seenNotes.get(key))) continue;
            JSONObject d = new JSONObject().put("package", pkg).put("app", label(pkg)).put("key", key)
                    .put("title", n.opt("title")).put("text", n.opt("text"));
            add("notification.posted", "notify:" + pkg, d, true);
        }
        seenNotes.clear();
        seenNotes.putAll(now);
        notesPrimed = true;
    }

    // ---- RCS: the Messages notification fallback ----
    // RCS chats (and some SMS, such as a text to yourself) never reach the
    // shared SMS store, so pollSms can't see them. Messages still notifies, so
    // a new Messages notification becomes sms.received {via: "notification"}
    // unless the same text just came through the store as a plain SMS.

    static final String MESSAGES = "com.google.android.apps.messaging";
    final ArrayDeque<String[]> storeTexts = new ArrayDeque<>();  // {millis, text}

    void rememberStoreText(String text) {
        long now = System.currentTimeMillis();
        storeTexts.addLast(new String[]{Long.toString(now), norm(text)});
        while (storeTexts.size() > 50) storeTexts.pollFirst();
    }

    boolean cameThroughStore(String text) {
        long now = System.currentTimeMillis();
        String t = norm(text);
        for (String[] s : storeTexts) {
            if (now - Long.parseLong(s[0]) > 300_000 || s[1].isEmpty()) continue;
            // Messages may show the latest line or several; match either way.
            if (t.equals(s[1]) || t.contains(s[1]) || s[1].contains(t)) return true;
        }
        return false;
    }

    static String norm(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ");
    }

    void messagesNote(JSONObject n) throws Exception {
        // Let the store catch up first, so a plain SMS is reported once, from there.
        try {
            pollSms();
        } catch (Throwable ignored) {
        }
        String text = n.optString("text");
        if (cameThroughStore(text)) return;
        String title = n.isNull("title") ? "" : n.optString("title");
        JSONObject d = new JSONObject().put("from", numberFor(title)).put("text", text)
                .put("via", "notification").put("key", n.optString("key"));
        if (!title.isEmpty()) d.put("name", title);
        add("sms.received", "sms:" + title, d, true);
    }

    /** The number behind a Messages conversation title: the title itself, or a contact's only number. */
    String numberFor(String title) {
        if (title.matches("^\\+?[\\d\\s()-]{6,}$")) return title.replaceAll("[\\s()-]", "");
        if (title.isEmpty()) return "";
        try {
            JSONArray r = Content.shellQuery("content://com.android.contacts/data/phones",
                    new String[]{"display_name", "data1"}, "display_name='" + title.replace("'", "''") + "'", null, 5);
            Set<String> nums = new HashSet<>();
            for (int i = 0; i < r.length(); i++) {
                String num = r.getJSONObject(i).optString("data1", "").replaceAll("[\\s()-]", "");
                if (!num.isEmpty()) nums.add(num);
            }
            if (nums.size() == 1) return nums.iterator().next();
        } catch (Throwable ignored) {
        }
        return "";
    }
}

// Content: query an Android content provider (SMS, contacts, call log)
// through the `content` shell command, parsing its rows. (A ContentResolver
// can't work from app_process: the activity manager has no app record for the
// caller, "Unable to find app for caller".) Values come back as strings.
package phoned;

import org.json.JSONArray;
import org.json.JSONObject;

final class Content {
    private Content() {}

    static JSONArray query(String uri, String[] cols, String where, String sort, int limit) throws Exception {
        return shellQuery(uri, cols, where, sort, limit);
    }

    // `content query` prints "Row: N col=value, col=value, ...". A value may
    // contain ", ", so split on the known column names in projection order.
    static JSONArray shellQuery(String uri, String[] cols, String where, String sort, int limit) throws Exception {
        java.util.List<String> argv = new java.util.ArrayList<>();
        argv.add("content"); argv.add("query"); argv.add("--uri"); argv.add(uri);
        argv.add("--projection"); argv.add(String.join(":", cols));
        if (where != null) { argv.add("--where"); argv.add(where); }
        if (sort != null) { argv.add("--sort"); argv.add(sort); }
        Process pr = new ProcessBuilder(argv).redirectErrorStream(true).start();
        String outText = new String(Agent.readAll(pr.getInputStream()), java.nio.charset.StandardCharsets.UTF_8);
        pr.waitFor();
        JSONArray out = new JSONArray();
        String[] rows = outText.split("\nRow: ");
        for (String r : rows) {
            if (out.length() >= limit) break;
            if (r.startsWith("Row: ")) r = r.substring(5);
            int sp = r.indexOf(' ');
            if (sp < 0 || !r.substring(0, sp).matches("\\d+")) {
                if (r.startsWith("Error") || r.contains("Exception")) throw new Agent.Fail("UNAVAILABLE", r.trim());
                continue;
            }
            String rest = r.substring(sp + 1);
            JSONObject row = new JSONObject();
            for (int i = 0; i < cols.length; i++) {
                String key = cols[i] + "=";
                if (!rest.startsWith(key)) break;
                int end = rest.length();
                if (i + 1 < cols.length) {
                    int n = rest.indexOf(", " + cols[i + 1] + "=");
                    if (n >= 0) end = n;
                }
                String v = rest.substring(key.length(), end);
                if (i + 1 == cols.length) v = v.replaceAll("\\s+$", "");
                row.put(cols[i], v.equals("NULL") ? JSONObject.NULL : v);
                rest = end < rest.length() ? rest.substring(end + 2) : "";
            }
            out.put(row);
        }
        return out;
    }
}

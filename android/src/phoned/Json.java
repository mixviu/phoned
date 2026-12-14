// Json: turn whatever a Binder call or an action returns into JSON.
package phoned;

import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Array;
import java.util.Collection;
import java.util.Map;

final class Json {
    private Json() {}

    static Object of(Object v) {
        return of(v, 0);
    }

    static Object of(Object v, int depth) {
        if (v == null) return JSONObject.NULL;
        if (v instanceof JSONObject || v instanceof JSONArray) return v;
        if (v instanceof String || v instanceof Boolean || v instanceof Integer || v instanceof Long) return v;
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d) ? String.valueOf(v) : v;
        }
        if (v instanceof CharSequence || v instanceof Character || v instanceof Enum) return v.toString();
        if (depth > 6) return String.valueOf(v);
        try {
            if (v.getClass().isArray()) {
                JSONArray a = new JSONArray();
                int n = Math.min(Array.getLength(v), 1000);
                for (int i = 0; i < n; i++) a.put(of(Array.get(v, i), depth + 1));
                return a;
            }
            if (v instanceof Collection) {
                JSONArray a = new JSONArray();
                int i = 0;
                for (Object o : (Collection<?>) v) {
                    if (i++ >= 1000) break;
                    a.put(of(o, depth + 1));
                }
                return a;
            }
            if (v instanceof Map) {
                JSONObject o = new JSONObject();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) o.put(String.valueOf(e.getKey()), of(e.getValue(), depth + 1));
                return o;
            }
            if (v instanceof Bundle) {
                Bundle b = (Bundle) v;
                JSONObject o = new JSONObject();
                for (String k : b.keySet()) o.put(k, of(b.get(k), depth + 1));
                return o;
            }
            // android.content.pm.ParceledListSlice and friends: unwrap getList().
            try {
                java.lang.reflect.Method gl = v.getClass().getMethod("getList");
                return of(gl.invoke(v), depth + 1);
            } catch (NoSuchMethodException ignored) {
            }
        } catch (Exception e) {
            return String.valueOf(v);
        }
        return String.valueOf(v);
    }
}

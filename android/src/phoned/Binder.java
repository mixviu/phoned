// Binder: the generic bridge. Lists the phone's Binder system services,
// describes a service's interface by reflection, and calls its methods with
// simple arguments (numbers, strings, booleans, null, string arrays).
//
// Binder interfaces don't describe themselves on the wire, but this code runs
// inside Android's own Java runtime, where each service's AIDL interface is a
// loaded class: its descriptor names the class, and reflection gives the
// methods and their parameter types.
package phoned;

import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Comparator;

final class Binder {
    private Binder() {}

    static Class<?> serviceManager() throws Exception {
        return Class.forName("android.os.ServiceManager");
    }

    static IBinder service(String name) throws Exception {
        IBinder b = (IBinder) serviceManager().getMethod("getService", String.class).invoke(null, name);
        if (b == null) throw new Agent.Fail("ARGUMENT", "no Binder service " + name);
        return b;
    }

    static Object asInterface(String descriptor, IBinder b) throws Exception {
        Class<?> stub = Class.forName(descriptor + "$Stub");
        return stub.getMethod("asInterface", IBinder.class).invoke(null, b);
    }

    static JSONArray services() throws Exception {
        String[] names = (String[]) serviceManager().getMethod("listServices").invoke(null);
        Arrays.sort(names);
        JSONArray out = new JSONArray();
        for (String n : names) {
            String desc = null;
            try {
                IBinder b = (IBinder) serviceManager().getMethod("checkService", String.class).invoke(null, n);
                if (b != null) desc = b.getInterfaceDescriptor();
            } catch (Throwable ignored) {
            }
            out.put(new JSONObject().put("name", n).put("interface", desc == null ? JSONObject.NULL : desc));
        }
        return out;
    }

    static Class<?> iface(String service) throws Exception {
        String desc = service(service).getInterfaceDescriptor();
        try {
            return Class.forName(desc);
        } catch (ClassNotFoundException e) {
            throw new Agent.Fail("UNAVAILABLE", service + " is " + desc + ", which has no Java interface on this phone (a native service)");
        }
    }

    static String typeName(Class<?> c) {
        return c.isArray() ? typeName(c.getComponentType()) + "[]" : c.getName().replaceFirst("^java\\.lang\\.", "");
    }

    static Method[] methods(Class<?> iface) {
        Method[] ms = iface.getMethods();
        Arrays.sort(ms, Comparator.comparing(Method::getName).thenComparing(m -> m.getParameterCount()));
        return ms;
    }

    static JSONObject describe(String service) throws Exception {
        Class<?> c = iface(service);
        JSONArray ms = new JSONArray();
        for (Method m : methods(c)) {
            if (Modifier.isStatic(m.getModifiers()) || m.getDeclaringClass() != c) continue;
            JSONArray params = new JSONArray();
            boolean simple = true;
            for (Class<?> p : m.getParameterTypes()) {
                params.put(typeName(p));
                simple &= isSimple(p);
            }
            ms.put(new JSONObject().put("name", m.getName()).put("params", params)
                    .put("returns", typeName(m.getReturnType())).put("callable", simple));
        }
        return new JSONObject().put("service", service).put("interface", c.getName()).put("methods", ms);
    }

    static boolean isSimple(Class<?> p) {
        return p.isPrimitive() || p == String.class || p == String[].class || p == int[].class
                || p == Integer.class || p == Long.class || p == Boolean.class;
    }

    static Object convert(Object v, Class<?> t) throws Exception {
        if (v == null || v == JSONObject.NULL) {
            if (t.isPrimitive()) throw new Agent.Fail("ARGUMENT", "null for a " + t.getName() + " parameter");
            return null;
        }
        if (t == String.class) return String.valueOf(v);
        if (t == int.class || t == Integer.class) return ((Number) v).intValue();
        if (t == long.class || t == Long.class) return ((Number) v).longValue();
        if (t == float.class) return ((Number) v).floatValue();
        if (t == double.class) return ((Number) v).doubleValue();
        if (t == boolean.class || t == Boolean.class) return v instanceof Boolean ? v : Boolean.parseBoolean(String.valueOf(v));
        if (t == String[].class || t == int[].class) {
            JSONArray a = (JSONArray) v;
            if (t == int[].class) {
                int[] r = new int[a.length()];
                for (int i = 0; i < r.length; i++) r[i] = a.getInt(i);
                return r;
            }
            String[] r = new String[a.length()];
            for (int i = 0; i < r.length; i++) r[i] = a.getString(i);
            return r;
        }
        throw new Agent.Fail("ARGUMENT", "can't pass a " + t.getName() + " yet");
    }

    static Object call(String service, String method, JSONArray args) throws Exception {
        Class<?> c = iface(service);
        Object proxy = asInterface(c.getName(), service(service));
        int n = args == null ? 0 : args.length();
        Exception last = null;
        for (Method m : methods(c)) {
            if (!m.getName().equals(method) || m.getParameterCount() != n) continue;
            try {
                Class<?>[] pt = m.getParameterTypes();
                Object[] a = new Object[n];
                for (int i = 0; i < n; i++) a[i] = convert(args.get(i), pt[i]);
                Object r = m.invoke(proxy, a);
                return m.getReturnType() == void.class ? "ok" : Json.of(r);
            } catch (Agent.Fail | ClassCastException e) {
                last = e;  // try the next overload with this arity
            }
        }
        if (last != null) throw last;
        throw new Agent.Fail("ARGUMENT", c.getName() + " has no " + method + " taking " + n + " argument(s)");
    }
}

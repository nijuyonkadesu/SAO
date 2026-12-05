package one.njk.sao.floating.nativebridge;

import android.content.Context;
import android.content.ContextWrapper;
import android.net.Uri;
import android.view.View;
import android.view.ViewParent;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Map;

/**
 * Discord's native draft-image event, resolved by signature rather than client version or
 * obfuscated symbol names. The composer's view manager exposes an event emitter whose registry
 * maps the concrete "onPasteImage" payload class to its React event name. Neither upload nor
 * Send is performed here.
 */
final class DiscordAttachmentContract {
    private final ClassLoader loader;
    private final Class<?> reactContext, payloadType, payloadClass;
    private final Constructor<?> imageEvent;
    private final Method emit, serialize, putInt;
    private final Executable kclass;
    private final String serializeName;
    private final Object emitter;
    private final Map<Object, Object> registry;

    DiscordAttachmentContract(ClassLoader loader) throws ReflectiveOperationException {
        this.loader = loader;
        reactContext = loader.loadClass("com.facebook.react.bridge.ReactContext");
        Class<?> map = loader.loadClass("com.facebook.react.bridge.WritableMap");
        putInt = map.getMethod("putInt", String.class, int.class);
        Class<?> manager = loader.loadClass("com.discord.chat.input.ChatInputViewManager");
        Object instance = manager.getDeclaredConstructor().newInstance();
        Method dispatch = null;
        Object foundEmitter = null;
        for (Field field : manager.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            field.setAccessible(true);
            Object value = field.get(instance);
            if (value == null) continue;
            Method candidate = emitter(value.getClass(), reactContext);
            if (candidate != null) { dispatch = candidate; foundEmitter = value; break; }
        }
        if (dispatch == null || foundEmitter == null) throw new NoSuchMethodException("Discord event emitter changed");
        emit = dispatch; emitter = foundEmitter;
        payloadType = dispatch.getParameterTypes()[2];
        serialize = serialization(payloadType, map);
        serializeName = serialize.getName();
        Payload found = pasteImagePayload(loader, foundEmitter, payloadType);
        payloadClass = found.type; registry = found.registry; kclass = found.kclass;
        imageEvent = payloadClass.getConstructor(String.class, String.class);
        if (!payloadType.isAssignableFrom(payloadClass)) throw new NoSuchMethodException("Draft payload contract changed");
    }

    static DiscordAttachmentContract load(ClassLoader loader) {
        try { return new DiscordAttachmentContract(loader); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { return null; }
    }

    /** The helper method taking (ReactContext, viewTag, ReactEvent), whatever its name. */
    private static Method emitter(Class<?> helper, Class<?> context) {
        for (Method method : helper.getDeclaredMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (p.length == 3 && p[0].isAssignableFrom(context) && p[1] == int.class &&
                p[2].isInterface() && method.getReturnType() == void.class) {
                method.setAccessible(true);
                return method;
            }
        }
        return null;
    }

    /** The React event interface's single serialization method, whatever its name. */
    private static Method serialization(Class<?> payload, Class<?> map) throws ReflectiveOperationException {
        Method found = null;
        for (Method method : payload.getMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == map) {
                if (found != null) throw new NoSuchMethodException("Ambiguous draft payload serializer");
                found = method;
            }
        }
        if (found == null) throw new NoSuchMethodException("Draft payload serializer changed");
        return found;
    }

    private static final class Payload {
        final Class<?> type; final Map<Object, Object> registry; final Executable kclass;
        Payload(Class<?> type, Map<Object, Object> registry, Executable kclass) {
            this.type = type; this.registry = registry; this.kclass = kclass;
        }
    }

    /** The concrete payload registered as "onPasteImage" in the emitter's event registry. */
    @SuppressWarnings("unchecked")
    private static Payload pasteImagePayload(ClassLoader loader, Object emitter, Class<?> payloadType) throws ReflectiveOperationException {
        Map<Object, Object> events = (Map<Object, Object>) eventRegistry(emitter);
        if (events == null) throw new NoSuchFieldException("Discord event registry changed");
        for (Map.Entry<Object, Object> entry : events.entrySet()) {
            Class<?> candidate = asClass(loader, entry.getKey());
            if (candidate == null || !payloadType.isAssignableFrom(candidate)) continue;
            if (entry.getValue() instanceof String name && name.equalsIgnoreCase("onPasteImage"))
                return new Payload(candidate, events, kclassFactory(loader, entry.getKey().getClass()));
        }
        throw new NoSuchFieldException("Discord paste-image payload changed");
    }

    /** Finds Discord's KClass wrapper factory so a proxy payload can use its registered name. */
    private static Executable kclassFactory(ClassLoader loader, Class<?> keyType) {
        try {
            Constructor<?> constructor = keyType.getConstructor(Class.class);
            constructor.setAccessible(true);
            return constructor;
        } catch (ReflectiveOperationException | RuntimeException ignored) { }
        for (Method method : keyType.getDeclaredMethods())
            if (Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 1 &&
                method.getParameterTypes()[0] == Class.class && keyType.isAssignableFrom(method.getReturnType())) {
                method.setAccessible(true); return method;
            }
        for (Field field : keyType.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())) continue;
            try {
                Object companion = field.get(null);
                if (companion == null) continue;
                for (Method method : companion.getClass().getDeclaredMethods())
                    if (method.getParameterCount() == 1 && method.getParameterTypes()[0] == Class.class &&
                        keyType.isAssignableFrom(method.getReturnType())) { method.setAccessible(true); return method; }
            } catch (ReflectiveOperationException | RuntimeException ignored) { }
        }
        try {
            Method method = loader.loadClass("kotlin.jvm.internal.Reflection")
                .getMethod("getOrCreateKotlinClass", Class.class);
            if (keyType.isAssignableFrom(method.getReturnType())) return method;
        } catch (ReflectiveOperationException | LinkageError ignored) { }
        return null;
    }

    /** Registry keys are Kotlin KClass instances on some clients, raw Class on others. */
    private static Class<?> asClass(ClassLoader loader, Object key) throws ReflectiveOperationException {
        if (key instanceof Class<?> value) return value;
        for (Method method : key.getClass().getMethods()) {
            if (method.getParameterCount() != 0 || method.getReturnType() != String.class) continue;
            if (!method.getName().equals("getJvmName") && !method.getName().equals("getQualifiedName")) continue;
            Object value = method.invoke(key);
            if (value instanceof String qualified) return Class.forName(qualified, false, loader);
        }
        // Some obfuscated KClass implementations hide getJvmName; their stable toString is
        // "class <jvm name>". The string comes from Discord's own registry entry.
        String text = String.valueOf(key);
        if (text.startsWith("class ")) return Class.forName(text.substring(6), false, loader);
        return null;
    }

    private static Map<?, ?> eventRegistry(Object emitter) throws ReflectiveOperationException {
        for (Field field : emitter.getClass().getDeclaredFields()) {
            field.setAccessible(true);
            Object value = field.get(emitter);
            if (value instanceof Map<?, ?> map) return map;
            if (value == null) continue;
            for (Field nested : value.getClass().getDeclaredFields()) {
                nested.setAccessible(true);
                Object inner = nested.get(value);
                if (inner instanceof Map<?, ?> map) return map;
            }
        }
        return null;
    }

    private Object context(Context context) {
        for (int depth = 0; depth < 8 && context != null; depth++) {
            if (reactContext.isInstance(context)) return context;
            if (!(context instanceof ContextWrapper)) break;
            Context base = ((ContextWrapper) context).getBaseContext();
            if (base == context) break;
            context = base;
        }
        return null;
    }
    boolean supports(Context context) { return context(context) != null; }

    /** React assigns small view tags; Android resource ids have a high package bit. */
    private static int reactTag(View editor) {
        for (View current = editor; current != null; ) {
            int id = current.getId();
            if (id != View.NO_ID && (id & 0xFF000000) == 0) return id;
            ViewParent parent = current.getParent();
            if (!(parent instanceof View view)) break;
            current = view;
        }
        return View.NO_ID;
    }

    /** Serialized draft payload with dimensions, for isolated contract probes. */
    Object payload(Uri uri, String mime, NativeVideoMetadata video) throws ReflectiveOperationException {
        boolean rotated = video.rotation == 90 || video.rotation == 270;
        Object map = serialize.invoke(imageEvent.newInstance(uri.toString(), mime));
        putInt.invoke(map, "width", rotated ? video.height : video.width);
        putInt.invoke(map, "height", rotated ? video.width : video.height);
        return map;
    }

    boolean insert(View editor, Uri uri, String mime, NativeVideoMetadata video) {
        Object context = context(editor.getContext());
        int tag = reactTag(editor);
        if (context == null || tag == View.NO_ID) return false;
        try {
            boolean rotated = video.rotation == 90 || video.rotation == 270;
            // Build the map explicitly: obfuscated payload fields may serialize under
            // renamed keys, which made Discord's JS handler see an undefined file.
            Object data = loader.loadClass("com.facebook.react.bridge.WritableNativeMap").getConstructor().newInstance();
            Class<?> writable = loader.loadClass("com.facebook.react.bridge.WritableMap");
            writable.getMethod("putString", String.class, String.class).invoke(data, "url", uri.toString());
            writable.getMethod("putString", String.class, String.class).invoke(data, "type", mime);
            putInt.invoke(data, "width", rotated ? video.height : video.width);
            putInt.invoke(data, "height", rotated ? video.width : video.height);
            Object payload = Proxy.newProxyInstance(payloadType.getClassLoader(), new Class<?>[]{payloadType},
                (proxy, method, args) -> {
                    if (method.getName().equals(serializeName) && method.getParameterCount() == 0) return data;
                    if (method.getDeclaringClass() == Object.class) return switch (method.getName()) {
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> "SAO draft attachment";
                    };
                    throw new UnsupportedOperationException("Unknown draft payload method");
                });
            // Discord resolves the event name by the payload's KClass, so register this proxy
            // class for exactly one dispatch, then remove it. Dimensions stay intact.
            Object key;
            if (kclass instanceof Constructor<?> constructor) key = constructor.newInstance(payload.getClass());
            else if (kclass instanceof Method method) key = method.invoke(null, payload.getClass());
            else key = payload.getClass();
            if (key != null) registry.put(key, "onPasteImage");
            try { emit.invoke(emitter, context, tag, payload); }
            finally { if (key != null) registry.remove(key); }
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { return false; }
    }
}

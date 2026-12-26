package cn.managame.runtime.annotation;

import cn.managame.runtime.Context;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.Route;
import java.lang.annotation.Annotation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * A handler method found by its annotation and compiled once, at registration, into a method handle, so calling
 * it costs no reflection. It takes the message, or a context and the message, and runs in the domain of its
 * {@link Domain}, on the method or else on the class, on the route key its annotation's routeKey member of the
 * message holds, then the fixed key of its Domain, then the source's business id in domains configured for it.
 */
public final class AnnotatedMethod {
    private final Object target;
    private final Method method;
    private final int domain;
    private final Class<?> contextType, messageType;
    private final MethodHandle handle;

    /** Reads a message member or returns a constant, both as {@code (Object) long}. Null uses the business id. */
    private final MethodHandle routeKey;

    private AnnotatedMethod(Object target, Method method, int domain, Class<?> contextType, Class<?> messageType, MethodHandle handle,
            MethodHandle routeKey) {
        this.target = target;
        this.method = method;
        this.domain = domain;
        this.contextType = contextType;
        this.messageType = messageType;
        this.handle = handle;
        this.routeKey = routeKey;
    }

    /**
     * The methods of {@code target} and its superclasses carrying {@code annotation}, in name order; a method
     * overridden in a subclass counts once. {@code routeKey} gives the annotation's routeKey, the message member to
     * route by, or empty for the default of its Domain. Throws IllegalArgumentException for a static method, a method
     * taking other parameters, one without a registered domain, or one whose message lacks its routeKey member.
     */
    public static <A extends Annotation> List<AnnotatedMethod> scan(GameRuntime runtime, Object target, Class<A> annotation, Function<? super A, String> routeKey) {
        List<AnnotatedMethod> found = new ArrayList<>();
        for (Method method : methods(target, annotation)) found.add(compile(runtime, target, method, routeKey.apply(method.getAnnotation(annotation))));
        return List.copyOf(found);
    }

    /**
     * The methods of {@code target} and its superclasses carrying {@code annotation}, in name order, unchecked; a
     * method overridden in a subclass counts once. For entries whose methods take no message, such as cron jobs.
     */
    public static List<Method> methods(Object target, Class<? extends Annotation> annotation) {
        Objects.requireNonNull(target, "target");
        List<Method> found = new ArrayList<>();
        Set<Signature> seen = new HashSet<>();
        Set<Signature> bridges = new HashSet<>();
        for (Class<?> type = target.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            Method[] methods = type.getDeclaredMethods();
            for (Method method : methods) {
                if (method.isSynthetic() || method.isBridge() || !method.isAnnotationPresent(annotation)) continue;
                Signature signature = new Signature(method);
                if (!seen.add(signature)) continue;
                if (bridges.contains(signature) && hasErasedParameter(method)) continue;
                found.add(method);
            }
            // Collect bridges after real methods so a covariant return cannot hide its own implementation.
            for (Method method : methods)
                if (method.isBridge()) bridges.add(new Signature(method));
        }
        found.sort(Comparator.comparing(Method::getName));
        return found;
    }

    private record Signature(String name, List<Class<?>> parameters) {
        Signature(Method method) { this(method.getName(), List.of(method.getParameterTypes())); }
    }

    /** A visibility bridge for an inherited concrete overload must not hide it, even for an Object parameter. */
    private static boolean hasErasedParameter(Method method) {
        for (Type type : method.getGenericParameterTypes()) {
            while (type instanceof GenericArrayType array) type = array.getGenericComponentType();
            if (type instanceof TypeVariable<?>) return true;
        }
        return false;
    }

    private static AnnotatedMethod compile(GameRuntime runtime, Object target, Method method, String routeKey) {
        if (Modifier.isStatic(method.getModifiers())) throw invalid(method, "must not be static");
        Class<?>[] parameters = method.getParameterTypes();
        if (parameters.length == 0 || parameters.length > 2) throw invalid(method, "must take (message) or (context, message)");
        if (parameters.length == 2 && !Context.class.isAssignableFrom(parameters[0]))
            throw invalid(method, "must take a Context as its first of two parameters");
        Domain domain = method.getAnnotation(Domain.class);
        if (domain == null) domain = target.getClass().getAnnotation(Domain.class);
        if (domain == null) throw invalid(method, "needs @Domain on the method or its class");
        boolean byBusinessId = runtime.routesByBusinessId(domain.value());
        Class<?> messageType = parameters[parameters.length - 1];
        MethodHandle routeKeyReader = null;
        if (!routeKey.isEmpty()) routeKeyReader = routeKeyReader(method, messageType, routeKey);
        else if (domain.routeKey() != 0)
            routeKeyReader = MethodHandles.dropArguments(MethodHandles.constant(long.class, domain.routeKey()), 0, Object.class);
        else if (!byBusinessId)
            throw invalid(method, "needs a routeKey for domain " + domain.value() + " on the handler or @Domain");
        try {
            method.setAccessible(true);
            MethodHandle handle = MethodHandles.lookup().unreflect(method).bindTo(target);
            if (parameters.length == 1) handle = MethodHandles.dropArguments(handle, 0, Context.class);
            handle = handle.asType(MethodType.methodType(Object.class, Context.class, Object.class));
            return new AnnotatedMethod(target, method, domain.value(), parameters.length == 2 ? parameters[0] : Context.class,
                    messageType, handle, routeKeyReader);
        } catch (IllegalAccessException | RuntimeException e) {
            throw new IllegalArgumentException("Cannot use " + describe(method), e);
        }
    }

    /**
     * {@code (Object) long} reading {@code name} from a {@code type}: a no-argument method of that name, else its getter
     * {@code getName()}, else a field, declared by the type or a superclass.
     */
    private static MethodHandle routeKeyReader(Method handler, Class<?> type, String name) {
        String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            Method found = null;
            for (Method method : current.getDeclaredMethods()) {
                if (method.isBridge() || method.getParameterCount() != 0 || Modifier.isStatic(method.getModifiers())) continue;
                if (method.getName().equals(name)) found = method;
                else if (found == null && method.getName().equals(getter)) found = method;
            }
            try {
                if (found != null) {
                    found.setAccessible(true);
                    return routeKeyType(MethodHandles.lookup().unreflect(found));
                }
                for (Field field : current.getDeclaredFields()) {
                    if (field.getName().equals(name) && !Modifier.isStatic(field.getModifiers())) {
                        field.setAccessible(true);
                        return routeKeyType(MethodHandles.lookup().unreflectGetter(field));
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw new IllegalArgumentException(describe(handler) + " cannot route by " + type.getName() + "." + name
                        + ": it must be an integral type or its box", e);
            }
        }
        throw invalid(handler, "routes by " + name + ", which " + type.getName() + " has neither as a method, getter nor field");
    }

    private static MethodHandle routeKeyType(MethodHandle reader) throws ReflectiveOperationException {
        Class<?> type = reader.type().unwrap().returnType();
        if (type != long.class && type != int.class && type != short.class && type != byte.class && type != char.class)
            throw new IllegalArgumentException("Invalid route key type " + reader.type().returnType().getTypeName());
        Class<?> declared = reader.type().returnType();
        if (!declared.isPrimitive()) {
            // Check the returned box before unboxing. An exception inside the getter must still reach the caller.
            MethodHandle check = MethodHandles.lookup().findStatic(AnnotatedMethod.class, "requireKey",
                    MethodType.methodType(Object.class, Object.class));
            reader = MethodHandles.filterReturnValue(reader, check.asType(MethodType.methodType(declared, declared)));
        }
        return reader.asType(MethodType.methodType(long.class, Object.class));
    }

    private static Object requireKey(Object key) {
        if (key == null) throw new IllegalArgumentException("Null route key");
        return key;
    }

    private static IllegalArgumentException invalid(Method method, String problem) {
        return new IllegalArgumentException(describe(method) + " " + problem);
    }

    private static String describe(Method method) { return method.getDeclaringClass().getName() + "#" + method.getName(); }

    public int domain() { return domain; }

    /**
     * Uses the rule selected at registration and preserves the source's business identity.
     * A null or zero key throws IllegalArgumentException.
     * A getter's runtime exception passes through.
     */
    public Route route(Context source, Object message) {
        long id = source.businessId();
        long key = routeKey == null ? id : readKey(message);
        if (key == 0) throw new IllegalArgumentException("Zero route key for " + this);
        return Route.of(domain, key, source.businessType(), id);
    }

    private long readKey(Object message) {
        try {
            return (long) routeKey.invokeExact(message);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new UndeclaredThrowableException(e);
        }
    }

    /** The class of message this method handles. */
    public Class<?> messageType() { return messageType; }

    public Method method() { return method; }

    /** Whether it returns void: the one kind of method that answers later through its context, not with its result. */
    public boolean returnsVoid() { return method.getReturnType() == void.class; }

    public Object target() { return target; }

    /** Rejects parameter types that can never be the exact runtime class of a message or event. */
    public void requireExactMessageType() {
        if (messageType.isPrimitive() || !messageType.isArray() && Modifier.isAbstract(messageType.getModifiers()))
            throw invalid(method, "cannot match " + messageType.getTypeName() + " by exact class; use a concrete message type or array");
    }

    /** An entry without a business identity needs a message member or a fixed key. */
    public void requireExplicitRouteKey() {
        if (routeKey == null) throw invalid(method, "has no source business id; specify a routeKey on the handler or @Domain");
    }

    /**
     * Checks at registration that the method can take the context a registry supplies, so a method declaring a
     * context of another source fails at startup rather than per call.
     */
    public void requireContext(Class<? extends Context> supplied) {
        if (!contextType.isAssignableFrom(supplied))
            throw invalid(method, "takes " + contextType.getSimpleName() + " but is given " + supplied.getSimpleName());
    }

    /** Calls the method; void returns null. */
    public Object invoke(Context context, Object message) throws Exception {
        try {
            return (Object) handle.invokeExact(context, message);
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new UndeclaredThrowableException(e);
        }
    }

    @Override public String toString() { return describe(method); }
}

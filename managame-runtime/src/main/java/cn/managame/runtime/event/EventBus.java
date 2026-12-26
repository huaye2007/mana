package cn.managame.runtime.event;

import cn.managame.runtime.Context;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.annotation.AnnotatedMethod;
import cn.managame.runtime.annotation.EventMethod;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Delivers events to {@link EventMethod} subscribers, each as a task of its own. Subscribers are registered once,
 * at startup, by passing the objects that declare them:
 *
 * <pre>{@code
 * @Domain(GUILD)
 * class GuildSystem {
 *     @EventMethod(routeKey = "guildId") void onJoined(GuildJoined event) { ... }
 * }
 * EventBus events = EventBus.builder(runtime).register(List.of(new GuildSystem())).build();
 * events.publish(new GuildJoined(playerId, guildId));
 * }</pre>
 *
 * A subscriber runs on its own route with the publisher's business identity and metadata. Its routeKey member
 * takes priority over the key on its Domain. Outside a game task the publisher has no business identity or
 * metadata. Subscribers receive events of exactly their class.
 * On the publishing route they run after the publishing task, in publication order. On other routes they
 * may run concurrently with the publisher. Thread-safe.
 */
public final class EventBus {
    private static final System.Logger LOG = System.getLogger("cn.managame.runtime.event");
    private final GameRuntime runtime;
    private final Map<Class<?>, AnnotatedMethod[]> subscribers;

    private EventBus(Builder b) {
        runtime = b.runtime;
        Map<Class<?>, AnnotatedMethod[]> frozen = new HashMap<>();
        b.subscribers.forEach((type, list) -> frozen.put(type, list.toArray(AnnotatedMethod[]::new)));
        subscribers = Map.copyOf(frozen);
        LOG.log(Level.INFO, () -> "Event bus with " + subscribers.values().stream().mapToInt(targets -> targets.length).sum()
                + " subscribers of " + subscribers.size() + " events");
        subscribers.forEach((type, targets) -> LOG.log(Level.DEBUG, () -> type.getName() + " goes to " + List.of(targets)));
    }

    public static Builder builder(GameRuntime runtime) { return new Builder(runtime); }

    /**
     * Hands the event to every subscriber of its class. A subscriber whose route cannot be found, or whose task
     * the runtime refuses, does not stop the others; the first such failure is thrown afterwards, with the rest
     * suppressed.
     */
    public void publish(Object event) {
        AnnotatedMethod[] targets = subscribers.get(Objects.requireNonNull(event, "event").getClass());
        if (targets == null) return;
        Context publisher = Context.hasCurrent() ? Context.current() : GameContext.of(0, 0);
        RuntimeException failure = null;
        for (AnnotatedMethod subscriber : targets) {
            try {
                GameContext context = new GameContext(subscriber.route(publisher, event), publisher.metadata());
                runtime.execute(context, task -> subscriber.invoke(task, event));
            } catch (RuntimeException e) {
                if (failure == null) failure = e;
                else if (failure != e) failure.addSuppressed(e);
            }
        }
        if (failure != null) throw failure;
    }

    public static final class Builder {
        private final GameRuntime runtime;
        private final Map<Class<?>, List<AnnotatedMethod>> subscribers = new HashMap<>();

        private Builder(GameRuntime runtime) { this.runtime = Objects.requireNonNull(runtime, "runtime"); }

        /**
         * Registers every {@link EventMethod} of each object. Subscribers to one event class are submitted in
         * registration order. An event must have a concrete class or array type. An invalid event type, incompatible
         * context, unregistered domain or missing route key member throws IllegalArgumentException.
         * If registration fails, this call leaves earlier registrations unchanged and adds no subscribers.
         */
        public Builder register(Collection<?> targets) {
            List<AnnotatedMethod> batch = new ArrayList<>();
            for (Object target : targets) {
                for (AnnotatedMethod subscriber : AnnotatedMethod.scan(runtime, target, EventMethod.class, EventMethod::routeKey)) {
                    subscriber.requireExactMessageType();
                    subscriber.requireContext(GameContext.class);
                    batch.add(subscriber);
                }
            }
            for (AnnotatedMethod subscriber : batch)
                subscribers.computeIfAbsent(subscriber.messageType(), type -> new ArrayList<>()).add(subscriber);
            return this;
        }

        public EventBus build() { return new EventBus(this); }
    }
}

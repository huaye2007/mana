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
 *     @EventMethod void onJoined(GuildJoined event) { ... }
 * }
 * EventBus events = EventBus.builder(runtime).register(List.of(guildSystem, questSystem)).build();
 * events.publish(new GuildJoined(playerId, guildId));
 * }</pre>
 *
 * A subscriber runs in its domain, on the route key its routeKey member of the event holds, or else the domain's
 * resolver finds for the event and the publishing context, acting for the publisher's business identity with its metadata; outside a game task the
 * publisher is a fresh empty context for each publication. Subscribers receive events of exactly their class.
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
                GameContext context = new GameContext(subscriber.route(runtime, publisher, event), publisher.metadata());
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
         * registration order. A subscriber taking a primitive event, one declaring an incompatible context, one in an
         * unregistered domain, or one routing by a member its event lacks, throws IllegalArgumentException.
         */
        public Builder register(Collection<?> targets) {
            for (Object target : targets) {
                for (AnnotatedMethod subscriber : AnnotatedMethod.scan(runtime, target, EventMethod.class, EventMethod::routeKey)) {
                    if (subscriber.messageType().isPrimitive())
                        throw new IllegalArgumentException(subscriber + " must take a reference type as its event");
                    subscriber.requireContext(GameContext.class);
                    subscribers.computeIfAbsent(subscriber.messageType(), type -> new ArrayList<>()).add(subscriber);
                }
            }
            return this;
        }

        public EventBus build() { return new EventBus(this); }
    }
}

package cn.managame.runtime.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method an EventBus calls for events of its parameter's exact class: {@code (Event)}, or
 * {@code (Context, Event)} to receive the context. The event must be a concrete class or an array. The return value is ignored.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface EventMethod {
    /** The member of the event whose value is the route key, as for {@link HandleMethod#routeKey()}. */
    String routeKey() default "";
}

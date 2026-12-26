package cn.managame.runtime.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Selects the domain and optionally a fixed route for its handlers. A method's Domain replaces the class's
 * Domain. A message member named by the handler annotation takes priority over the fixed key.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
@Inherited
public @interface Domain {
    int value();

    /** A nonzero fixed key. Zero leaves the key unspecified. Only declared business id domains have a default. */
    long routeKey() default 0;
}

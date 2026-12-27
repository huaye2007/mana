package cn.managame.data.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a concrete single, group or log repository for discovery by the application.
 * Pass the discovered classes to GameData.Builder with their mapper or log writer.
 * Explicit registration does not require this annotation.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Repository {}

package cn.managame.data.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The entity's primary key, assigned by the application and never changed.
 * Use a nonzero integer or a nonblank String. A null, zero or blank id fails a repository operation or load.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface Id {}

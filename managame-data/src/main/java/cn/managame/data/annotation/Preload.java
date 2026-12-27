package cn.managame.data.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Loads the whole table when GameData is built and keeps it in memory without expiry.
 * Apply to a SingleRepository or GroupRepository class, never to its entity or a LogRepository.
 * The mapper must implement loadTable. Reads then use memory only and all() lists the contents.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface Preload {}

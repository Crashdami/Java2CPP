package ru.nexusguard.protection.annotations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Once its declaring class has initialized, a call must not access thread-owned
 * state, directly or through callbacks and further lazy initialization. This is
 * a caller-supplied effect contract, not a runtime thread-safety check.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface NoStateAccess {}

package ru.nexusguard.protection.annotations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares exclusive thread ownership while an optimized loop uses an instance.
 * Ownership may transfer between threads outside those loops. Other threads must
 * not observe or modify the instance during an optimized loop.
 */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface ThreadOwned {}

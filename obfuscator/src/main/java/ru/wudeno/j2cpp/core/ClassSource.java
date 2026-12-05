package ru.wudeno.j2cpp.core;

import org.objectweb.asm.tree.ClassNode;

public record ClassSource(String internalName, ClassNode node) {}

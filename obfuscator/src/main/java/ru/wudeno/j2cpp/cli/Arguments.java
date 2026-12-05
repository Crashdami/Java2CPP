package ru.wudeno.j2cpp.cli;

import java.nio.file.Path;

public record Arguments(Path inputJar, Path outputDir, boolean includeAll) {}

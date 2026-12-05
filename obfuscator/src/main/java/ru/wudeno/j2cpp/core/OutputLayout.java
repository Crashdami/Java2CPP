package ru.wudeno.j2cpp.core;

import ru.wudeno.j2cpp.util.NameUtil;

import java.nio.file.Path;

public final class OutputLayout {
    private final Path outputDir;

    public OutputLayout(Path baseDir) {
        this.outputDir = baseDir.resolve("cpp").resolve("output");
    }

    public Path outputDir() {
        return outputDir;
    }

    public Path cmakeFile() {
        return outputDir.resolve("CMakeLists.txt");
    }

    public Path runtimeHeader() {
        return outputDir.resolve("native_runtime.hpp");
    }

    public Path jniOnLoadFile() {
        return outputDir.resolve("main.cpp");
    }

    public Path classFile(String internalName) {
        String fileName = NameUtil.toFileName(internalName) + "_jni.cpp";
        return outputDir.resolve(fileName);
    }
}

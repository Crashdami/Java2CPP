package ru.wudeno.j2cpp.generator;

import ru.wudeno.j2cpp.core.OutputLayout;
import ru.wudeno.j2cpp.core.RuntimeClassProvider;
import ru.wudeno.j2cpp.model.ClassModel;
import ru.wudeno.j2cpp.template.Template;
import ru.wudeno.j2cpp.template.TemplateLoader;
import ru.wudeno.j2cpp.util.NameUtil;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

public final class CppProjectGenerator {
    public Map<String, CppClassOutput> generate(OutputLayout layout, List<ClassModel> classes)
        throws IOException {
        TemplateLoader loader = new TemplateLoader();
        String runtime = loader.load("templates/native_runtime.hpp.tpl").render(Map.of());
        String numeric = loader.load("templates/numeric_runtime.hpp.tpl").render(Map.of());
        Template classTemplate = loader.load("templates/class.cpp.tpl");
        Template mainTemplate = loader.load("templates/main.cpp.tpl");
        String fingerprint = NameUtil.digest(runtime + numeric + mainTemplate.render(Map.of()));
        Map<String, CppClassOutput> outputs = new LinkedHashMap<>();
        CppClassGenerator generator = new CppClassGenerator();
        for (ClassModel model : classes) {
            if (outputs.containsKey(model.internalName()))
                throw new IllegalArgumentException("Duplicate native class: " + model.internalName());
            outputs.put(model.internalName(), generator.generate(layout, model, classTemplate, fingerprint));
        }
        String buildKey = NameUtil.digest(fingerprint + RuntimeClassProvider.sourceFingerprint()
            + outputs.values().stream().map(CppClassOutput::classKey).sorted().reduce("", String::concat));
        String runner = "ru/wudeno/j2cpp/runtime/generated/g" + buildKey + "/NativeRunner";
        outputs.replaceAll((name, o)
                               -> new CppClassOutput(o.internalName(), o.fileName(), o.classKey(), o.code(),
                                   o.bridges(), runner, o.bindings()));
        Files.createDirectories(layout.outputDir());
        Files.writeString(layout.runtimeHeader(), runtime, StandardCharsets.US_ASCII);
        Files.writeString(
            layout.outputDir().resolve("numeric_runtime.hpp"), numeric, StandardCharsets.US_ASCII);
        StringBuilder declarations = new StringBuilder(), entries = new StringBuilder(),
                      sources = new StringBuilder("    main.cpp\n");
        for (CppClassOutput output : outputs.values()) {
            Files.writeString(
                layout.outputDir().resolve(output.fileName()), output.code(), StandardCharsets.US_ASCII);
            String register = NameUtil.registerFunctionName(output.internalName());
            declarations.append("extern jlong ").append(register).append("(JNIEnv*, jclass);\n");
            entries.append("    { \"")
                .append(output.classKey())
                .append("\", &")
                .append(register)
                .append(" },\n");
            sources.append("    ").append(output.fileName()).append('\n');
        }
        Files.writeString(layout.jniOnLoadFile(),
            mainTemplate.render(Map.of("DECLARATIONS", declarations.toString(), "ENTRIES", entries.toString(),
                "REGISTER_SYMBOL", "Java_" + runner.replace("/", "_") + "_registerClass")),
            StandardCharsets.US_ASCII);
        Files.writeString(layout.cmakeFile(),
            loader.load("templates/CMakeLists.txt.tpl").render(Map.of("SOURCES", sources.toString())),
            StandardCharsets.US_ASCII);
        return Collections.unmodifiableMap(outputs);
    }
}

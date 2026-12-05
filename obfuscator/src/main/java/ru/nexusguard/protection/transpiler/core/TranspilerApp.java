package ru.nexusguard.protection.transpiler.core;

import ru.nexusguard.protection.transpiler.cli.Arguments;
import ru.nexusguard.protection.transpiler.generator.CppProjectGenerator;
import ru.nexusguard.protection.transpiler.model.ClassModel;

import org.objectweb.asm.tree.ClassNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class TranspilerApp {
    private final JarClassScanner classScanner;
    private final NativeMethodCollector methodCollector;
    private final CppProjectGenerator projectGenerator;
    private final JarTransformer jarTransformer;

    public TranspilerApp() {
        this(new JarClassScanner(),
                new NativeMethodCollector(),
                new CppProjectGenerator(),
                new JarTransformer(new NativeClassRewriter(), new RuntimeClassProvider()));
    }

    public TranspilerApp(JarClassScanner classScanner,
                         NativeMethodCollector methodCollector,
                         CppProjectGenerator projectGenerator,
                         JarTransformer jarTransformer) {
        this.classScanner = classScanner;
        this.methodCollector = methodCollector;
        this.projectGenerator = projectGenerator;
        this.jarTransformer = jarTransformer;
    }

    public void run(Arguments args) throws Exception {
        if (!Files.exists(args.inputJar())) {
            throw new IllegalArgumentException("Input jar not found: " + args.inputJar());
        }
        Path destination = args.outputDir().resolve(args.inputJar().getFileName()).toAbsolutePath().normalize();
        if (destination.equals(args.inputJar().toAbsolutePath().normalize())
                || Files.exists(destination) && Files.isSameFile(args.inputJar(), destination)) {
            throw new IllegalArgumentException("Output jar must differ from the input jar");
        }
        Files.createDirectories(args.outputDir());

        List<ClassSource> sources = classScanner.scan(args.inputJar());
        // Ambiguous multi-release interface definitions cannot justify static SAM dispatch.
        java.util.Map<String, ClassNode> symbols = new java.util.HashMap<>();
        java.util.Set<String> ambiguous = new java.util.HashSet<>();
        for (ClassSource source : sources) if (symbols.putIfAbsent(source.internalName(), source.node()) != null) ambiguous.add(source.internalName());
        ambiguous.forEach(symbols::remove);
        List<ClassModel> models = new ArrayList<>();
        for (ClassSource source : sources) {
            ClassNode node = source.node();
            ClassModel model = methodCollector.collect(node, symbols);
            if (model != null) {
                models.add(model);
            }
        }

        for (ClassModel model : models) {
            if (sources.stream().filter(s -> s.internalName().equals(model.internalName())).count() != 1)
                throw new IllegalArgumentException("Multi-release/duplicate native class is not supported: " + model.internalName());
        }
        var callerOptimization = new ru.nexusguard.protection.transpiler.generator.OwnedCounterLoopOptimizer()
                .optimize(args.inputJar(), symbols, models);
        OutputLayout layout = new OutputLayout(args.outputDir());
        var plans = projectGenerator.generate(layout, models);

        Path outputJar = args.outputDir().resolve(args.inputJar().getFileName());
        jarTransformer.transform(args.inputJar(), outputJar, plans, callerOptimization.classes());

        System.out.println("Translated classes: " + models.size());
        if (callerOptimization.loops() > 0) System.out.println("Optimized owned counter loops: " + callerOptimization.loops());
        System.out.println("C++ output written to " + layout.outputDir());
        System.out.println("Rewritten jar written to " + outputJar);
    }
}

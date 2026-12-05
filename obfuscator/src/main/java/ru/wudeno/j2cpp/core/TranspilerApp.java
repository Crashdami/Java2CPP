package ru.wudeno.j2cpp.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import ru.wudeno.j2cpp.cli.Arguments;
import ru.wudeno.j2cpp.generator.CppProjectGenerator;
import ru.wudeno.j2cpp.generator.OwnedCounterLoopOptimizer;

public final class TranspilerApp {
    private final JarClassScanner classScanner;
    private final CompilationPlanner planner;
    private final CppProjectGenerator projectGenerator;
    private final JarTransformer jarTransformer;

    public TranspilerApp() {
        this(new JarClassScanner(), new NativeMethodCollector(), new CppProjectGenerator(),
            new JarTransformer(new NativeClassRewriter(), new RuntimeClassProvider()));
    }

    public TranspilerApp(JarClassScanner classScanner, NativeMethodCollector methodCollector,
        CppProjectGenerator projectGenerator, JarTransformer jarTransformer) {
        this.classScanner = classScanner;
        this.planner = new CompilationPlanner(methodCollector);
        this.projectGenerator = projectGenerator;
        this.jarTransformer = jarTransformer;
    }

    public void run(Arguments args) throws IOException {
        Path outputJar = args.outputDir().resolve(args.inputJar().getFileName());
        validatePaths(args.inputJar(), outputJar);
        CompilationPlanner.Plan plan = planner.plan(classScanner.scan(args.inputJar()));
        var optimized = OwnedCounterLoopOptimizer.optimize(args.inputJar(), plan.symbols(), plan.models());
        OutputLayout layout = new OutputLayout(args.outputDir());
        var nativeClasses = projectGenerator.generate(layout, plan.models());
        jarTransformer.transform(args.inputJar(), outputJar, nativeClasses, optimized.classes());

        System.out.println("Translated classes: " + plan.models().size());
        if (optimized.loops() > 0)
            System.out.println("Optimized owned counter loops: " + optimized.loops());
        System.out.println("C++ output written to " + layout.outputDir());
        System.out.println("Rewritten jar written to " + outputJar);
    }

    private static void validatePaths(Path input, Path output) throws IOException {
        if (!Files.isRegularFile(input))
            throw new IllegalArgumentException("Input jar not found: " + input);
        if (input.toAbsolutePath().normalize().equals(output.toAbsolutePath().normalize())
            || Files.exists(output) && Files.isSameFile(input, output))
            throw new IllegalArgumentException("Output jar must differ from the input jar");
    }
}

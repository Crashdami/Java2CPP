package ru.wudeno.j2cpp.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.tree.ClassNode;
import ru.wudeno.j2cpp.model.ClassModel;

final class CompilationPlanner {
    private final NativeMethodCollector methodCollector;

    CompilationPlanner(NativeMethodCollector methodCollector) {
        this.methodCollector = methodCollector;
    }

    Plan plan(List<ClassSource> sources) {
        Map<String, Integer> counts = new HashMap<>();
        Map<String, ClassNode> symbols = new HashMap<>();
        for (ClassSource source : sources) {
            counts.merge(source.internalName(), 1, Integer::sum);
            symbols.put(source.internalName(), source.node());
        }
        symbols.keySet().removeIf(name -> counts.get(name) != 1);
        List<ClassModel> models = new ArrayList<>();
        for (ClassSource source : sources) {
            ClassModel model = methodCollector.collect(source.node(), symbols);
            if (model == null)
                continue;
            if (counts.get(model.internalName()) != 1)
                throw new IllegalArgumentException(
                    "Multi-release/duplicate native class is not supported: " + model.internalName());
            models.add(model);
        }
        return new Plan(models, symbols);
    }

    record Plan(List<ClassModel> models, Map<String, ClassNode> symbols) {
        Plan {
            models = List.copyOf(models);
            symbols = Map.copyOf(symbols);
        }
    }
}

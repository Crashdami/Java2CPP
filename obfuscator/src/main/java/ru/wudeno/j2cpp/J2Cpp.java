package ru.wudeno.j2cpp;

import ru.wudeno.j2cpp.cli.Arguments;
import ru.wudeno.j2cpp.cli.ArgumentsParser;
import ru.wudeno.j2cpp.core.TranspilerApp;

public final class J2Cpp {
    private J2Cpp() {}

    public static void main(String[] args) {
        Arguments parsed;
        try {
            parsed = ArgumentsParser.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            ArgumentsParser.printUsage();
            System.exit(1);
            return;
        }

        try {
            new TranspilerApp().run(parsed);
        } catch (Exception e) {
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }
}

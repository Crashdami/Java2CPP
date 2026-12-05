package ru.wudeno.j2cpp.runtime;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

final class NativeLibrary {
    private static boolean loaded;
    private NativeLibrary() {}

    static synchronized void load() {
        if (loaded)
            return;
        try (InputStream input = NativeLibrary.class.getResourceAsStream("library.dll")) {
            if (input == null)
                throw new IllegalStateException(
                    "J2CPP native library not found. Build C++ and repack the original jar.");
            Path directory = Files.createTempDirectory("j2cpp-native-");
            directory.toFile().deleteOnExit();
            Path library = Files.createTempFile(directory, "library-", ".dll");
            library.toFile().deleteOnExit();
            Files.copy(input, library, StandardCopyOption.REPLACE_EXISTING);
            System.load(library.toAbsolutePath().toString());
            loaded = true;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to extract J2CPP native library", e);
        }
    }
}

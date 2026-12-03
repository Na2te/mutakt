package dev.mutakt.compiler;

import org.jetbrains.annotations.NotNull;

/** Java member calls and overloads used by the Kotlin compiler tests. */
public final class JavaStrings {
    private JavaStrings() {
    }

    public static @NotNull String lyingNotNull() {
        return null;
    }

    public static boolean enabled(String key) {
        return true;
    }

    public static boolean enabled(Object key) {
        return false;
    }

    public static void observe(Object key) {}
}

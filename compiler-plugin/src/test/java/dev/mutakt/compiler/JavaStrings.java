package dev.mutakt.compiler;

import org.jetbrains.annotations.NotNull;

/** Kotlin 테스트 소스에서 호출하는 Java 오버로드와 널을 돌려주는 `@NotNull` 메서드. */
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

    public static boolean checked(@NotNull String key) {
        return true;
    }

    public static boolean checked(Object key) {
        return false;
    }

    public static boolean serial(java.io.Serializable key) {
        return true;
    }

    public static boolean serial(Object key) {
        return false;
    }

    public static void observe(Object key) {}
}

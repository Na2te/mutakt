package dev.mutakt.compiler;

import org.jetbrains.annotations.NotNull;

/** `@NotNull`이라면서 널을 돌려주는 Java 실수 메서드. 테스트가 컴파일하는 Kotlin 소스가 부름. */
public final class JavaNumbers {
    private JavaNumbers() {
    }

    public static @NotNull Double lyingNotNullDouble() {
        return null;
    }

    public static @NotNull Float lyingNotNullFloat() {
        return null;
    }
}

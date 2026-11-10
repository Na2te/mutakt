package dev.mutakt.compiler;

import org.jetbrains.annotations.NotNull;

/** `@NotNull`이라면서 널을 돌려주는 Java 메서드. 테스트가 컴파일하는 Kotlin 소스가 부름. */
public final class JavaStrings {
    private JavaStrings() {
    }

    public static @NotNull String lyingNotNull() {
        return null;
    }
}

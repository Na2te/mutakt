package dev.mutakt.compiler;

import org.jetbrains.annotations.NotNull;

/** 테스트가 컴파일하는 Kotlin 소스에서 플랫폼 타입과 널이 아닌 타입의 수신자를 비교함. */
public final class JavaReceivers {
    public void runWith(String value) {
    }

    public static JavaReceivers make(boolean missing) {
        return missing ? null : new JavaReceivers();
    }

    public static Integer boxed(boolean missing) {
        return missing ? null : 1;
    }

    public static Boolean flag(boolean missing) {
        return missing ? null : Boolean.TRUE;
    }

    public static @NotNull Boolean boxedFlag(boolean value) {
        return value;
    }
}

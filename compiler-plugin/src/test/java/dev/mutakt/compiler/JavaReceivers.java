package dev.mutakt.compiler;

/** 널일 수 있는 값을 플랫폼 타입으로 돌려주는 Java 메서드. 테스트가 컴파일하는 Kotlin 소스가 받는 쪽으로 씀. */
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
}

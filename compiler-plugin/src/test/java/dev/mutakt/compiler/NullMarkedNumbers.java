package dev.mutakt.compiler;

import java.util.Collections;
import java.util.List;
import org.jspecify.annotations.NullMarked;

/** 널 표시를 어긴 Java 컬렉션. 원래 빌드의 언박싱 시점을 변이 빌드에서도 지켜야 함. */
@NullMarked
public final class NullMarkedNumbers {
    public static List<@org.jspecify.annotations.Nullable Double> nullableDoubles() {
        return Collections.singletonList(null);
    }
    private NullMarkedNumbers() {}

    public static List<Double> doubles() { return Collections.singletonList(null); }
    public static List<Float> floats() { return Collections.singletonList(null); }
}

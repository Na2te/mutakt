package dev.mutakt.compiler;

public final class JavaUnitCalls {
    public static final StringBuilder log = new StringBuilder();
    public static void record(int value) { log.append(value); }
}

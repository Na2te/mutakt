package dev.mutakt.compiler;

public class JavaFieldFixture {
    public final int number;

    public JavaFieldFixture(int number) {
        this.number = number;
    }

    public static JavaFieldFixture at(int number) {
        return new JavaFieldFixture(number);
    }

    public static final class Child extends JavaFieldFixture {
        public final int number;

        public Child() {
            super(7);
            number = 11;
        }
    }
}

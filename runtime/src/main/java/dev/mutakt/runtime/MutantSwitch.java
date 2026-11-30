package dev.mutakt.runtime;

import java.lang.invoke.SwitchPoint;

/**
 * 변이체 스위치. 변이를 넣은 코드가 변이 지점마다 {@link #isGeneratedMutantActive}로 켜진 변이체인지 물음.
 *
 * <p>{@code -Pmutakt=true}일 때 사용자 모듈의 클래스패스에 들어가서 의존성 없이 Java로 씀. Kotlin으로 쓰면
 * kotlin-stdlib 의존성이 따라 들어가 사용자가 고정한 stdlib 버전을 변이 빌드에서만 올림.
 */
public final class MutantSwitch {
    /** JVM 시작 때 켤 변이체 번호를 받는 시스템 프로퍼티 이름. */
    public static final String MUTANT_PROPERTY = "mutakt.mutant";

    /** 켤 변이체 번호를 받는 환경 변수 이름. 시스템 프로퍼티와 달리 테스트가 띄운 하위 프로세스에도 이어짐. */
    public static final String MUTANT_ENV = "MUTAKT_MUTANT";

    /** 아무 변이체도 켜지 않았을 때의 {@link #getActiveMutant()} 값. */
    public static final String NO_MUTANT = "";

    /** A runner fork normally keeps its initial selection for its entire lifetime. */
    private static final ActiveMutant STARTUP =
        parse(initialMutant(System.getProperty(MUTANT_PROPERTY), System.getenv(MUTANT_ENV)));
    private static final int STARTUP_INDEX = STARTUP == null ? -1 : STARTUP.index;
    // Generated gates pass literal module names and indexes. JITs can specialize these constants at each call site.
    private static final String STARTUP_MODULE = STARTUP == null ? null : STARTUP.module.intern();
    private static final SwitchPoint STARTUP_SELECTION = new SwitchPoint();
    private static volatile ActiveMutant active = STARTUP;

    private static ActiveMutant currentSelection() {
        return STARTUP_SELECTION.hasBeenInvalidated() ? active : STARTUP;
    }

    private MutantSwitch() {
    }

    /**
     * 지금 켜진 변이체 번호. {@code <모듈 경로>#<모듈 안 순번>} 꼴임({@code :app#3}).
     *
     * <p>러너는 실행마다 테스트 JVM을 새로 띄우며 {@link #MUTANT_PROPERTY}와 {@link #MUTANT_ENV}로 번호를 넘기고, JVM이
     * 시작할 때 그 번호가 이 값이 됨.
     * @return 활성 변이체 번호. 켜진 변이체가 없으면 빈 문자열
     */
    public static String getActiveMutant() {
        ActiveMutant current = currentSelection();
        return current == null ? NO_MUTANT : current.module + "#" + current.index;
    }

    /**
     * 켤 변이체를 바꿈. {@link #getActiveMutant()}의 꼴이 아니거나 {@code null}이면 아무것도 켜지 않음.
     *
     * <p>운영 코드는 부르지 않음. JVM 하나에서 변이체를 바꿔 가며 확인하는 테스트 때문에 열어 둠.
     * @param id 켤 변이체 번호 또는 아무것도 켜지 않을 때 빈 문자열({@code null}도 같음)
     */
    public static void setActiveMutant(String id) {
        active = parse(id);
        // Publish the transition to every thread, including code already compiled with the startup selection.
        if (!STARTUP_SELECTION.hasBeenInvalidated()) {
            SwitchPoint.invalidateAll(new SwitchPoint[] {STARTUP_SELECTION});
        }
    }

    /**
     * 모듈 {@code module}의 {@code index}번 변이체가 켜져 있는지 알려 줌.
     *
     * @param module 변이체가 속한 모듈의 식별자
     * @param index 모듈 안에서 매긴 변이체 순번
     * @return 해당 모듈과 순번의 변이체가 현재 켜져 있으면 참
     */
    public static boolean isMutantActive(String module, int index) {
        return isGeneratedMutantActive(module, index);
    }

    /** Checks whether to evaluate the instrumented conditions of an enum switch.
     * @param module module that owns the instrumented code
     * @return whether a mutation in this module is active
     */
    public static boolean hasActiveMutant(String module) {
        ActiveMutant current = currentSelection();
        return current != null && current.module.equals(module);
    }

    /**
     * Compiler emission marker. Its two literal operands also identify the mutation in the final class files.
     * @param module module that owns the mutation
     * @param index index in the module
     * @return whether this mutation is active
     */
    public static boolean isGeneratedMutantActive(String module, int index) {
        if (!STARTUP_SELECTION.hasBeenInvalidated()) {
            return index == STARTUP_INDEX && STARTUP_MODULE != null && STARTUP_MODULE.equals(module);
        }
        ActiveMutant current = active;
        return current != null && current.index == index && current.module.equals(module);
    }

    /**
     * Selects a synchronous suspend result using the same erased JVM representation as its caller.
     * The original operand is evaluated once, including when its replacement is selected.
     * @param <T> Kotlin return type
     * @param value original result
     * @param replace whether the return mutation is selected
     * @param replacement result of the selected mutation
     * @return the selected result
     */
    public static <T> T selectSuspendResult(T value, boolean replace, T replacement) {
        return replace ? replacement : value;
    }

    /**
     * Selects an erased inline result while preserving Kotlin's suspended signal.
     * @param <T> Kotlin return type
     * @param value original result
     * @param replace whether the return mutation is selected
     * @param replacement result of the selected mutation
     * @param suspended Kotlin's coroutine suspension marker
     * @return the original marker or the selected result
     */
    public static <T> T selectSuspendResultKeepingMarker(T value, boolean replace, T replacement, Object suspended) {
        return value == suspended ? value : selectSuspendResult(value, replace, replacement);
    }

    /**
     * JVM 시작 때 켤 변이체 번호. 시스템 프로퍼티가 없을 때만 환경 변수를 봄.
     *
     * <p>프로퍼티가 먼저라서 테스트가 하위 프로세스에 {@code -Dmutakt.mutant=}를 주면 그 프로세스만 변이체 없이 돎.
     */
    static String initialMutant(String property, String environment) {
        if (property != null) return property;
        return environment == null ? NO_MUTANT : environment;
    }

    /**
     * 번호를 {@code <모듈 경로>#<순번>}으로 읽음. 모듈 경로는 비어 있거나 {@code #}을 담아도 되고, 순번은 마지막 {@code #}
     * 뒤의 십진 정수임. 순번은 ASCII 숫자만이고 {@code Int} 범위이며 0 말고는 0으로 시작하지 않음. 부호·공백·앞 0이 있으면
     * {@link #getActiveMutant()}가 돌려주는 번호와 다른 변이체를 켜게 되므로 아무것도 켜지 않음.
     */
    private static ActiveMutant parse(String id) {
        if (id == null) return null;
        int separator = id.lastIndexOf('#');
        if (separator < 0) return null;
        String suffix = id.substring(separator + 1);
        try {
            int index = Integer.parseInt(suffix);
            if (index < 0 || !Integer.toString(index).equals(suffix)) return null;
            return new ActiveMutant(id.substring(0, separator), index);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /** 켜진 변이체. 경로와 순번을 나눠 둬서, 변이 지점에서 순번부터 비교할 수 있음. */
    private static final class ActiveMutant {
        final String module;
        final int index;

        ActiveMutant(String module, int index) {
            this.module = module;
            this.index = index;
        }
    }
}

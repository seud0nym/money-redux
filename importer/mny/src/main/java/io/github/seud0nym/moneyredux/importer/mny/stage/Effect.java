package io.github.seud0nym.moneyredux.importer.mny.stage;

/** Quantity effect of an investment activity code, as logged by the value search. */
public enum Effect {
    REMOVE, NONE, ADD;

    public static Effect of(int sign) {
        return sign < 0 ? REMOVE : sign == 0 ? NONE : ADD;
    }
}

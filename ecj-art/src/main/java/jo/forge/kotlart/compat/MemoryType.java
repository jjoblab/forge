package jo.forge.kotlart.compat;

/** Shim de {@code java.lang.management.MemoryType} : seules les constantes citées existent. */
public final class MemoryType {

    /** Les pools tas (le compilateur ne compare qu'à cette constante). */
    public static final MemoryType HEAP = new MemoryType();

    /** Les pools hors tas (symétrie JDK, jamais citée par le compilateur). */
    public static final MemoryType NON_HEAP = new MemoryType();

    private MemoryType() {
    }
}

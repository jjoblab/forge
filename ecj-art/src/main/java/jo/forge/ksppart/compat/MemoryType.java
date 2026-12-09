package jo.forge.ksppart.compat;

/**
 * Shim de {@code java.lang.management.MemoryType} pour ART : le type d'un
 * pool mémoire (tas ou hors tas) — la paire de constantes de l'API.
 */
public enum MemoryType {

    /** Le tas. */
    HEAP,

    /** Hors tas. */
    NON_HEAP
}

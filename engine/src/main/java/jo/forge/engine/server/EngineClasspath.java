package jo.forge.engine.server;

/**
 * Le classpath du moteur, tel qu'il doit être transmis à un processus enfant
 * de compilation (fourche ECJ, travailleur chaud).
 *
 * <p>Dans le lancement historique, le moteur vit dans son propre
 * {@code app_process} et {@code System.getProperty("java.class.path")} EST le
 * classpath des jars dexés du moteur. Dans un lancement EN PROCESSUS (le
 * moteur chargé par un hôte dans un {@code DexClassLoader} — la décision D-01
 * reconsidérée sur le terrain), {@code java.class.path} est le classpath de
 * l'application hôte, qui ne contient PAS les jars du moteur : le fourche
 * lançait alors un enfant incapable de trouver {@code HeadlessCompilerFork}.
 * L'hôte en processus pose ici le classpath réel du moteur avant de démarrer
 * le serveur ; hors processus, la valeur reste {@code null} et le classpath
 * système sert.</p>
 */
public final class EngineClasspath {

    /** Le classpath posé par l'hôte en processus, ou {@code null}. */
    private static volatile String classpath;

    private EngineClasspath() {
    }

    /**
     * Pose le classpath du moteur pour les processus enfants.
     *
     * @param value le classpath (séparé par {@code File.pathSeparator}), ou
     *              {@code null} pour revenir au classpath système.
     */
    public static void set(String value) {
        classpath = value;
    }

    /**
     * Le classpath à donner aux enfants de compilation : celui posé par
     * l'hôte en processus, sinon {@code java.class.path}.
     *
     * @return le classpath, jamais nul (peut être vide si la propriété l'est).
     */
    public static String classpath() {
        String value = classpath;
        return value == null || value.isBlank()
                ? System.getProperty("java.class.path", "")
                : value;
    }
}

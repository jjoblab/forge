package jo.forge.bench;

/**
 * Les codes de scénario du banc de performances (chantier 0 de la feuille de
 * route) — des scénarios FIXES, rejoués à l'identique d'une exécution à
 * l'autre, sur les projets d'exemples du dépôt.
 *
 * <p>Chaque code porte son sens ; l'applicabilité dépend du projet (un projet
 * Java pur n'a pas de scénario Kotlin — voir {@link BenchProject}).</p>
 */
public enum CodeScenario {

    /** Build à froid : caches vidés, moteur fraîchement lancé. */
    S1("Build à froid (caches vidés, moteur fraîchement lancé)"),

    /** Build sans modification : tout doit être À JOUR. */
    S2("Build sans modification"),

    /** Modification d'un corps de méthode dans un fichier Java d'un module feuille. */
    S3("Modification d'un corps de méthode (Java, module feuille)"),

    /** Même modification dans un fichier Kotlin. */
    S4("Modification d'un corps de méthode (Kotlin)"),

    /** Modification d'une signature publique dans un module dont d'autres dépendent. */
    S5("Modification d'une signature publique (module consommé)"),

    /** Modification d'une ressource ({@code strings.xml}). */
    S6("Modification d'une ressource (strings.xml)"),

    /** Ajout d'une dépendance Maven. */
    S7("Ajout d'une dépendance Maven");

    private final String meaning;

    CodeScenario(String meaning) {
        this.meaning = meaning;
    }

    /** Le sens lisible du scénario (français, affiché dans les rapports). */
    public String meaning() {
        return meaning;
    }

    /** Analyse un code (« S3 »), insensible à la casse ; null si inconnu. */
    public static CodeScenario of(String code) {
        if (code == null) {
            return null;
        }
        for (CodeScenario scenario : values()) {
            if (scenario.name().equalsIgnoreCase(code.trim())) {
                return scenario;
            }
        }
        return null;
    }
}

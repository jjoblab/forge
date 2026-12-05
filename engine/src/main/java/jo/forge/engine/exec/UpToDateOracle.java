package jo.forge.engine.exec;

import jo.forge.engine.tasks.Task;

/**
 * Oracle d'up-to-date : décide si une tâche doit réellement s'exécuter.
 *
 * <p>Implémentation par défaut : jamais à jour (tout s'exécute). L'implémentation à
 * empreintes (magasin persistant, décision D-12) arrive avec l'étape 7 de la Phase 4
 * et remplace la valeur par défaut au câblage du serveur de build.</p>
 */
public interface UpToDateOracle {

    /**
     * La cause d'une décision d'exécution (constat §5 du rapport
     * d'analyse) : Gradle dit « Task ':x' is not up-to-date because: … » —
     * Forge la dit aussi, typée.
     */
    enum Cause {
        /** Aucun passage réussi enregistré (ou enregistrement illisible). */
        FIRST_RUN,
        /** Une entrée (fichier, répertoire) a changé depuis le dernier passage. */
        INPUT_CHANGED,
        /** Une propriété de la tâche a changé (dépôts, version…). */
        PROPERTY_CHANGED,
        /** Une sortie déclarée n'existe plus. */
        OUTPUT_MISSING,
        /** La tâche est à jour : aucune cause. */
        UP_TO_DATE
    }

    /**
     * La décision d'exécution d'une tâche : à jour ou non, et la CAUSE —
     * l'exécuteur l'émet en INFO sous l'en-tête de la tâche (« Raison :
     * entrée modifiée — src/Foo.java »).
     *
     * @param upToDate la tâche peut être sautée.
     * @param cause    la cause de la décision.
     * @param detail   le détail (chemin de l'entrée, clé de la propriété) —
     *                 vide quand la cause n'en porte pas.
     */
    record Decision(boolean upToDate, Cause cause, String detail) {

        /** Une tâche à jour. */
        public static Decision ready() {
            return new Decision(true, Cause.UP_TO_DATE, "");
        }

        /** Une tâche à exécuter, avec sa cause et son détail. */
        public static Decision run(Cause cause, String detail) {
            return new Decision(false, cause, detail);
        }
    }

    /** Oracle qui exécute toujours tout (par défaut). */
    UpToDateOracle ALWAYS_RUN = new UpToDateOracle() {
        @Override
        public boolean isUpToDate(Task task) {
            return false;
        }

        @Override
        public void recordSuccess(Task task) {
            // Rien à retenir.
        }
    };

    /**
     * Indique si la tâche est à jour (entrées inchangées depuis le dernier passage
     * réussi ET sorties toujours présentes).
     *
     * @param task la tâche examinée.
     * @return {@code true} si elle peut être sautée.
     */
    boolean isUpToDate(Task task);

    /**
     * La décision COMPLÈTE : à jour ou non, et la cause lisible (constat §5).
     * Implémentation par défaut : la réponse booléenne, sans cause — les
     * implémentations qui connaissent les raisons (magasin à empreintes)
     * la spécialisent.
     *
     * @param task la tâche examinée.
     * @return la décision (jamais nulle).
     */
    default Decision decisionOf(Task task) {
        return isUpToDate(task)
                ? Decision.ready() : Decision.run(Cause.FIRST_RUN, "");
    }

    /**
     * Enregistre un passage réussi (empreintes des entrées, sorties déclarées).
     *
     * @param task la tâche réussie.
     */
    void recordSuccess(Task task);
}

package jo.forge.engine.pipeline.java;

import jo.forge.api.BuildEvent;
import jo.forge.engine.exec.OperationIds;
import jo.forge.engine.tasks.TaskContext;

/**
 * L'opération TOOL de la trace (chantier 1 de la feuille de route) : le temps
 * passé dans un OUTIL de compilation — ECJ, kotlinc, KSP — et le chemin qui
 * l'a servi, travailleur chaud ou chemin historique.
 *
 * <p><b>Pourquoi cette opération existait sans émetteur</b> :
 * {@code OperationKind.TOOL} est défini depuis le protocole 12 (l'arbre
 * d'opérations) mais aucune tâche ne l'émettait — les compilateurs étaient
 * invisibles dans la trace entre le début et la fin de leur tâche. Le
 * travailleur chaud (chantier 1) donne ENFIN quelque chose à y lire :
 * {@code worker=chaud|froid}, le temps d'attente dans la voie unique, la
 * compilation côté travailleur, la taille des caches.</p>
 *
 * <p><b>Le rapport du fil</b> : {@link CompilerWorker#dernierRapport()} dit
 * le dernier passage DU TRAVAILLEUR sur le fil appelant — chaque tâche
 * s'exécute sur son fil de l'exécuteur et ses compilations sont synchrones :
 * le rapport lu juste après l'appel est bien celui de CE passage (null si le
 * travailleur n'a pas servi — repli historique sans passage, la compilation
 * fut interne au moteur).</p>
 *
 * <p>Règle 1 de l'arbre : tout début a une issue — la fermeture passe en
 * ÉCHEC avec la cause lisible si l'outil a jeté.</p>
 */
final class OutilTrace {

    private OutilTrace() {
        // Deux méthodes statiques seulement.
    }

    /**
     * Ouvre l'opération TOOL d'un outil de compilation.
     *
     * @param context  le contexte du build.
     * @param taskName le nom de la tâche qui invoque l'outil.
     * @param outil    l'outil ({@code ecj}, {@code kotlinc}, {@code ksp}).
     * @return l'identifiant de l'opération ouverte (à passer à
     *         {@link #fermer}).
     */
    static long ouvrir(TaskContext context, String taskName, String outil) {
        long id = OperationIds.next();
        context.operations().accept(new BuildEvent.OperationStarted(
                context.buildId(), System.currentTimeMillis(), id,
                context.operationId(), BuildEvent.OperationKind.TOOL,
                outil, taskName, ""));
        return id;
    }

    /**
     * Clot l'opération TOOL : l'issue de la compilation et, dans les détails
     * de l'ouverture de fermeture, le chemin servi ({@code worker=chaud} ou
     * {@code worker=froid}) avec l'attente, la compilation et les caches.
     *
     * @param context    le contexte du build.
     * @param id         l'identifiant ouvert par {@link #ouvrir}.
     * @param outil      l'outil (pour la progression de la fermeture).
     * @param echec      la cause d'un échec, ou {@code null} si réussite.
     * @param reussite   {@code true} si la compilation a réussi.
     */
    static void fermer(TaskContext context, long id, String outil,
                       boolean reussite, Throwable echec) {
        CompilerWorker.Rapport rapport = CompilerWorker.dernierRapport();
        String details = rapport == null
                ? "worker=froid"
                : "worker=" + rapport.chemin()
                        + ", attente " + rapport.attenteMs() + " ms"
                        + ", compilation " + rapport.compilationMs() + " ms"
                        + (rapport.lecteurs() > 0
                                ? ", caches " + rapport.lecteurs() + " lecteurs"
                                  + " / " + rapport.jars() + " jars"
                                : "");
        context.operations().accept(new BuildEvent.OperationProgress(
                context.buildId(), System.currentTimeMillis(), id,
                0, 0, BuildEvent.ProgressUnit.ITEMS, details));
        context.operations().accept(new BuildEvent.OperationFinished(
                context.buildId(), System.currentTimeMillis(), id,
                reussite ? BuildEvent.OperationOutcome.SUCCESS
                        : BuildEvent.OperationOutcome.FAILED,
                0, echec == null ? "" : causeReadable(echec)));
        CompilerWorker.oublierRapport();
    }

    /** La cause lisible d'un échec (jamais nulle). */
    private static String causeReadable(Throwable echec) {
        return echec.getMessage() == null
                ? echec.getClass().getSimpleName() : echec.getMessage();
    }
}

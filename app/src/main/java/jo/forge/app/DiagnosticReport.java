package jo.forge.app;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Rapport de diagnostic assemblé par la coquille : tout ce qu'il faut pour déboguer un
 * build à distance, en un seul texte copiable ou partageable.
 *
 * <p>Sections : contexte (versions, appareil, projet, résumé), journal du build tel
 * qu'affiché, journal du moteur (stderr capturé par le client — la seule trace qui
 * survit à une mort brutale du processus), écroulements de la coquille (exceptions
 * non attrapées, écrites avant la fermeture du processus — un « force close » y
 * laisse sa pile d'appels), et dernière trace JSON écrite par le moteur si un build
 * s'est terminé.</p>
 *
 * <p>Absence de trace : « le build ne s'est pas terminé » n'est qu'UNE cause — la
 * réimportation des exemples supprime le dossier projet, traces comprises (rapport
 * appareil du 2026-11-20 : un build réussi s'y affichait comme jamais terminé).
 * Le message cite les deux causes ; le journal du build porte depuis v0.2.8 son
 * propre verdict final, qui départage.</p>
 *
 * <p>Classe volontairement sans dépendance Android (données passées en texte) :
 * testable sur JVM comme les autres classes pures de la coquille.</p>
 */
public final class DiagnosticReport {

    /** Taille maximale de la trace incluse (caractères) : le presse-papiers n'est pas un dépôt. */
    public static final int LIMIT_TRACE = 128 * 1024;

    /** Contexte du rapport : versions, appareil, projet, résumé du dernier build. */
    public record Context(String versionShell, int versionCode, String versionEngine,
                           Integer codeExitedEngine, String versionAndroid, int sdk,
                           String abi, long memoryTotalMo, String model,
                           String pathProject, String summaryBuild) {
    }

    /** Dernière trace de build trouvée (nom de fichier et contenu JSON). */
    public record TraceLast(String name, String contenu) {
    }

    /** Horodatage lisible du rapport. */
    private static final DateTimeFormatter HORODATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private DiagnosticReport() {
    }

    /**
     * Assemble le rapport complet.
     *
     * @param contexte      versions, appareil, projet, résumé.
     * @param journalBuild  lignes du journal de build affiché (éventuellement vide).
     * @param journalMoteur lignes de stderr du moteur (éventuellement vide).
     * @param journalCrash  lignes du journal d'écroulements de la coquille
     *                      (éventuellement vide).
     * @param trace         dernière trace JSON du projet (null si aucune).
     * @return le rapport en texte brut.
     */
    public static String composer(Context context, List<String> logBuild,
                                  List<String> logEngine, List<String> logCrash,
                                  TraceLast trace) {
        StringBuilder report = new StringBuilder();
        report.append("Rapport de diagnostic Forge\n");
        report.append("Généré le ").append(LocalDateTime.now().format(HORODATE)).append('\n');
        report.append("Coquille : ").append(context.versionShell())
                .append(" (versionCode ").append(context.versionCode()).append(")\n");
        report.append("Moteur : ").append(context.versionEngine())
                .append(" — code de sortie : ")
                .append(describeCodeExited(context.codeExitedEngine())).append('\n');
        report.append("Appareil : ").append(context.versionAndroid())
                .append(" (SDK ").append(context.sdk()).append("), ")
                .append(context.abi()).append(", ")
                .append(context.memoryTotalMo()).append(" Mo, ")
                .append(context.model()).append('\n');
        report.append("Projet : ").append(context.pathProject()).append('\n');
        report.append("Résumé : ").append(context.summaryBuild()).append("\n\n");
        section(report, "Journal du build", logBuild);
        section(report, "Journal du moteur (stderr)", logEngine);
        section(report, "Écroulements de la coquille", logCrash);
        report.append("--- Dernière trace ");
        if (trace == null) {
            report.append("---\n(aucune — le build ne s'est pas terminé, ou le projet "
                    + "a été réimporté depuis : la réimportation efface les traces)\n");
        } else {
            report.append('(').append(trace.name()).append(") ---\n");
            report.append(truncate(trace.contenu())).append('\n');
        }
        return report.toString();
    }

    /**
     * Texte lisible d'un code de sortie de moteur.
     *
     * <p>Conventions Unix mêlées selon la VM : 0 = arrêt propre ; négatif = mort par
     * signal (le tueur de mémoire du système laisse -9) ; 128+n = mort par le signal n
     * (convention shell) ; autre positif = sortie explicite du programme.</p>
     *
     * @param code le code (null tant que le processus vit).
     * @return la description en français.
     */
    public static String describeCodeExited(Integer code) {
        if (code == null) {
            return "inconnu (processus encore vivant ou code non encore publié)";
        }
        if (code == 0) {
            return "0 (arrêt propre)";
        }
        if (code < 0) {
            return code + " (tué par le signal " + (-code)
                    + " — souvent le tueur de mémoire du système)";
        }
        if (code > 128 && code < 256) {
            return code + " (mort probable par le signal " + (code - 128) + ")";
        }
        return code + " (sortie explicite du moteur)";
    }

    /**
     * Écrit une section titrée ; vide = « (vide) ».
     */
    private static void section(StringBuilder report, String title, List<String> lines) {
        report.append("--- ").append(title).append(" ---\n");
        if (lines == null || lines.isEmpty()) {
            report.append("(vide)\n\n");
            return;
        }
        for (String line : lines) {
            report.append(line).append('\n');
        }
        report.append('\n');
    }

    /**
     * Tronque un contenu long en marquant la coupure.
     */
    private static String truncate(String contenu) {
        if (contenu.length() <= LIMIT_TRACE) {
            return contenu;
        }
        return contenu.substring(0, LIMIT_TRACE) + "\n… (tronquée à " + LIMIT_TRACE
                + " caractères)";
    }
}

package jo.forge.bench;

import java.nio.file.Path;
import java.util.List;

/**
 * Les options d'une exécution du banc — analysées par {@link BenchMain},
 * consommées par {@link Banc}.
 *
 * @param exemples    le répertoire {@code examples/} du dépôt (sources des projets).
 * @param projets     les projets à mesurer, dans l'ordre.
 * @param scenarios   les scénarios demandés (null/vidé = tous).
 * @param travail     le répertoire de travail (copies des projets, jamais les sources).
 * @param forgeHome   le répertoire moteur ({@code FORGE_ENGINE_DIR} du moteur
 *                    lancé : caches partagés, composants).
 * @param sortie      le répertoire des rapports ({@code bench/resultats/}).
 * @param appareil    le nom de l'appareil dans le rapport (ex. {@code ci-jvm},
 *                    {@code pixel-7}).
 * @param tasMoteurMo le tas de la VM moteur (Mo).
 * @param delaiMaxS   le délai maximal d'un build (secondes).
 * @param modeCi      mode CI : comparaison à la référence et code de sortie dédié.
 * @param reference   le fichier de référence CI (mode CI seul).
 * @param actualiserReference écrire le rapport courant COMME référence (job
 *                    bench-baseline de la CI, jamais à la main).
 */
public record OptionsBanc(Path exemples, List<ProjetBanc> projets,
                          List<CodeScenario> scenarios, Path travail, Path forgeHome,
                          Path sortie, String appareil, int tasMoteurMo,
                          long delaiMaxS, boolean modeCi, Path reference,
                          boolean actualiserReference) {
}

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
 * @param sortie      le répertoire des rapports ({@code bench/results/}).
 * @param appareil    le nom de l'appareil dans le rapport (ex. {@code ci-jvm},
 *                    {@code pixel-7}).
 * @param engineHeapMb le tas de la VM moteur (Mo).
 * @param maxDurationS   le délai maximal d'un build (secondes).
 * @param ciMode      mode CI : comparaison à la référence et code de sortie dédié.
 * @param reference   le fichier de référence CI (mode CI seul).
 * @param updateReference écrire le rapport courant COMME référence (job
 *                    bench-baseline de la CI, jamais à la main).
 */
public record BenchOptions(Path examples, List<BenchProject> projects,
                          List<CodeScenario> scenarios, Path work, Path forgeHome,
                          Path output, String device, int engineHeapMb,
                          long maxDurationS, boolean ciMode, Path reference,
                          boolean updateReference) {
}

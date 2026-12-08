/**
 * Shims de remplacement du paquet {@code java.lang.management} pour le
 * compilateur Kotlin (kotlin-compiler-embeddable) dexé sur ART — correctif de
 * l'issue forge #2 (« Failed resolution of: Ljava/lang/management/
 * ManagementFactory; », rapports appareil du 2026-12-07).
 *
 * <p>{@code java.lang.management} est une API JVM de bureau : {@code java.*}
 * ne peut pas être défini dans un dex (réservé au chargeur de démarrage), la
 * voie du stub est donc fermée — le patcheur ASM de ce module REMPLACE les
 * références par ces shims (liste versionnée
 * {@code liste-shims-kotlin-2.2.10.txt}). Les shims sont embarqués dans le jar
 * du compilateur patché et offrent des valeurs NEUTRES : aucun GC, aucun
 * pool mémoire, aucun fil (les conventions JDK « -1 = non supporté » et
 * tableaux vides sont respectées).</p>
 *
 * <p>Seules les classes qui référencent le paquet amont sont réécrites
 * (quatre dans la 2.2.10 : {@code BuildMetricsReporterKt},
 * {@code PerformanceManager}, {@code LowMemoryWatcherManager$2},
 * {@code ThreadDumper}). {@code javax.management.NotificationEmitter} est
 * aussi remappé : le watcher mémoire caste le {@code MemoryMXBean} vers cette
 * interface — les interfaces {@code NotificationListener} et
 * {@code NotificationFilter} qu'elle cite restent javax (elles sont déjà
 * livrées dans le composant par la surface javax du packager).</p>
 */
package jo.forge.kotlart.compat;

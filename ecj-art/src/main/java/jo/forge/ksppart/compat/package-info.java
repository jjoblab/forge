/**
 * Les shims du frontal KSP pour ART (décision D-42 étendue au composant
 * {@code ksp}, mission « parler Gradle » 2026-12-09) : le frontal autonome
 * KSP2 ({@code symbol-processing-aa-embeddable:2.2.10-2.0.2}) embarque la
 * plateforme IntelliJ RELOCALISÉE ({@code ksp.com.intellij.*}) qui
 * référence des API JVM absentes d'ART — {@code java.awt.EventQueue} tuait
 * {@code di:kspKotlin} sur l'appareil ({@code NoClassDefFoundError}, rapport
 * du 2026-12-09).
 *
 * <p>Même savoir-faire que {@code jo.forge.kotlart.compat} (le patch du
 * compilateur Kotlin) avec UNE différence assumée : ce paquet est
 * AUTO-SUFFISANT — il ne référence AUCUN type {@code javax.*} (le composant
 * KSP n'a pas de surface javax servie par ailleurs, contrairement au
 * composant compilateur). La liste versionnée qui pilèle les remaps vit
 * dans {@code jo/forge/ksppart/liste-shims-ksp-2.2.10-2.0.2.txt} ; toute
 * montée de version du frontal exige un NOUVEAU SCAN et sa révision.</p>
 */
package jo.forge.ksppart.compat;

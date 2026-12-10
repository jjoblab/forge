package jo.forge.ecjart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Test d'intégration du correctif frontal KSP (rapport appareil du
 * 2026-12-09, projet kotlin-hilt : « NoClassDefFoundError: Failed resolution
 * of: Ljava/awt/EventQueue; » dans ksp.com.intellij.util.ui.EDT ←
 * KotlinSymbolProcessing.maybeRunInWriteAction).
 *
 * Le VRAI jar symbol-processing-aa-embeddable 2.2.10-2.0.2 est patché (garde
 * ciblée, shims auto-suffisants `jo.forge.ksppart.compat` — aucun type
 * javax : le composant n'a pas de surface javax), puis : re-scan ciblé
 * (aucune référence amont résiduelle — garanti par [PatcheurJar.patcher]
 * qui lève sinon), les shims embarqués, la version injectée au manifeste,
 * et la PREUVE : la classe EDI du crash, chargée depuis le jar patché,
 * répond `isCurrentThreadEdt()` = FAUX — le chemin exact de l'échec
 * appareil, sans NoClassDefFoundError.
 */
class PatchKspTest {

    companion object {
        private lateinit var jarFrontal: Path
        private lateinit var jarPathe: Path
        private lateinit var rapport: RapportPatch
        private lateinit var dossierTravail: Path

        @BeforeClass
        @JvmStatic
        fun patcherLeVraiJarKsp() {
            jarFrontal = localiserJarFrontal()
            dossierTravail = Files.createTempDirectory("ksppart-patch")
            // Racine des shims KSP : les sources JAVA du paquet ksppart.compat
            // compilent dans build/classes/java/main (le patcheur est Kotlin,
            // lui, dans build/classes/kotlin/main) — le chargeur sait aussi
            // fouiller le classpath, la racine explicite reste la plus directe.
            val racineShims = Path.of(
                jo.forge.ksppart.compat.EventQueue::class.java
                    .protectionDomain.codeSource.location.toURI(),
            )
            val liste = ListeShims.charger(extraireListeKsp(), "ksp-2.2.10-2.0.2")
            jarPathe = dossierTravail.resolve("symbol-processing-aa-embeddable-2.2.10-2.0.2-art.jar")
            rapport = PatcheurJar(
                jarFrontal, racineShims, jarPathe, liste,
                gardeCiblee = true,
                paquetShims = "jo/forge/ksppart/compat",
                versionAInjector = "2.2.10-2.0.2",
                enteteRegistre = "Jar symbol-processing-aa-embeddable MODIFIÉ par le patcheur ecj-art du dépôt jjoblab/forge (Apache-2.0). " +
                    "Artefact amont : $jarFrontal (com.google.devtools.ksp:symbol-processing-aa-embeddable 2.2.10-2.0.2, Apache-2.0 — Google). " +
                    "Correctif du mur KSP sur ART (rapport appareil du 2026-12-09) : remplacements des paquets java.awt, javax.swing, " +
                    "java.beans, java.lang.management et javax.management (absents d'ART, indéfinissables dans un dex) par les shims " +
                    "jo.forge.ksppart.compat. Les sources amont non modifiées sont disponibles sur Maven Central (com.google.devtools.ksp).",
            ).patcher()
        }

        /** Localise le jar du frontal sur le classpath de test. */
        private fun localiserJarFrontal(): Path {
            val url = Class.forName("com.google.devtools.ksp.impl.KotlinSymbolProcessing")
                .protectionDomain.codeSource.location
            checkNotNull(url) { "jar symbol-processing-aa-embeddable introuvable sur le classpath de test" }
            return Path.of(url.toURI())
        }

        /** Extrait la liste de shims KSP (ressource du module) vers un fichier temporaire. */
        private fun extraireListeKsp(): Path {
            val sortie = dossierTravail.resolve("liste-shims-ksp-2.2.10-2.0.2.txt")
            PatchKspTest::class.java.classLoader
                .getResourceAsStream("jo/forge/ksppart/liste-shims-ksp-2.2.10-2.0.2.txt")
                .use { entree ->
                    checkNotNull(entree) { "ressource liste-shims-ksp-2.2.10-2.0.2.txt introuvable" }
                    Files.copy(entree, sortie, StandardCopyOption.REPLACE_EXISTING)
                }
            return sortie
        }
    }

    @Test
    fun `les classes porteuses du mur sont patchees`() {
        // Le scan de la liste (27 400 classes analysées) : 20 classes
        // portent java/awt, 35 javax/swing, 4 java/beans, 4 management, 3
        // javax/management — les familles ciblées, pas une classe isolée :
        // la méthode demandée par la mission (tout le jar, pas classe par
        // classe). Le re-scan ciblé du patcheur garantit qu'aucune
        // référence amont ne survit.
        assertTrue(
            "des classes ont été patchées (le mur en exigeait)",
            rapport.classesPatchees.isNotEmpty(),
        )
        val portuses = rapport.classesPatchees.map { it.chemin }
        assertTrue(
            "EDT (le crash exact) est patchée",
            portuses.contains("ksp/com/intellij/util/ui/EDT.class"),
        )
        assertTrue(
            "le décapage HTML est patché",
            portuses.contains("ksp/com/intellij/openapi/util/text/StringUtil\$MyHtml2Text.class"),
        )
        assertTrue(
            "le watcher mémoire est patché",
            portuses.contains("ksp/com/intellij/openapi/util/LowMemoryWatcherManager.class"),
        )
    }

    @Test
    fun `les shims ksppart et le registre sont embarques, le manifeste porte la version`() {
        val shims = rapport.shimsEmbarques
        assertTrue("la file d'événements (le crash) est embarquée", shims.contains("jo/forge/ksppart/compat/EventQueue"))
        assertTrue("la boîte à outils est embarquée", shims.contains("jo/forge/ksppart/compat/Toolkit"))
        assertTrue("la fabrique de gestion est embarquée", shims.contains("jo/forge/ksppart/compat/ManagementFactory"))
        assertTrue("l'écoute de notifications est embarquée", shims.contains("jo/forge/ksppart/compat/NotificationEmitter"))
        assertTrue("le décapage HTML est embarqué", shims.contains("jo/forge/ksppart/compat/ParserDelegator"))
        java.util.zip.ZipFile(jarPathe.toFile()).use { zip ->
            val manifeste = zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF")).readBytes()
                .toString(Charsets.UTF_8)
            assertTrue(
                "Implementation-Version injectée",
                manifeste.contains("Implementation-Version: 2.2.10-2.0.2"),
            )
            assertTrue(
                "registre des modifications présent",
                zip.getEntry("META-INF/ECJ-ART-MODIFICATIONS.txt") != null,
            )
            // Rapport appareil du 2026-12-09 (19:01) : le frontal localise sa
            // racine de plugin par PathUtil.getResourcePathForClass, puis y lit
            // META-INF/extensions/compiler.xml — le patcheur ne doit pas perdre
            // cette entrée en réécrivant le jar.
            assertTrue(
                "META-INF/extensions/compiler.xml conservé (la racine du plugin)",
                zip.getEntry("META-INF/extensions/compiler.xml") != null,
            )
        }
    }

    @Test
    fun `la garde integrale est bien relachee pour le frontal ksp (mode cible)`() {
        // Le jar du frontal transporte des centaines de motifs JVM non
        // chargés sur ART (unsafe, jdk.internal, com.sun.jna…) : en garde
        // intégrale le patcheur REFUSERAIT. Preuve inverse : la même liste
        // en garde intégrale doit échouer.
        val liste = ListeShims.charger(extraireListeKsp(), "ksp-2.2.10-2.0.2")
        try {
            PatcheurJar(
                jarFrontal, dossierTravail.resolve("racine-shims"), // racine factice : l'échec vient de la garde
                dossierTravail.resolve("ksp-integrale.jar"), liste,
            ).patcher()
            fail("la garde intégrale aurait dû refuser le jar du frontal (motifs JVM non ciblés)")
        } catch (attendu: IllegalArgumentException) {
        }
    }

    // ------------------------------------------------------------------
    // La preuve : le chemin exact du crash, chargé depuis le jar patché
    // ------------------------------------------------------------------

    @Test
    fun `le chemin exact du crash passe - EDT sans la file awt`() {
        // Chargeur isolé : SEUL le jar patché fournit le frontal. La classe
        // EDT (ksp.com.intellij.util.ui.EDT) est celle qui mourait de
        // NoClassDefFoundError java/awt/EventQueue sur l'appareil.
        URLClassLoader(arrayOf(jarPathe.toUri().toURL())).use { chargeur ->
            val classeEdt = chargeur.loadClass("ksp.com.intellij.util.ui.EDT")
            // La méthode statique du crash (EDT.java:69 dans la pile du
            // rapport) : isCurrentThreadEdt doit répondre FAUX (sans tête)
            // sans lever.
            val methode = classeEdt.methods.single { it.name == "isCurrentThreadEdt" }
            assertEquals(
                "l'interrogation EDT du jar patché répond faux, sans NoClassDefFoundError",
                false,
                methode.invoke(null),
            )
        }
    }

    @Test
    fun `les shims offrent des valeurs neutres et fideles`() {
        // Fidélité documentée des shims :
        assertFalse("jamais sur l'EDT", jo.forge.ksppart.compat.EventQueue.isDispatchThread())
        assertTrue("sans tête, toujours", jo.forge.ksppart.compat.GraphicsEnvironment.isHeadless())
        assertEquals(
            "la règle JavaBeans (URL reste URL)",
            "URL",
            jo.forge.ksppart.compat.Introspector.decapitalize("URL"),
        )
        assertEquals(
            "la règle JavaBeans (FooBah devient fooBah)",
            "fooBah",
            jo.forge.ksppart.compat.Introspector.decapitalize("FooBah"),
        )
        assertEquals(-1L, jo.forge.ksppart.compat.ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime())
        assertTrue(jo.forge.ksppart.compat.ManagementFactory.getGarbageCollectorMXBeans().isEmpty())
        // Le watcher mémoire caste le bean vers l'émetteur : ça passe, sans effet.
        val emetteur = jo.forge.ksppart.compat.ManagementFactory.getMemoryMXBean()
            as jo.forge.ksppart.compat.NotificationEmitter
        emetteur.addNotificationListener(null, null, null)
    }
}

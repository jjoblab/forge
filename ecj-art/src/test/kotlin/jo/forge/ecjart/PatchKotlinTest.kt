package jo.forge.ecjart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.writeText

/**
 * Test d'intégration du correctif compilateur Kotlin (issue forge #2 :
 * « Failed resolution of: Ljava/lang/management/ManagementFactory; » sur
 * ART — rapports appareil du 2026-12-07).
 *
 * Le VRAI jar kotlin-compiler-embeddable 2.2.10 est patché (garde ciblée,
 * shims `jo.forge.kotlart/compat`, version injectée au manifeste), puis :
 * re-scan ciblé (aucune référence amont résiduelle — garanti par
 * [PatcheurJar.patcher] qui lève sinon), les 4 classes porteuses
 * exactement, les shims embarqués, et la PREUVE : le compilateur K2 chargé
 * depuis le jar patché compile réellement un fichier Kotlin.
 */
class PatchKotlinTest {

    companion object {
        private lateinit var jarKotlin: Path
        private lateinit var jarPathe: Path
        private lateinit var rapport: RapportPatch
        private lateinit var dossierTravail: Path

        @BeforeClass
        @JvmStatic
        fun patcherLeVraiJarKotlin() {
            jarKotlin = localiserJarKotlin()
            dossierTravail = Files.createTempDirectory("kotlart-patch")
            // Racine des shims Kotlin : les sources JAVA du paquet kotlart.compat
            // compilent dans build/classes/java/main (le patcheur est Kotlin,
            // lui, dans build/classes/kotlin/main) — le chargeur sait aussi
            // fouiller le classpath, la racine explicite reste la plus directe.
            val racineShims = Path.of(
                jo.forge.kotlart.compat.ManagementFactory::class.java
                    .protectionDomain.codeSource.location.toURI(),
            )
            val liste = ListeShims.charger(extraireListeKotlin(), "kotlin-2.2.10")
            jarPathe = dossierTravail.resolve("kotlin-compiler-embeddable-2.2.10-art.jar")
            rapport = PatcheurJar(
                jarKotlin, racineShims, jarPathe, liste,
                gardeCiblee = true,
                paquetShims = "jo/forge/kotlart/compat",
                versionAInjector = "2.2.10",
                enteteRegistre = "Jar kotlin-compiler-embeddable MODIFIÉ par le patcheur ecj-art du dépôt jjoblab/forge (Apache-2.0). " +
                    "Artefact amont : $jarKotlin (org.jetbrains.kotlin:kotlin-compiler-embeddable 2.2.10, Apache-2.0 — JetBrains). " +
                    "Correctif de l'issue forge #2 : remplacements du paquet java.lang.management (absent d'ART, " +
                    "indéfinissable dans un dex) par les shims jo.forge.kotlart.compat. " +
                    "Les sources amont non modifiées sont disponibles sur Maven Central (org.jetbrains.kotlin:kotlin-compiler-embeddable).",
            ).patcher()
        }

        /** Localise le jar du compilateur Kotlin du classpath de test. */
        private fun localiserJarKotlin(): Path {
            val url = Class.forName("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
                .protectionDomain.codeSource.location
            checkNotNull(url) { "jar kotlin-compiler-embeddable introuvable sur le classpath de test" }
            return Path.of(url.toURI())
        }

        /** Extrait la liste de shims Kotlin (ressource du module) vers un fichier temporaire. */
        private fun extraireListeKotlin(): Path {
            val sortie = dossierTravail.resolve("liste-shims-kotlin-2.2.10.txt")
            PatchKotlinTest::class.java.classLoader
                .getResourceAsStream("jo/forge/kotlart/liste-shims-kotlin-2.2.10.txt")
                .use { entree ->
                    checkNotNull(entree) { "ressource liste-shims-kotlin-2.2.10.txt introuvable" }
                    Files.copy(entree, sortie, StandardCopyOption.REPLACE_EXISTING)
                }
            return sortie
        }
    }

    @Test
    fun `les quatre classes porteuses exactement sont patchees`() {
        assertEquals(
            listOf(
                "org/jetbrains/kotlin/build/report/metrics/BuildMetricsReporterKt.class",
                "org/jetbrains/kotlin/com/intellij/diagnostic/ThreadDumper.class",
                "org/jetbrains/kotlin/com/intellij/openapi/util/LowMemoryWatcherManager\$2.class",
                "org/jetbrains/kotlin/util/PerformanceManager.class",
            ),
            rapport.classesPatchees.map { it.chemin }.sorted(),
        )
    }

    @Test
    fun `les shims kotlart et le registre sont embarques, le manifeste porte la version`() {
        val shims = rapport.shimsEmbarques
        assertTrue("fabrique embarquée", shims.contains("jo/forge/kotlart/compat/ManagementFactory"))
        assertTrue("interfaces embarquées", shims.contains("jo/forge/kotlart/compat/ThreadMXBean"))
        assertTrue("NotificationEmitter embarqué", shims.contains("jo/forge/kotlart/compat/NotificationEmitter"))
        java.util.zip.ZipFile(jarPathe.toFile()).use { zip ->
            val manifeste = zip.getInputStream(zip.getEntry("META-INF/MANIFEST.MF")).readBytes()
                .toString(Charsets.UTF_8)
            assertTrue(
                "Implementation-Version injectée (correctif « kotlinc 0.0 »)",
                manifeste.contains("Implementation-Version: 2.2.10"),
            )
            assertTrue(
                "registre des modifications présent",
                zip.getEntry("META-INF/ECJ-ART-MODIFICATIONS.txt") != null,
            )
        }
    }

    @Test
    fun `la garde integrale est bien relachee pour le jar kotlin (mode cible)`() {
        // Le jar kotlin transporte des centaines de motifs JVM non chargés sur
        // ART (awt, jdk.internal…) : en garde intégrale le patcheur REFUSERAIT.
        // Preuve inverse : la même liste en garde intégrale doit échouer.
        val liste = ListeShims.charger(extraireListeKotlin(), "kotlin-2.2.10")
        try {
            PatcheurJar(
                jarKotlin, dossierTravail.resolve("racine-shims"), // racine factice : l'échec vient de la garde
                dossierTravail.resolve("kotlin-integrale.jar"), liste,
            ).patcher()
            fail("la garde intégrale aurait dû refuser le jar kotlin (motifs JVM non ciblés)")
        } catch (attendu: IllegalArgumentException) {
        }
    }

    // ------------------------------------------------------------------
    // La preuve : le compilateur K2 du jar patché compile du Kotlin
    // ------------------------------------------------------------------

    @Test
    fun `compilation de fumee avec le compilateur K2 pathe`() {
        val source = dossierTravail.resolve("Bonjour.kt").apply {
            writeText("class Bonjour { fun salut(): Int = 42 }\n")
        }
        val sorties = Files.createDirectories(dossierTravail.resolve("classes-kotlin"))

        val stdlib = Path.of(
            kotlin.jvm.internal.Intrinsics::class.java.protectionDomain.codeSource.location.toURI(),
        )
        // Dépendances runtime du compilateur (stdlib, coroutines — le POM
        // embeddable, la même résolution que la configuration kotlinCompiler).
        val coroutines = Path.of(
            Class.forName("kotlinx.coroutines.CoroutineScope")
                .protectionDomain.codeSource.location.toURI(),
        )
        // Chargeur isolé : SEUL le jar patché fournit le compilateur.
        URLClassLoader(
            arrayOf(jarPathe.toUri().toURL(), stdlib.toUri().toURL(), coroutines.toUri().toURL()),
            ClassLoader.getPlatformClassLoader(),
        ).use { chargeur ->
            val classeK2 = chargeur.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
            val compilateur = classeK2.getDeclaredConstructor().newInstance()

            // exec(PrintStream, vararg arguments) : la forme ligne de commande de
            // l'API publique du compilateur (le moteur, lui, passe par la forme
            // MessageCollector + arguments parsés — mêmes classes, même jar).
            val methode = classeK2.methods.single {
                it.name == "exec" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == java.io.PrintStream::class.java &&
                    it.parameterTypes[1] == Array<String>::class.java
            }
            val codeSortie = methode.invoke(
                compilateur, System.out, arrayOf(
                    "-nowarn", "-no-reflect", "-no-stdlib",
                    "-classpath", stdlib.toString(),
                    "-jvm-target", "17", "-d", sorties.toString(), source.toString(),
                ),
            )
            assertEquals(
                "le compilateur K2 du jar patché doit compiler sans erreur",
                "OK", codeSortie.toString(),
            )
            assertTrue(
                "Bonjour.class doit être produit par le compilateur K2 du jar patché",
                Files.exists(sorties.resolve("Bonjour.class")),
            )
        }
    }

    // ------------------------------------------------------------------
    // Les shims eux-mêmes : valeurs neutres, jamais de faux diagnostic
    // ------------------------------------------------------------------

    @Test
    fun `les shims offrent des valeurs neutres`() {
        assertTrue(jo.forge.kotlart.compat.ManagementFactory.getGarbageCollectorMXBeans().isEmpty())
        assertTrue(jo.forge.kotlart.compat.ManagementFactory.getMemoryPoolMXBeans().isEmpty())
        assertEquals(-1L, jo.forge.kotlart.compat.ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime())
        assertEquals(-1L, jo.forge.kotlart.compat.ManagementFactory.getCompilationMXBean().getTotalCompilationTime())
        // Le watcher mémoire caste vers NotificationEmitter : ça doit passer sans effet.
        val emetteur = jo.forge.kotlart.compat.ManagementFactory.getMemoryMXBean()
            as jo.forge.kotlart.compat.NotificationEmitter
        emetteur.addNotificationListener(null, null, null)
    }
}

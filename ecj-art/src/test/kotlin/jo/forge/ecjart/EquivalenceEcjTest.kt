package jo.forge.ecjart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.After
import org.junit.Test
import java.io.PrintWriter
import java.io.StringWriter
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

/**
 * Test d'équivalence (décision D-42, exigence I-A.7 de la mission forge-lsp) :
 * le jar ecj PATCHÉ compile EXACTEMENT comme l'ECJ amont — le patch ne doit
 * changer NI le bytecode produit, NI les diagnostics rendus.
 *
 * Le même projet de référence est compilé deux fois, dans deux chargeurs
 * isolés (l'ECJ amont de Maven Central et le jar patché) ; la comparaison
 * porte sur les .class produits (octet pour octet) et sur la console
 * normalisée (chemins absolus neutralisés).
 */
class EquivalenceEcjTest {

    companion object {
        private lateinit var jarAmont: Path
        private lateinit var jarPathe: Path
        private lateinit var dossierTravail: Path

        @BeforeClass
        @JvmStatic
        fun patcherLeVraiJar() {
            jarAmont = localiserJarEcj()
            dossierTravail = Files.createTempDirectory("ecj-art-equivalence")
            val racineShims = Path.of(
                jo.forge.ecjart.compat.VersionJava::class.java
                    .protectionDomain.codeSource.location.toURI(),
            )
            val liste = ListeShims.charger(ListeShimsTest.localiserRessourceListe(), "3.40.0")
            jarPathe = dossierTravail.resolve("ecj-3.40.0-art.jar")
            PatcheurJar(jarAmont, racineShims, jarPathe, liste).patcher()
        }

        /** Localise le jar ecj du classpath de test via la classe Parser elle-même. */
        private fun localiserJarEcj(): Path {
            val url = org.eclipse.jdt.internal.compiler.parser.Parser::class.java
                .protectionDomain.codeSource.location
            assertNotNull("jar ecj introuvable sur le classpath de test", url)
            return Path.of(url.toURI())
        }

        private fun jarStdlib(): Path = Path.of(
            kotlin.jvm.internal.Intrinsics::class.java
                .protectionDomain.codeSource.location.toURI(),
        )
    }

    private lateinit var dossier: Path

    @Before
    fun preparer() {
        dossier = Files.createTempDirectory("ecj-art-equivalence-cas")
    }

    @After
    fun nettoyer() {
        dossier.toFile().deleteRecursively()
    }

    /** Une compilation dans un chargeur isolé sur le jar donné. */
    private class Resultat(val reussite: Boolean, val console: String, val classes: Map<String, ByteArray>)

    private fun compiler(jar: Path, sorties: Path, vararg args: String): Resultat {
        val chargeur = URLClassLoader(
            arrayOf(jar.toUri().toURL(), jarStdlib().toUri().toURL()),
            ClassLoader.getPlatformClassLoader(),
        )
        val sortieTexte = StringWriter()
        val erreurTexte = StringWriter()
        chargeur.use { c ->
            val classeMain = c.loadClass("org.eclipse.jdt.internal.compiler.batch.Main")
            val main = classeMain.getConstructor(
                PrintWriter::class.java, PrintWriter::class.java, java.lang.Boolean.TYPE,
            ).newInstance(PrintWriter(sortieTexte), PrintWriter(erreurTexte), false)
            val reussite = classeMain.getMethod("compile", Array<String>::class.java)
                .invoke(main, arrayOf("-source", "17", "-target", "17", "-nowarn", "-d", sorties.toString(), *args)) as Boolean
            val classes = mutableMapOf<String, ByteArray>()
            if (Files.isDirectory(sorties)) {
                Files.walk(sorties).use { flux ->
                    flux.filter { chemin -> chemin.toString().endsWith(".class") }
                        .forEach { chemin ->
                            classes[sorties.relativize(chemin).toString()] = Files.readAllBytes(chemin)
                        }
                }
            }
            return Resultat(reussite, sortieTexte.toString() + erreurTexte.toString(), classes)
        }
    }

    /** Neutralise les chemins absolus des consoles pour la comparaison. */
    private fun normaliser(console: String, racineProjet: Path): String =
        console.replace(racineProjet.toString(), "<PROJET>")
            .replace(Regex("-{10,}\\s*$"), "----------")

    // ------------------------------------------------------------------
    // Bytecode : le projet VALIDE produit les mêmes .class, octet pour octet
    // ------------------------------------------------------------------

    @Test
    fun `le bytecode produit est identique octet pour octet`() {
        val projet = dossier.resolve("projet-valide")
        ecrireProjetValide(projet)
        val sources = listOf(
            projet.resolve("demo/Alpha.java"),
            projet.resolve("demo/Beta.java"),
        ).map { it.toString() }

        val amont = compiler(jarAmont, dossier.resolve("classes-amont"), *sources.toTypedArray())
        val pathe = compiler(jarPathe, dossier.resolve("classes-patche"), *sources.toTypedArray())

        assertTrue("l'ECJ amont doit compiler le projet de référence", amont.reussite)
        assertTrue("le jar patché doit compiler le projet de référence", pathe.reussite)
        assertEquals(
            "les deux compilations doivent produire les mêmes fichiers .class",
            amont.classes.keys.sorted(),
            pathe.classes.keys.sorted(),
        )
        amont.classes.forEach { (nom, octets) ->
            val cotePathe = pathe.classes[nom]
            assertTrue(
                "le bytecode de $nom doit être identique octet pour octet entre ECJ amont et jar patché",
                cotePathe != null && octets.contentEquals(cotePathe),
            )
        }
    }

    // ------------------------------------------------------------------
    // Diagnostics : le projet CASSÉ rend les mêmes messages, normalisés
    // ------------------------------------------------------------------

    @Test
    fun `les diagnostics sont identiques (console normalisée)`() {
        val projet = dossier.resolve("projet-casse")
        ecrireProjetCasse(projet)
        val source = projet.resolve("demo/Casse.java").toString()

        val amont = compiler(jarAmont, dossier.resolve("classes-amont"), source)
        val pathe = compiler(jarPathe, dossier.resolve("classes-patche"), source)

        assertEquals(
            "l'ECJ amont doit échouer sur le projet cassé (c'est le but du cas)",
            false, amont.reussite,
        )
        assertEquals(
            "le jar patché doit rendre le même verdict que l'ECJ amont",
            amont.reussite, pathe.reussite,
        )
        assertEquals(
            "les consoles normalisées (verdict, problèmes, compteurs) doivent être identiques",
            normaliser(amont.console, dossier),
            normaliser(pathe.console, dossier),
        )
    }

    // ------------------------------------------------------------------
    // Le projet de référence
    // ------------------------------------------------------------------

    /** Représentatif : génériques, lambda, chaîne dynamique, classe imbriquée. */
    private fun ecrireProjetValide(racine: Path) {
        Files.createDirectories(racine.resolve("demo"))
        Files.writeString(
            racine.resolve("demo/Alpha.java"),
            """
            package demo;

            import java.util.ArrayList;
            import java.util.List;

            public class Alpha {

                public static class Interne {
                    final String nom;

                    public Interne(String nom) {
                        this.nom = nom;
                    }
                }

                private final List<Interne> internes = new ArrayList<>();

                public void ajouter(String nom) {
                    internes.add(new Interne(nom));
                }

                public List<String> noms() {
                    return internes.stream().map(i -> i.nom + "!").toList();
                }
            }
            """.trimIndent(),
        )
        Files.writeString(
            racine.resolve("demo/Beta.java"),
            """
            package demo;

            public class Beta {

                public String concat(Alpha alpha, String sep) {
                    StringBuilder sb = new StringBuilder("bêta");
                    for (String nom : alpha.noms()) {
                        sb.append(sep).append(nom);
                    }
                    return sb.toString();
                }
            }
            """.trimIndent(),
        )
    }

    /** Une erreur (symbole inconnu) et un avertissement (méthode obsolète). */
    private fun ecrireProjetCasse(racine: Path) {
        Files.createDirectories(racine.resolve("demo"))
        Files.writeString(
            racine.resolve("demo/Casse.java"),
            """
            package demo;

            public class Casse {

                public int casse() {
                    SymboleInconnu.fabrique();
                    return ThreadLocalRandom.current().nextInt(4);
                }

                @Override
                @SuppressWarnings("deprecation")
                public String toString() {
                    return new Object().toString() + SymboleInconnu.AUTRE;
                }
            }
            """.trimIndent(),
        )
    }
}

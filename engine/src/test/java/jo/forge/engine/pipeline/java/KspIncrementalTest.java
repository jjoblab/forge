package jo.forge.engine.pipeline.java;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Les unités de l'état KSP incrémental (chantier 2.C) : l'aller-retour du
 * fichier binaire (un état illisible rend {@code null} — jamais un état qui
 * ment), le diff des sources (modifiées, nouvelles, disparues), l'empreinte
 * du contexte (un frère reconstruit, un processeur ou une option changée
 * invalide), la purge des orphelins (ce qu'aucun état ne réclame et que le
 * passage n'a pas écrit part ; les générés intacts restent — c'est le gain).
 */
class KspIncrementalTest {

    @TempDir
    Path tmp;

    /** L'aller-retour de l'état : empreintes, contexte, générés. */
    @Test
    void stateRoundTrip() throws IOException {
        Path file = tmp.resolve("ksp-incr.bin");
        assertNull(KspIncremental.load(file), "absent : null, pas d'exception");

        Path source = write(tmp.resolve("src/demo/A.kt"), "class A");
        KspIncremental.write(file, "empreinte-ctx", List.of(source),
                List.of(), tmp, List.of("kotlin/demo/AGenere.kt"));
        KspIncremental.State state = KspIncremental.load(file);
        assertEquals("empreinte-ctx", state.contextFingerprint());
        assertEquals(1, state.sources().size());
        assertEquals(IncrementalState.hash(Files.readAllBytes(source)),
                state.sources().get("src/demo/A.kt"));
        assertEquals(List.of("kotlin/demo/AGenere.kt"), state.generated());

        // Corrompu (la magie ne correspond plus) : null — le build repart
        // complet, jamais un état à demi lu.
        Files.writeString(file, "n'importe quoi");
        assertNull(KspIncremental.load(file), "corrompu : null");
    }

    /** Le diff : une modifiée, une nouvelle, une disparue. */
    @Test
    void diffSeesModifiedNewAndRemoved() throws IOException {
        Path a = write(tmp.resolve("src/A.kt"), "class A");
        Path b = write(tmp.resolve("src/B.kt"), "class B");
        KspIncremental.write(tmp.resolve("ksp-incr.bin"), "ctx",
                List.of(a, b), List.of(), tmp, List.of());
        KspIncremental.State state = KspIncremental.load(
                tmp.resolve("ksp-incr.bin"));

        // Rien n'a bougé.
        KspIncremental.Changes rien = KspIncremental.diff(state,
                List.of(a, b), List.of(), tmp);
        assertTrue(rien.nothing(), "rien n'a bougé");

        // A modifiée, C nouvelle, B disparue — la nouvelle est une
        // « modifiée » (le frontal la traite comme telle).
        write(tmp.resolve("src/A.kt"), "class A modifiee");
        Path c = write(tmp.resolve("src/C.kt"), "class C");
        KspIncremental.Changes changes = KspIncremental.diff(state,
                List.of(tmp.resolve("src/A.kt"), c), List.of(), tmp);
        assertEquals(List.of(
                        tmp.resolve("src/A.kt").toAbsolutePath().normalize(),
                        tmp.resolve("src/C.kt").toAbsolutePath().normalize()),
                changes.modified());
        assertEquals(List.of(tmp.resolve("src/B.kt").toAbsolutePath()
                .normalize()), changes.removed());

        // Le Java de la résolution jointe compte autant que le Kotlin : le
        // .java NOUVEAU s'ajoute aux modifiées (A l'est déjà ci-dessus).
        KspIncremental.Changes javaModifie = KspIncremental.diff(state,
                List.of(a, b), List.of(write(tmp.resolve("src/D.java"),
                        "class D")), tmp);
        assertEquals(2, javaModifie.modified().size(),
                "le .java nouveau est une source modifiée, comme le Kotlin");
    }

    /** L'empreinte du contexte : tout ce qui change le résultat sans toucher
     * aux sources l'invalide — le frère y passe par son FICHIER D'ABI
     * (chantier 3), pas par le contenu de son répertoire. */
    @Test
    void contextFingerprintChangesWithTheWorld() throws IOException {
        Path classpath = write(tmp.resolve("classpath.json"), "[1]");
        Path processors = write(tmp.resolve("classpath-ksp.json"), "[2]");
        Path abiBrother = write(tmp.resolve("frere/build/abi/fingerprint.txt"),
                "empreinte-du-frere");
        Path platform = write(tmp.resolve("android.jar"), "jar");
        Path runner = write(tmp.resolve("ksp.jar"), "runner");

        String reference = KspIncremental.contextFingerprint("app", classpath,
                processors, List.of(), List.of(abiBrother), List.of(platform),
                Map.of("room.schemaLocation", "schemas"), List.of(runner),
                "2.0");
        assertEquals(reference, KspIncremental.contextFingerprint("app",
                classpath, processors, List.of(), List.of(abiBrother),
                List.of(platform),
                Map.of("room.schemaLocation", "schemas"), List.of(runner),
                "2.0"), "même monde : même empreinte");

        // Le frère reconstruit SANS changer d'ABI (le fichier ne bouge pas —
        // writeIfChanged du chantier 3) : le contexte non plus — c'est le
        // geste qui épargne les consommateurs d'un corps de méthode touché.

        // L'ABI du frère CHANGÉE (signature publique touchée) : le contexte voit.
        write(abiBrother, "empreinte-autre");
        assertNotEquals(reference, KspIncremental.contextFingerprint("app",
                classpath, processors, List.of(), List.of(abiBrother),
                List.of(platform),
                Map.of("room.schemaLocation", "schemas"), List.of(runner),
                "2.0"), "ABI du frère changée : contexte changé");

        // Une option de processeur changée.
        write(abiBrother, "empreinte-du-frere");
        assertNotEquals(reference, KspIncremental.contextFingerprint("app",
                classpath, processors, List.of(), List.of(abiBrother),
                List.of(platform),
                Map.of("room.schemaLocation", "autre"), List.of(runner),
                "2.0"), "option changée : contexte changé");

        // Le frontal changé (composant mis à jour).
        assertNotEquals(reference, KspIncremental.contextFingerprint("app",
                classpath, processors, List.of(), List.of(abiBrother),
                List.of(platform),
                Map.of("room.schemaLocation", "schemas"),
                List.of(write(tmp.resolve("ksp-2.jar"), "runner 2")), "2.0"),
                "frontal changé : contexte changé");
    }

    /** Le vidage : un répertoire entier disparaît, sans erreur s'il est absent. */
    @Test
    void wipeRemovesEverything() throws IOException {
        Path dir = tmp.resolve("caches");
        write(dir.resolve("profond/dedans.bin"), "octets");
        KspIncremental.wipe(dir);
        assertFalse(Files.exists(dir), "le répertoire n'existe plus");
        KspIncremental.wipe(dir); // absent : sans erreur.
    }

    private Path write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }
}

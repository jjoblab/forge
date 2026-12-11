package jo.forge.engine.bootstrap;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Le répertoire temporaire UTILISABLE, garanti au démarrage du moteur.
 *
 * <p>Pourquoi : sur Android, un processus applicatif n'a PAS de {@code /tmp}
 * — le défaut de {@code java.io.tmpdir} d'ART y pointe quand même. Le premier
 * constat (rapport appareil v0.4.9) avait tué {@code packageApk}
 * ({@code NoSuchFileException /tmp/forge-swap-…}), corrigé LOCALEMENT dans
 * SwapLibrary en stageant dans le cache du module ; le deuxième (rapport du
 * 2026-12-10 22:50, moteur 0.4.21, exemple kotlin-ksp) tue le FRONTEND KSP
 * entier : room-compiler 2.7.0 embarque sqlite-jdbc, qui EXTRAIT SA
 * BIBLIOTHÈQUE NATIVE dans le répertoire temporaire et le VALIDE avant —
 * {@code The temp dir [/tmp] needs to be a directory, must be readable,
 * writable and allow executables} — et ce répertoire, c'est sqlite-jdbc qui
 * le lit ({@code org.sqlite.tmpdir}, à défaut {@code java.io.tmpdir}), pas
 * nous : aucun correctif local possible. Le remède est SYSTÉMIQUE : au
 * démarrage du processus moteur, AVANT toute tâche, le répertoire temporaire
 * par défaut est validé (répertoire, lisible, inscriptible, exécutable) ;
 * inutilisable → un répertoire dédié est créé sous le FOYER du moteur
 * ({@code FORGE_ENGINE_DIR} = {@code <foyer>/engines/<version>} — le même
 * qui porte {@code cache/}, espace applicatif garanti exécutable) et les
 * DEUX propriétés y pointent ({@code java.io.tmpdir} pour tous les outils,
 * {@code org.sqlite.tmpdir} pour sqlite-jdbc, cité nommément par son
 * message d'erreur).</p>
 *
 * <p>Sur JVM (bac à sable, CI), {@code /tmp} existe et reste tel quel :
 * la méthode ne touche à rien. Idempotent : un répertoire déjà utilisable
 * ne déclenche aucune écriture.</p>
 */
public final class Temporaire {

    /**
     * Constructeur privé : classe utilitaire du démarrage.
     */
    private Temporaire() {
    }

    /**
     * Garantit le répertoire temporaire du processus : validé, sinon
     * recréé sous le foyer et les propriétés y pointent. Appelé par
     * {@link EngineMain} avant tout serveur — une seule fois par vie du
     * processus, avant que le moindre processeur (sqlite-jdbc le premier)
     * ne lise les propriétés.
     *
     * @param diagnostics le stderr du moteur : la redirection y est dite,
     *                    une ligne, jamais au canal.
     */
    public static void garantir(PrintStream diagnostics) {
        String défaut = System.getProperty("java.io.tmpdir", "/tmp");
        if (utilisable(Path.of(défaut))) {
            return; // JVM (bac à sable, CI), la plupart des ART racinés : rien à faire.
        }
        Path remplaçant = résoudre(défaut, System.getenv("FORGE_ENGINE_DIR"),
                System.getProperty("forge.engineDir"));
        if (remplaçant == null) {
            if (diagnostics != null) {
                diagnostics.println("le répertoire temporaire [" + défaut
                        + "] est inutilisable et FORGE_ENGINE_DIR est absent "
                        + "— les outils qui y écrivent échoueront");
            }
            return; // Sans foyer connu, on ne peut que le DIRE.
        }
        System.setProperty("java.io.tmpdir", remplaçant.toString());
        System.setProperty("org.sqlite.tmpdir", remplaçant.toString());
        if (diagnostics != null) {
            diagnostics.println("le répertoire temporaire [" + défaut
                    + "] est inutilisable sur cet appareil — les outils "
                    + "écriront dans [" + remplaçant + "]");
        }
    }

    /**
     * Résout le remplaçant : le répertoire dédié sous le FOYER du moteur
     * ({@code <foyer>/tmp}), créé s'il manque — le défaut lui-même si
     * finalement utilisable, sinon {@code null} (foyer inconnu).
     *
     * @param défaut     le répertoire temporaire déclaré, inutilisable.
     * @param engineDir  {@code FORGE_ENGINE_DIR} ({@code <foyer>/engines/<version>}), ou null.
     * @param engineProp le même par propriété (teste), ou null.
     * @return le répertoire utilisable garanti, ou null.
     */
    static Path résoudre(String défaut, String engineDir, String engineProp) {
        String racine = engineDir != null ? engineDir : engineProp;
        if (racine == null) {
            return null;
        }
        Path remplaçant = Path.of(racine).resolve("..").resolve("..")
                .resolve("tmp").normalize();
        try {
            Files.createDirectories(remplaçant);
        } catch (IOException création) {
            return null; // Inscriptible aussi : le DIRE suffira.
        }
        if (utilisable(remplaçant)) {
            return remplaçant;
        }
        return null;
    }

    /**
     * Un répertoire temporaire est utilisable s'il existe ET accepte
     * lecture, écriture et EXÉCUTION (sqlite-jdbc y pose une bibliothèque
     * native puis l'exécute — c'est l'exigence de son message d'erreur).
     */
    private static boolean utilisable(Path répertoire) {
        return Files.isDirectory(répertoire)
                && Files.isReadable(répertoire)
                && Files.isWritable(répertoire)
                && Files.isExecutable(répertoire);
    }
}

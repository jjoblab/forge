package jo.forge.bench;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L'orchestrateur du banc (chantier 0) : pour chaque projet sélectionné,
 * préparer une copie de travail PISTÉE de l'exemple, lancer un moteur, puis
 * rejouer les scénarios dans l'ordre — S1 (caches vidés, moteur frais) ou un
 * échauffement non mesuré, puis S2..S7 sur le MÊME moteur chaud (c'est la
 * boucle de l'utilisateur : je modifie, l'application tourne).
 *
 * <p>Honnêteté des mesures :</p>
 * <ul>
 *   <li>S1 vide les caches (état du projet, seaux dex, cache Maven partagé) et
 *       lance un moteur fraîchement démarré ;</li>
 *   <li>S2 se mesure sur un état DÉJÀ CHAUD (l'échauffement ou S1 l'a bâti) ;</li>
 *   <li>chaque édition de scénario reste en place pour la suite — comme un
 *       développeur qui n'annule pas ses changements ;</li>
 *   <li>un scénario qui échoue ARRÊTE le projet : les suivants mesureraient un
 *       état cassé — ils sont consignés « abandonnés », sans fausse mesure.</li>
 * </ul>
 */
final class Banc {

    private final OptionsBanc options;

    Banc(OptionsBanc options) {
        this.options = options;
    }

    /**
     * Exécute le banc complet.
     *
     * @return le rapport des mesures.
     * @throws IOException si la préparation d'un projet échoue.
     */
    MesureScenario.Rapport executer() throws IOException {
        List<MesureScenario> mesures = new ArrayList<>();
        for (ProjetBanc projet : options.projets()) {
            mesures.addAll(executerProjet(projet));
        }
        return new MesureScenario.Rapport(options.appareil(), LocalDate.now().toString(),
                jo.forge.engine.EngineVersion.CURRENT, mesures);
    }

    private List<MesureScenario> executerProjet(ProjetBanc projet) throws IOException {
        System.out.println("=== " + projet.nom() + " ===");
        List<MesureScenario> mesures = new ArrayList<>();
        List<CodeScenario> scenarios = projet.scenariosEffectifs(options.scenarios());
        if (scenarios.isEmpty()) {
            System.out.println("  aucun scénario applicable — projet ignoré");
            return mesures;
        }
        Path copie = options.travail().resolve(projet.nom());
        boolean froid = scenarios.contains(CodeScenario.S1);
        preparerCopie(projet, copie, froid);
        List<CodeScenario> restants = new ArrayList<>(scenarios);
        restants.remove(CodeScenario.S1);
        try (MoteurBanc moteur = MoteurBanc.lancer(options.forgeHome(), options.tasMoteurMo())) {
            if (froid) {
                MesureScenario s1 = mesurer(moteur, copie, projet, CodeScenario.S1);
                mesures.add(s1);
                if (!s1.succes()) {
                    return avecAbandonnees(mesures, projet, restants,
                            "abandon après l'échec de S1");
                }
            } else {
                // Échauffement NON MESURÉ : S2 (« sans modification ») n'a de
                // sens que sur un état déjà bâti.
                System.out.println("  échauffement (non mesuré)…");
                Memoire silence = Memoire.demarrer(moteur.pid());
                MoteurBanc.ResultatBuild echauffement = moteur.construire(
                        idBuild(projet, "echauffement"), copie, silence,
                        options.delaiMaxS());
                silence.arreter();
                if (!echauffement.succes()) {
                    return avecAbandonnees(mesures, projet, restants,
                            "échauffement échoué : " + echauffement.detailEchec());
                }
            }
            for (int i = 0; i < restants.size(); i++) {
                CodeScenario scenario = restants.get(i);
                for (EditionScenario edition : projet.editions(scenario)) {
                    edition.appliquer(copie);
                }
                MesureScenario mesure = mesurer(moteur, copie, projet, scenario);
                mesures.add(mesure);
                if (!mesure.succes()) {
                    return avecAbandonnees(mesures, projet,
                            restants.subList(i + 1, restants.size()),
                            "abandon après l'échec de " + scenario.name());
                }
            }
        } catch (IOException lancement) {
            return avecAbandonnees(mesures, projet, restants,
                    "lancement du moteur impossible : " + lancement.getMessage());
        }
        return mesures;
    }

    /** Mesure UN scénario : build, mémoire, trace — jamais d'exception métier. */
    private MesureScenario mesurer(MoteurBanc moteur, Path copie, ProjetBanc projet,
                                   CodeScenario scenario) {
        String buildId = idBuild(projet, scenario.name());
        System.out.println("  " + scenario.name() + " — " + scenario.sens() + "…");
        Memoire memoire = Memoire.demarrer(moteur.pid());
        MoteurBanc.ResultatBuild resultat;
        Memoire.Pic pic;
        try {
            resultat = moteur.construire(buildId, copie, memoire, options.delaiMaxS());
        } finally {
            // Toujours clore la surveillance : le pic mesure CE build, pas la suite.
            pic = memoire.arreter();
        }
        System.out.println("    " + (resultat.succes() ? "réussi" : "ÉCHEC")
                + " en " + resultat.dureeMs() + " ms"
                + (resultat.octetsTelecharges() > 0
                        ? " (" + resultat.octetsTelecharges() + " octets téléchargés)"
                        : ""));
        Map<String, MesureScenario.TacheMesuree> taches = new LinkedHashMap<>();
        for (Map.Entry<String, MoteurBanc.TacheVue> tache : resultat.taches().entrySet()) {
            taches.put(tache.getKey(), new MesureScenario.TacheMesuree(
                    tache.getValue().etat(), tache.getValue().dureeMs(),
                    tache.getValue().compteurs()));
        }
        String detail = resultat.detailEchec();
        if (!resultat.succes()) {
            // Le diagnostic de mort : code de sortie du moteur (0 propre, négatif
            // signal — le tueur mémoire du noyau donne -9 — positif échec
            // interne) et les dernières lignes de son stderr.
            Integer codeSortie = moteur.codeSortieMoteur();
            List<String> journal = moteur.journalMoteur();
            StringBuilder avec = new StringBuilder(detail)
                    .append(" ; sortie moteur : ")
                    .append(codeSortie == null ? "vivant" : codeSortie);
            if (!journal.isEmpty()) {
                avec.append(" ; stderr moteur : ");
                int depuis = Math.max(0, journal.size() - 12);
                for (int i = depuis; i < journal.size(); i++) {
                    avec.append(journal.get(i).strip()).append(" | ");
                }
            }
            detail = avec.toString();
            System.err.println("  ÉCHEC — " + detail);
        }
        return new MesureScenario(projet.nom(), scenario, resultat.succes(),
                resultat.dureeMs(), taches, resultat.octetsTelecharges(),
                pic.picMoteurMo(), pic.sommePicsEnfantsMo(), detail);
    }

    /** Les scénarios restants, consignés abandonnés — jamais de fausse mesure. */
    private static List<MesureScenario> avecAbandonnees(List<MesureScenario> mesures,
                                                        ProjetBanc projet,
                                                        List<CodeScenario> restants,
                                                        String raison) {
        System.out.println("  " + raison);
        List<MesureScenario> completees = new ArrayList<>(mesures);
        for (CodeScenario scenario : restants) {
            completees.add(new MesureScenario(projet.nom(), scenario, false, 0,
                    Map.of(), 0, -1, -1, raison));
        }
        return completees;
    }

    /** L'identifiant de build du banc (unique par projet et scénario). */
    private static String idBuild(ProjetBanc projet, String scenario) {
        return "banc-" + projet.nom().replaceAll("[^A-Za-z0-9._-]", "-")
                + "-" + scenario;
    }

    /**
     * Prépare la copie de travail d'un projet : copie intégrale depuis
     * {@code examples/} (l'exemple reste INTACT — le banc ne construit jamais
     * dans les sources), puis vidage des caches pour S1.
     */
    private void preparerCopie(ProjetBanc projet, Path copie, boolean froid)
            throws IOException {
        Path exemple = options.exemples().resolve(projet.nom());
        if (!Files.isDirectory(exemple)) {
            throw new IOException("exemple introuvable : " + exemple);
        }
        supprimer(copie);
        Files.createDirectories(copie.getParent());
        copier(exemple, copie);
        if (froid) {
            // Caches vidés (S1) : le cache Maven PARTAGÉ du répertoire moteur
            // disparaît aussi — le premier build télécharge vraiment tout.
            Path cachePartage = options.forgeHome().resolve("cache");
            if (Files.isDirectory(cachePartage)) {
                supprimer(cachePartage);
            }
            System.out.println("  caches vidés (S1 : build à froid)");
        }
    }

    /** Copie récursive d'un répertoire (les exemples sont petits). */
    private static void copier(Path source, Path cible) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs)
                    throws IOException {
                Files.createDirectories(cible.resolve(source.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                Files.copy(file, cible.resolve(source.relativize(file).toString()),
                        StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Suppression récursive, tolérante à l'absence. */
    static void supprimer(Path racine) throws IOException {
        if (!Files.exists(racine)) {
            return;
        }
        Files.walkFileTree(racine, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                    throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException erreur)
                    throws IOException {
                Files.deleteIfExists(dir);
                if (erreur != null) {
                    throw erreur;
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
}

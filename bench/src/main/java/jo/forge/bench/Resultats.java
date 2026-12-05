package jo.forge.bench;

import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Écriture et relecture des rapports du banc — JSON (comparable) et Markdown
 * (lisible). Les deux vivent dans {@code bench/resultats/}.
 */
public final class Resultats {

    private Resultats() {
    }

    /**
     * Écrit le rapport JSON d'une exécution.
     *
     * @param rapport   le rapport.
     * @param cibleJson le fichier JSON de sortie.
     * @throws IOException si l'écriture échoue.
     */
    public static void ecrireJson(MesureScenario.Rapport rapport, Path cibleJson)
            throws IOException {
        Files.createDirectories(cibleJson.toAbsolutePath().getParent());
        Files.writeString(cibleJson, Json.write(jsonDe(rapport)), StandardCharsets.UTF_8);
    }

    /**
     * Relit un rapport JSON (la référence CI notamment) — la symétrie exacte de
     * {@link #ecrireJson} : ce qui s'écrit se relit.
     *
     * @param source le fichier JSON.
     * @return le rapport relu.
     * @throws IOException si la lecture échoue.
     */
    public static MesureScenario.Rapport lireJson(Path source) throws IOException {
        Object racine = Json.parse(Files.readString(source, StandardCharsets.UTF_8));
        if (!(racine instanceof Map<?, ?> carte)) {
            throw new IOException("rapport illisible : la racine n'est pas un objet");
        }
        List<MesureScenario> mesures = new ArrayList<>();
        if (carte.get("mesures") instanceof List<?> liste) {
            for (Object entree : liste) {
                if (!(entree instanceof Map<?, ?> mesure)) {
                    continue;
                }
                CodeScenario scenario = CodeScenario.de(
                        String.valueOf(mesure.get("scenario")));
                if (scenario == null) {
                    continue;
                }
                Map<String, MesureScenario.TacheMesuree> taches = new LinkedHashMap<>();
                if (mesure.get("taches") instanceof Map<?, ?> carteTaches) {
                    for (Map.Entry<?, ?> tache : carteTaches.entrySet()) {
                        if (tache.getValue() instanceof Map<?, ?> vue) {
                            Map<String, Long> compteurs = new LinkedHashMap<>();
                            if (vue.get("compteurs") instanceof Map<?, ?> carteCompteurs) {
                                for (Map.Entry<?, ?> compteur : carteCompteurs.entrySet()) {
                                    if (compteur.getValue() instanceof Number nombre) {
                                        compteurs.put(String.valueOf(compteur.getKey()),
                                                nombre.longValue());
                                    }
                                }
                            }
                            taches.put(String.valueOf(tache.getKey()),
                                    new MesureScenario.TacheMesuree(
                                            texte(vue, "etat"),
                                            vue.get("dureeMs") instanceof Number nombre
                                                    ? nombre.longValue() : 0L,
                                            compteurs));
                        }
                    }
                }
                mesures.add(new MesureScenario(
                        texte(mesure, "projet"),
                        scenario,
                        Boolean.TRUE.equals(mesure.get("succes")),
                        mesure.get("dureeMs") instanceof Number nombre
                                ? nombre.longValue() : 0L,
                        taches,
                        mesure.get("octetsTelecharges") instanceof Number nombre
                                ? nombre.longValue() : 0L,
                        mesure.get("picMoteurMo") instanceof Number nombre
                                ? nombre.longValue() : -1L,
                        mesure.get("sommePicsEnfantsMo") instanceof Number nombre
                                ? nombre.longValue() : -1L,
                        texte(mesure, "detailEchec")));
            }
        }
        return new MesureScenario.Rapport(
                texte(carte, "appareil"),
                texte(carte, "date"),
                texte(carte, "moteur"),
                mesures);
    }

    /** La valeur TEXTE d'une carte JSON (vide si absente ou nulle). */
    private static String texte(Map<?, ?> carte, String cle) {
        Object valeur = carte.get(cle);
        return valeur == null ? "" : String.valueOf(valeur);
    }

    /** La structure JSON d'un rapport (documentée : la référence CI la rela). */
    static Map<String, Object> jsonDe(MesureScenario.Rapport rapport) {
        Map<String, Object> racine = new LinkedHashMap<>();
        racine.put("appareil", rapport.appareil());
        racine.put("date", rapport.dateIso());
        racine.put("moteur", rapport.versionMoteur());
        List<Object> mesures = new ArrayList<>();
        for (MesureScenario mesure : rapport.mesures()) {
            Map<String, Object> carte = new LinkedHashMap<>();
            carte.put("projet", mesure.projet());
            carte.put("scenario", mesure.scenario().name());
            carte.put("succes", mesure.succes());
            carte.put("dureeMs", mesure.dureeMs());
            carte.put("octetsTelecharges", mesure.octetsTelecharges());
            carte.put("picMoteurMo", mesure.picMoteurMo());
            carte.put("sommePicsEnfantsMo", mesure.sommePicsEnfantsMo());
            Map<String, Object> taches = new LinkedHashMap<>();
            for (Map.Entry<String, MesureScenario.TacheMesuree> tache
                    : mesure.taches().entrySet()) {
                Map<String, Object> vue = new LinkedHashMap<>();
                vue.put("etat", tache.getValue().etat());
                vue.put("dureeMs", tache.getValue().dureeMs());
                if (!tache.getValue().compteurs().isEmpty()) {
                    vue.put("compteurs", new LinkedHashMap<>(tache.getValue().compteurs()));
                }
                taches.put(tache.getKey(), vue);
            }
            carte.put("taches", taches);
            carte.put("detailEchec", mesure.detailEchec());
            mesures.add(carte);
        }
        racine.put("mesures", mesures);
        return racine;
    }

    /**
     * Rend le rapport Markdown : un en-tête (appareil, date, moteur,
     * sémantique des mesures), puis un tableau par projet — durées, compteurs
     * clés, octets, pics mémoire.
     *
     * @param rapport le rapport.
     * @return le texte Markdown.
     */
    public static String markdown(MesureScenario.Rapport rapport) {
        StringBuilder texte = new StringBuilder();
        texte.append("# Banc de performances — ").append(rapport.appareil()).append("\n\n");
        texte.append("- **Date** : ").append(rapport.dateIso()).append('\n');
        texte.append("- **Moteur** : ").append(rapport.versionMoteur()).append('\n');
        texte.append("- **Sémantique mémoire** : `picMoteurMo` = maximum échantillonné")
                .append(" du RSS du moteur PENDANT le scénario ; `sommePicsEnfantsMo` =")
                .append(" somme des pics propres des enfants vus (aapt2, compilation)")
                .append(" — borne haute, deux enfants successifs s'additionnent.")
                .append(" Valeurs `-1` : `/proc` illisible.\n");
        texte.append("- **Compteurs** : `fichiersRecompiles` (compileJava/compileKotlin),")
                .append(" `classesRedexees`, `seauxReconstruits`/`seauxRepris` (dex).\n\n");
        String projetCourant = null;
        for (MesureScenario mesure : rapport.mesures()) {
            if (!mesure.projet().equals(projetCourant)) {
                projetCourant = mesure.projet();
                texte.append("## ").append(projetCourant).append("\n\n");
                texte.append("| Scénario | Durée | Fichiers recompilés | Classes redexées |")
                        .append(" Octets téléchargés | Pic moteur | Pics enfants | Issue |\n");
                texte.append("|---|---|---|---|---|---|---|---|\n");
            }
            texte.append("| ").append(mesure.scenario().name()).append(" (")
                    .append(mesure.scenario().sens()).append(") | ")
                    .append(mesure.dureeMs()).append(" ms | ")
                    .append(sommeCompteur(mesure, "fichiersRecompiles")).append(" | ")
                    .append(sommeCompteur(mesure, "classesRedexees")).append(" | ")
                    .append(mesure.octetsTelecharges()).append(" octets | ")
                    .append(mesure.picMoteurMo()).append(" Mo | ")
                    .append(mesure.sommePicsEnfantsMo()).append(" Mo | ")
                    .append(mesure.succes() ? "réussi" : "ÉCHEC").append(" |\n");
        }
        if (!rapport.mesures().isEmpty()) {
            texte.append("\n## Détail par tâche (durées et compteurs)\n\n");
            for (MesureScenario mesure : rapport.mesures()) {
                if (!mesure.succes() && mesure.detailEchec() != null
                        && !mesure.detailEchec().isBlank()) {
                    texte.append("- **").append(mesure.projet()).append(' ')
                            .append(mesure.scenario().name()).append(" — ÉCHEC** : ")
                            .append(mesure.detailEchec()).append('\n');
                }
                for (Map.Entry<String, MesureScenario.TacheMesuree> tache
                        : mesure.taches().entrySet()) {
                    MesureScenario.TacheMesuree vue = tache.getValue();
                    if (vue.dureeMs() <= 0 && vue.compteurs().isEmpty()) {
                        continue; // Les À JOUR sans compteurs ne disent rien.
                    }
                    texte.append("- ").append(mesure.projet()).append(' ')
                            .append(mesure.scenario().name()).append(" · ")
                            .append(tache.getKey()).append(" : ").append(vue.etat())
                            .append(", ").append(vue.dureeMs()).append(" ms");
                    if (!vue.compteurs().isEmpty()) {
                        texte.append(" (");
                        boolean premier = true;
                        for (Map.Entry<String, Long> compteur : vue.compteurs().entrySet()) {
                            if (!premier) {
                                texte.append(", ");
                            }
                            premier = false;
                            texte.append(compteur.getKey()).append('=')
                                    .append(compteur.getValue());
                        }
                        texte.append(')');
                    }
                    texte.append('\n');
                }
            }
        } else {
            texte.append("_(aucune mesure)_\n");
        }
        return texte.toString();
    }

    /** La somme d'un compteur sur toutes les tâches de la mesure. */
    static long sommeCompteur(MesureScenario mesure, String compteur) {
        long somme = 0;
        for (MesureScenario.TacheMesuree tache : mesure.taches().values()) {
            Long valeur = tache.compteurs().get(compteur);
            if (valeur != null) {
                somme += valeur;
            }
        }
        return somme;
    }
}

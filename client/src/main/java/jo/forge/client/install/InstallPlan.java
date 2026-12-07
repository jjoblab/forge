package jo.forge.client.install;

import jo.forge.json.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Le plan d'installation (chantier 9, étape 1) : ce qui a changé entre l'APK
 * que la coquille a INSTALLÉ (l'instantané d'index couché à l'installation) et
 * le build COURANT (l'index que le moteur écrit à côté de chaque APK,
 * {@code unsigned.apk.index}).
 *
 * <p>Vit dans le module client depuis l'étape 2 (publié pour les coquilles —
 * l'application officielle consomme Forge comme bibliothèque versionnée et
 * partage le même plan que la coquille de référence).</p>
 *
 * <p>Les verdicts :</p>
 * <ul>
 *   <li>{@link Kind#UP_TO_DATE} — rien n'a changé, l'application installée
 *       EST le build courant : AUCUNE session à ouvrir (le plus rapide des
 *       chemins est de ne rien faire) ;</li>
 *   <li>{@link Kind#DEX_ONLY} — seules des entrées {@code classes*.dex} ont
 *       changé, le JEU d'entrées étant identique : la voie rapide (réinstaller
 *       sans dialogue — le dexopt des dex inchangés est déjà sauté par le
 *       système, qui clé les optimisations sur les sommes de contrôle) ; c'est
 *       aussi le candidat de l'échange à chaud (chantier 9, étape 2) ;</li>
 *   <li>{@link Kind#FULL} — changement structurel (ressources, manifeste
 *       fusionné, entrées ajoutées ou retirées — un {@code classes4.dex} de
 *       plus est structurel) : réinstallation complète.</li>
 * </ul>
 *
 * <p>Honnêteté : un instantané absent (première installation), illisible ou
 * d'un autre format vaut {@link Kind#FULL} — jamais un verdict déduit d'un
 * index qui mentirait (le motif de {@code ApkEntryIndex} côté moteur).</p>
 */
public final class InstallPlan {

    /** Le verdict du plan. */
    public enum Kind {

        /** Rien n'a changé : l'application installée est le build courant. */
        UP_TO_DATE,

        /** Seuls des dex ont changé (même jeu d'entrées) : la voie rapide. */
        DEX_ONLY,

        /** Changement structurel : réinstallation complète. */
        FULL
    }

    /**
     * Le plan rendu.
     *
     * @param kind           le verdict.
     * @param changedDex     les noms des dex changés (triés ; vide ailleurs).
     * @param changedEntries le nombre d'entrées changées (0 si à jour).
     * @param totalEntries   le nombre d'entrées du jeu commun.
     */
    public record Plan(Kind kind, List<String> changedDex, int changedEntries,
                       int totalEntries) {

        public Plan {
            changedDex = changedDex == null ? List.of() : List.copyOf(changedDex);
        }
    }

    private InstallPlan() {
        // Une lecture statique seulement.
    }

    /**
     * Compare l'instantané d'index de l'installation précédente et l'index du
     * build courant.
     *
     * @param installedIndex l'instantané ({@code installed.apk.index}) ; absent
     *                       à la première installation.
     * @param currentIndex   l'index du build courant ({@code unsigned.apk.index}).
     * @return le plan (jamais null ; {@link Kind#FULL} en cas de doute).
     */
    public static Plan of(Path installedIndex, Path currentIndex) {
        Map<String, EntryIndex> installed = readIndex(installedIndex);
        Map<String, EntryIndex> current = readIndex(currentIndex);
        if (installed == null || current == null || installed.isEmpty()
                || current.isEmpty()) {
            // Première installation, index illisible ou vide : honnêtement complet.
            return new Plan(Kind.FULL, List.of(), 0, 0);
        }
        if (!installed.keySet().equals(current.keySet())) {
            // Une entrée ajoutée ou retirée (un classes4.dex de plus, une
            // ressource en moins) : la structure de l'APK a bougé.
            return new Plan(Kind.FULL, List.of(), -1, current.size());
        }
        List<String> changed = new ArrayList<>();
        for (String name : current.keySet()) {
            if (!installed.get(name).sha().equals(current.get(name).sha())) {
                changed.add(name);
            }
        }
        if (changed.isEmpty()) {
            return new Plan(Kind.UP_TO_DATE, List.of(), 0, current.size());
        }
        // La voie rapide n'accepte que les DEX (groupe « d » de l'index moteur).
        for (String name : changed) {
            if (!"d".equals(current.get(name).group())) {
                return new Plan(Kind.FULL, List.of(), changed.size(),
                        current.size());
            }
        }
        return new Plan(Kind.DEX_ONLY, changed, changed.size(), current.size());
    }

    /** Une entrée d'index lue : le groupe et l'empreinte suffisent au plan. */
    private record EntryIndex(String group, String sha) {
    }

    /**
     * Lit un index d'APK (le format du moteur : {@code format}, {@code apkBase},
     * {@code entries{nom{g, sha, m, crc, size, csize, off}}}). Seuls le groupe
     * et l'empreinte servent — mais le format DOIT être celui attendu.
     *
     * @return les entrées par nom, ou {@code null} si absent/illisible/étranger.
     */
    private static Map<String, EntryIndex> readIndex(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            Object parsed = Json.parse(
                    new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?> root)
                    || !(root.get("format") instanceof Number format)
                    || format.intValue() != 1
                    || !(root.get("entries") instanceof Map<?, ?> mapped)) {
                return null;
            }
            Map<String, EntryIndex> entries = new TreeMap<>();
            for (Map.Entry<?, ?> entry : mapped.entrySet()) {
                if (!(entry.getKey() instanceof String name)
                        || !(entry.getValue() instanceof Map<?, ?> fields)
                        || !(fields.get("g") instanceof String group)
                        || !(fields.get("sha") instanceof String sha)) {
                    return null;
                }
                entries.put(name, new EntryIndex(group, sha));
            }
            return entries;
        } catch (IOException | RuntimeException unreadable) {
            return null; // Illisible : réinstallation complète, honnête.
        }
    }
}

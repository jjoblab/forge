package jo.forge.engine.pipeline.android;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Localisation des outils Android du moteur : binaire {@code aapt2} et jar de
 * plate-forme ({@code android.jar}).
 *
 * <p>Ordre de résolution (le premier gagne) :</p>
 * <ol>
 *   <li>propriétés système {@code forge.aapt2} et {@code forge.androidJar} (tests) ;</li>
 *   <li>répertoire du moteur : {@code components/aapt2-&lt;abi&gt;/aapt2} et
 *       {@code components/platform-&lt;api&gt;/android.jar} (installation réelle —
 *       l'ABI vient de la requête de build ; le composant {@code aapt2-&lt;abi&gt;} est
 *       publié depuis v0.2.8, prébuilt Android du projet ReVanced/aapt2) ;</li>
 *   <li>variables d'environnement {@code ANDROID_HOME}/{@code ANDROID_SDK_ROOT}
 *       (machine de développement, CI) : build-tools puis platforms.</li>
 * </ol>
 *
 * <p>Les messages d'absence sont actionnables : ils citent le composant manquant et la
 * façon de l'obtenir — un module Android sans ces outils échoue proprement.</p>
 */
public final class AndroidToolsLocator {

    private AndroidToolsLocator() {
    }

    /**
     * Localise le binaire aapt2.
     *
     * @param abi       ABI de l'appareil (pour le composant installé).
     * @param engineHome racine du moteur installé (peut être null).
     * @return le chemin exécutable.
     * @throws IllegalStateException si introuvable (message actionnable).
     */
    public static Path aapt2(String abi, Path engineHome) {
        Path perProperty = pathProperty("forge.aapt2");
        if (perProperty != null) {
            return perProperty;
        }
        if (engineHome != null) {
            Path component = engineHome.resolve("components")
                    .resolve("aapt2-" + abi).resolve("aapt2");
            if (Files.isRegularFile(component)) {
                return component;
            }
        }
        Path sdk = sdk();
        if (sdk != null) {
            try (var buildTools = Files.list(sdk.resolve("build-tools"))) {
                Path found = buildTools.filter(Files::isDirectory)
                        .sorted(java.util.Comparator.reverseOrder())
                        .map(of -> of.resolve("aapt2"))
                        .filter(Files::isRegularFile)
                        .findFirst().orElse(null);
                if (found != null) {
                    return found;
                }
            } catch (Exception ignored) {
                // Répertoire build-tools absent ou illisible : continue.
            }
        }
        throw new IllegalStateException(messageAapt2Introuvable(abi));
    }

    /**
     * Message d'absence d'aapt2, actionnable : il cite le composant exact de
     * l'assistant ({@code aapt2-<abi>}, publié depuis v0.2.8 — prébuilt Android
     * du projet ReVanced/aapt2, alignement 16 Ko) et les replis machine de
     * développement.
     *
     * <p>Package-privé pour être testé sans dépendre de l'environnement : la CI
     * porte un SDK local (ANDROID_HOME + build-tools), qui fait réussir la
     * résolution de secours — le chemin d'exception n'y est jamais pris.</p>
     *
     * @param abi ABI demandée (ex. {@code arm64-v8a}).
     * @return le message complet.
     */
    static String messageAapt2Introuvable(String abi) {
        return "aapt2 introuvable pour " + abi + " — installez le composant aapt2-"
                + abi + " (assistant du moteur) ou définissez forge.aapt2 / ANDROID_HOME";
    }

    /**
     * Localise le jar de la plate-forme Android.
     *
     * <p>Résolution tolérante (v0.4.8, rapport atelier : un projet configuré
     * pour l'API 35 sur un moteur dont seul platform-34 est installé échouait
     * NETTEMENT avant toute tâche) : la plate-forme EXACTE d'abord, sinon la
     * plus petite installée AU-DESSUS du niveau voulu (compiler contre une
     * plate-forme plus récente est sûr), sinon la plus haute installée
     * EN-DESSOUS — le projet continue de se construire, la tâche qui consomme
     * le jar signale la substitution (voir
     * {@link #levelOfJar(Path)}). L'échec franc ne reste que lorsqu'AUCUNE
     * plate-forme n'est installée.</p>
     *
     * @param api       niveau d'API cible.
     * @param engineHome racine du moteur installé (peut être null).
     * @return le chemin du jar.
     * @throws IllegalStateException si introuvable (message actionnable).
     */
    public static Path androidJar(int api, Path engineHome) {
        Path perProperty = pathProperty("forge.androidJar");
        if (perProperty != null) {
            return perProperty;
        }
        if (engineHome != null) {
            Path component = engineHome.resolve("components")
                    .resolve("platform-" + api).resolve("android.jar");
            if (Files.isRegularFile(component)) {
                return component;
            }
            // v0.4.8 : la plus petite installée au-dessus, sinon la plus haute
            // en-dessous — le composant exact manquant ne bloque plus le build.
            Path nearest = nearestPlatform(engineHome.resolve("components"), api);
            if (nearest != null) {
                return nearest;
            }
        }
        Path sdk = sdk();
        if (sdk != null) {
            // La plate-forme exacte, sinon la plus proche disponible au-dessus.
            for (int level = api; level <= api + 6; level++) {
                Path jar = sdk.resolve("platforms").resolve("android-" + level)
                        .resolve("android.jar");
                if (Files.isRegularFile(jar)) {
                    return jar;
                }
            }
            // v0.4.8 : …sinon la plus haute installée en dessous (machine de
            // développement : le gestionnaire de SDK reste la vraie réponse).
            Path nearest = nearestPlatform(sdk.resolve("platforms"), api);
            if (nearest != null) {
                return nearest;
            }
        }
        throw new IllegalStateException("android.jar (API " + api + ") introuvable — "
                + "installez le composant platform-" + api + " ou définissez "
                + "forge.androidJar / ANDROID_HOME");
    }

    /**
     * La plate-forme installée la plus PROCHE d'un niveau voulu : la plus
     * petite STRICTEMENT AU-DESSUS (compiler contre plus récent est sûr),
     * sinon la plus haute en dessous. Retourne le fichier {@code android.jar}
     * ou null si le répertoire n'en contient aucune.
     *
     * <p>Le répertoire peut être celui des composants du moteur
     * ({@code platform-<api>/android.jar}) ou celui d'un SDK
     * ({@code android-<api>/android.jar}) : les deux nommages sont lus.</p>
     */
    private static Path nearestPlatform(Path platformsDir, int api) {
        if (!Files.isDirectory(platformsDir)) {
            return null;
        }
        int above = Integer.MAX_VALUE;
        int below = -1;
        try (var directories = Files.list(platformsDir)) {
            for (Path directory : directories.filter(Files::isDirectory).toList()) {
                if (!Files.isRegularFile(directory.resolve("android.jar"))) {
                    continue;
                }
                int level = levelOfDir(directory);
                if (level < 0) {
                    continue;
                }
                if (level > api && level < above) {
                    above = level;
                } else if (level <= api && level > below) {
                    below = level;
                }
            }
        } catch (Exception ignored) {
            // Répertoire illisible : aucune plate-forme retenue.
            return null;
        }
        if (above != Integer.MAX_VALUE) {
            return platformsDir.resolve(prefixOf(platformsDir) + above)
                    .resolve("android.jar");
        }
        if (below >= 0) {
            return platformsDir.resolve(prefixOf(platformsDir) + below)
                    .resolve("android.jar");
        }
        return null;
    }

    /** Le préfixe de nommage des répertoires de plateformes du dossier
     * ({@code platform-} pour les composants du moteur, {@code android-} pour
     * un SDK) — déduit du premier répertoire conforme. */
    private static String prefixOf(Path platformsDir) {
        try (var directories = Files.list(platformsDir)) {
            for (Path directory : directories.filter(Files::isDirectory).toList()) {
                String name = directory.getFileName().toString();
                if (name.startsWith("platform-")
                        && Files.isRegularFile(directory.resolve("android.jar"))) {
                    return "platform-";
                }
            }
        } catch (Exception ignored) {
            // Illisible : le nommage SDK par défaut.
        }
        return "android-";
    }

    /**
     * Le niveau d'API d'un répertoire de plate-forme ({@code platform-34} ou
     * {@code android-34}), ou {@code -1} si le nom n'est pas conforme.
     */
    private static int levelOfDir(Path platformDir) {
        String name = platformDir.getFileName().toString();
        String number = null;
        if (name.startsWith("platform-")) {
            number = name.substring("platform-".length());
        } else if (name.startsWith("android-")) {
            number = name.substring("android-".length());
        }
        if (number == null) {
            return -1;
        }
        try {
            return Integer.parseInt(number);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /**
     * Le niveau d'API d'un {@code android.jar} résolu, quand il vit dans un
     * répertoire de plate-forme nommé ({@code components/platform-34/} du
     * moteur ou {@code platforms/android-34/} d'un SDK) — {@code -1} sinon
     * (propriété système, chemin exotique : pas de substitution à signaler).
     *
     * <p>Sert à la tâche qui consomme le jar pour SIGNALER la substitution
     * (v0.4.8) : le build continue, l'utilisateur sait pourquoi.</p>
     */
    public static int levelOfJar(Path androidJar) {
        Path parent = androidJar != null ? androidJar.getParent() : null;
        return parent == null ? -1 : levelOfDir(parent);
    }

    /**
     * Niveau d'API le plus élevé des plate-formes installées dans le moteur.
     *
     * <p>Sert aux modules sans facette Android (bibliothèques Java sur ART) :
     * ils compilent contre la plate-forme installée, puisque leur code tourne
     * sur l'appareil qui porte cette installation.</p>
     *
     * @param engineHome racine du moteur installé (peut être null).
     * @return le niveau le plus élevé, ou {@code -1} si aucune plate-forme.
     */
    public static int platformPlusHigh(Path engineHome) {
        if (engineHome == null) {
            return -1;
        }
        Path components = engineHome.resolve("components");
        if (!Files.isDirectory(components)) {
            return -1;
        }
        int PlusHigh = -1;
        try (var platforms = Files.list(components)) {
            for (Path directory : platforms.filter(Files::isDirectory).toList()) {
                if (!Files.isRegularFile(directory.resolve("android.jar"))) {
                    continue;
                }
                String name = directory.getFileName().toString();
                if (!name.startsWith("platform-")) {
                    continue;
                }
                try {
                    PlusHigh = Math.max(PlusHigh,
                            Integer.parseInt(name.substring("platform-".length())));
                } catch (NumberFormatException ignored) {
                    // Répertoire non conforme : ignoré.
                }
            }
        } catch (Exception ignored) {
            // Composants illisibles : aucune plate-forme retenue.
        }
        return PlusHigh;
    }

    private static Path pathProperty(String property) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            return null;
        }
        Path path = Path.of(value);
        if (!Files.isRegularFile(path)) {
            throw new IllegalStateException("La propriété " + property
                    + " pointe un fichier absent : " + value);
        }
        return path;
    }

    private static Path sdk() {
        for (String variable : List.of("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            String value = System.getenv(variable);
            if (value != null && !value.isBlank()) {
                return Path.of(value);
            }
        }
        return null;
    }
}

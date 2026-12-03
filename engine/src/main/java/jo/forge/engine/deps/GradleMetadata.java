package jo.forge.engine.deps;

import jo.forge.json.Json;
import jo.forge.json.JsonException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Métadonnées de module Gradle (le {@code *.module} JSON publié à côté du
 * {@code .pom} par les bibliothèques construites par Gradle) : le sous-ensemble
 * dont la résolution a besoin pour SÉLECTIONNER UNE VARIANTE.
 *
 * <p><b>Pourquoi</b> : une bibliothèque multiplate-forme (KMP) publie ses
 * variantes — {@code -android}, {@code -jvm} — sous des coordonnées DIFFÉRENTES
 * mais son POM pont les énumère toutes avec des versions placeholder, et les
 * bibliothèques androidx (compose compris) ne sont pas consommables par un
 * résolveur POM seul. Le {@code .module} dit quelle variante correspond à quelle
 * consommation (attributs Gradle) : sélectionner la variante ici, c'est ne
 * télécharger QUE le bon artefact ({@code ui-android} et jamais {@code ui-jvm}),
 * et suivre SES dépendances (api et runtime), pas celles du pont.</p>
 *
 * <p><b>Dégradation honnête</b> : un {@code .module} absent ou malformé ramène
 * la résolution au POM (chemin historique). Ce module ne modélise NI les
 * conflits de capacités entre modules ({@code collection} vs
 * {@code collection-ktx}) — reste une préoccupation du dexage, consignée — NI
 * l'algorithme complet de négociation Gradle : les filtres durs et le score
 * ci-dessous suffisent à préférer {@code -android} à {@code -jvm} à
 * {@code common} pour une cible Android, l'inverse pour une cible JVM.</p>
 */
public final class GradleMetadata {

    /** Clés d'attributs Gradle qui portent la sélection. */
    private static final String CATEGORY = "org.gradle.category";
    private static final String USAGE = "org.gradle.usage";
    private static final String ELEMENTS_LIBRARY = "org.gradle.libraryelements";
    private static final String TYPE_FLAT_SHAPE = "org.jetbrains.kotlin.platform.type";
    private static final String ENVIRONMENT_JVM = "org.gradle.jvm.environment";

    /** Usages JVM consommables (une bibliothèque Kotlin pure ne publie que kotlin-*). */
    private static final Set<String> USAGES_JVM = Set.of(
            "java-api", "java-runtime", "kotlin-api", "kotlin-runtime");

    private GradleMetadata() {
    }

    /** Un module Gradle : ses variantes publiées. */
    public record Module(String groupe, String name, String version,
                         List<Variant> variants) {
    }

    /**
     * Une variante publiée : attributs de négociation, dépendances,
     * contraintes d'alignement, fichiers, et la redirection
     * {@code available-at} vers le module qui porte réellement les fichiers
     * (le cas des racines KMP : {@code ui} redirige vers {@code ui-android}).
     */
    public record Variant(String name, Map<String, String> attributes,
                           List<Dependency> dependencies,
                           List<Dependency> constraints,
                           List<String> files,
                           Availability availableAt) {
    }

    /**
     * Une dépendance (ou contrainte) de variante : la version résoluble est
     * {@code requires}, sinon {@code strictly}, sinon {@code prefers} — la
     * plupart des éditeurs ne mettent que {@code requires}.
     */
    public record Dependency(String groupe, String name, String version,
                             Map<String, String> attributes, Set<String> exclusions) {
    }

    /** Redirection {@code available-at} vers le module porteur des fichiers. */
    public record Availability(String groupe, String name, String version) {
    }

    /**
     * Analyse un document {@code .module}.
     *
     * @param octets le contenu binaire du fichier.
     * @return le module, ou vide si le document est absent de forme ou malformé
     *         (la résolution retombe alors sur le POM).
     */
    public static Optional<Module> analyze(byte[] bytes) {
        try {
            Object root = Json.parse(new String(bytes,
                    java.nio.charset.StandardCharsets.UTF_8));
            if (!(root instanceof Map<?, ?> carte)) {
                return Optional.empty();
            }
            Object component = carte.get("component");
            List<Variant> variants = new ArrayList<>();
            if (carte.get("variants") instanceof List<?> list) {
                for (Object element : list) {
                    variant(element).ifPresent(variants::add);
                }
            }
            if (variants.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(new Module(
                    component instanceof Map<?, ?> c && c.get("group") instanceof String g
                            ? g : null,
                    component instanceof Map<?, ?> c
                            && c.get("module") instanceof String n ? n : null,
                    component instanceof Map<?, ?> c
                            && c.get("version") instanceof String v ? v : null,
                    List.copyOf(variants)));
        } catch (JsonException | ClassCastException | NullPointerException malformed) {
            return Optional.empty();
        }
    }

    /**
     * Sélectionne la variante de compilation (usage {@code *-api} de préférence,
     * repli sur l'ensemble des candidats quand la bibliothèque ne publie que du
     * runtime) pour une cible Android ({@code androidJvm}) ou JVM ({@code jvm}).
     *
     * @param module  le module Gradle.
     * @param android cible Android (application / bibliothèque Android).
     * @return la variante retenue, ou vide si aucune ne convient (repli POM).
     */
    public static Optional<Variant> select(Module module, boolean android) {
        return select(module, android, false);
    }

    /**
     * Sélectionne la variante d'EXÉCUTION ({@code *-runtime}) : elle porte les
     * dépendances runtime-seulement (l'équivalent GMM de la portée Maven
     * {@code runtime}) que la fermeture d'exécution doit suivre. Vide quand le
     * module n'en publie pas (la variante api portait déjà tout).
     */
    public static Optional<Variant> variantRuntime(Module module, boolean android) {
        return select(module, android, true);
    }

    private static Optional<Variant> select(Module module, boolean android,
                                                   boolean runtime) {
        List<Variant> candidates = new ArrayList<>();
        for (Variant variant : module.variants()) {
            if (!passesFiltersHard(variant)) {
                continue;
            }
            String usage = variant.attributes().get(USAGE);
            boolean isApi = usage != null && usage.endsWith("-api");
            boolean isRuntime = usage != null && usage.endsWith("-runtime");
            if (runtime ? isRuntime : (isApi || isRuntime)) {
                candidates.add(variant);
            }
        }
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        // Préférence api pour la sélection de compilation (repli : runtime seul).
        List<Variant> bassin = candidates;
        if (!runtime) {
            List<Variant> api = candidates.stream()
                    .filter(v -> v.attributes().get(USAGE) != null
                            && v.attributes().get(USAGE).endsWith("-api")).toList();
            if (!api.isEmpty()) {
                bassin = api;
            }
        }
        Variant best = null;
        int bestScore = Integer.MIN_VALUE;
        for (Variant variant : bassin) {
            int score = score(variant, android);
            if (score > bestScore
                    || (score == bestScore && best != null
                        && variant.name().compareTo(best.name()) > 0)) {
                best = variant;
                bestScore = score;
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Rejette les variantes qu'aucune consommation JVM/Android ne saurait
     * satisfaire : documentation (sources/métadonnées), klib natif, js, wasm,
     * éléments de classes secondaires.
     */
    private static boolean passesFiltersHard(Variant variant) {
        Map<String, String> attributes = variant.attributes();
        String category = attributes.get(CATEGORY);
        if (category != null && !"library".equals(category)) {
            return false;
        }
        String usage = attributes.get(USAGE);
        if (usage != null && !USAGES_JVM.contains(usage)) {
            return false;
        }
        String elements = attributes.get(ELEMENTS_LIBRARY);
        if (elements != null && !"jar".equals(elements) && !"aar".equals(elements)) {
            return false;
        }
        String flatShape = attributes.get(TYPE_FLAT_SHAPE);
        if (flatShape != null && !"androidJvm".equals(flatShape)
                && !"jvm".equals(flatShape) && !"common".equals(flatShape)) {
            return false;
        }
        return true;
    }

    /**
     * Le score : {@code platform.type} d'abord (la règle qui porte la décision —
     * la plateforme demandée gagne, une bibliothèque non-KMP sans attribut de
     * plateforme est neutre, jamais pénalisée), puis l'environnement JVM, puis
     * l'usage (api > runtime, java > kotlin). Départage final par le nom.
     */
    private static int score(Variant variant, boolean android) {
        int score = 0;
        String flatShape = variant.attributes().get(TYPE_FLAT_SHAPE);
        String requested = android ? "androidJvm" : "jvm";
        if (requested.equals(flatShape)) {
            score += 100;
        } else if (flatShape == null) {
            score += 20;
        } else if ("jvm".equals(flatShape)) {
            score += 10;
        } else if ("common".equals(flatShape)) {
            score += 5;
        }
        String environment = variant.attributes().get(ENVIRONMENT_JVM);
        String wanted = android ? "android" : "standard-jvm";
        if (wanted.equals(environment)) {
            score += 50;
        } else if ("standard-jvm".equals(environment)) {
            score += 1;
        }
        score += switch (variant.attributes().getOrDefault(USAGE, "")) {
            case "java-api" -> 4;
            case "java-runtime" -> 2;
            case "kotlin-api" -> 1;
            default -> 0;
        };
        return score;
    }

    /** Analyse une variante du JSON. */
    private static Optional<Variant> variant(Object element) {
        if (!(element instanceof Map<?, ?> carte) || !(carte.get("name") instanceof String name)) {
            return Optional.empty();
        }
        Map<String, String> attributes = attributes(carte.get("attributes"));
        List<Dependency> dependencies = dependencies(carte.get("dependencies"));
        List<Dependency> constraints = dependencies(carte.get("dependencyConstraints"));
        List<String> files = new ArrayList<>();
        if (carte.get("files") instanceof List<?> list) {
            for (Object file : list) {
                if (file instanceof Map<?, ?> f && f.get("name") instanceof String n) {
                    files.add(n);
                }
            }
        }
        Availability availableAt = null;
        if (carte.get("available-at") instanceof Map<?, ?> at
                && at.get("group") instanceof String g
                && at.get("module") instanceof String m
                && at.get("version") instanceof String v) {
            availableAt = new Availability(g, m, v);
        }
        return Optional.of(new Variant(name, attributes, dependencies, constraints,
                List.copyOf(files), availableAt));
    }

    /** Analyse une liste de dépendances/contraintes (version : requires > strictly > prefers). */
    private static List<Dependency> dependencies(Object value) {
        List<Dependency> result = new ArrayList<>();
        if (!(value instanceof List<?> list)) {
            return result;
        }
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> carte)
                    || !(carte.get("group") instanceof String groupe)
                    || !(carte.get("module") instanceof String name)) {
                continue;
            }
            String version = null;
            if (carte.get("version") instanceof Map<?, ?> v) {
                if (v.get("requires") instanceof String r) {
                    version = r;
                } else if (v.get("strictly") instanceof String s) {
                    version = s;
                } else if (v.get("prefers") instanceof String p) {
                    version = p;
                }
            }
            Set<String> exclusions = new LinkedHashSet<>();
            if (carte.get("excludes") instanceof List<?> excluded) {
                for (Object exclusion : excluded) {
                    if (exclusion instanceof Map<?, ?> e && e.get("group") instanceof String g
                            && e.get("module") instanceof String m) {
                        exclusions.add(g + ":" + m);
                    }
                }
            }
            result.add(new Dependency(groupe, name, version,
                    attributes(carte.get("attributes")), Set.copyOf(exclusions)));
        }
        return result;
    }

    /** Coerce les valeurs d'attributs (chaîne, nombre, booléen) en chaînes. */
    private static Map<String, String> attributes(Object value) {
        Map<String, String> result = new LinkedHashMap<>();
        if (!(value instanceof Map<?, ?> carte)) {
            return result;
        }
        for (Map.Entry<?, ?> entered : carte.entrySet()) {
            if (entered.getKey() instanceof String key && entered.getValue() != null) {
                Object val = entered.getValue();
                result.put(key, val instanceof String s ? s : String.valueOf(val));
            }
        }
        return result;
    }
}

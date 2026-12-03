package jo.forge.setup.manifest;

import jo.forge.json.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Lecture et écriture du manifeste : JSON vers {@link EngineManifest} et réciproquement.
 *
 * <p>La lecture est défensive : champs obligatoires vérifiés, types contrôlés, dépendances
 * résolues contre les identifiants présents (aucune référence pendante).</p>
 */
public final class ManifestCodec {

    private ManifestCodec() {
        // Utilitaire statique : pas d'instanciation.
    }

    /**
     * Analyse le contenu d'un manifeste.
     *
     * @param json texte JSON du manifeste.
     * @return le manifeste validé.
     * @throws ManifestException si le contenu est mal formé ou incohérent.
     */
    public static EngineManifest parse(String json) {
        Object root;
        try {
            root = Json.parse(json);
        } catch (jo.forge.json.JsonException malformed) {
            throw new ManifestException("Manifeste illisible : " + malformed.getMessage());
        }
        if (!(root instanceof Map<?, ?> object)) {
            throw new ManifestException("Le manifeste doit être un objet JSON");
        }
        int manifestVersion = integer(object, "manifestVersion");
        String engineVersion = string(object, "engineVersion");
        int minAppVersion = integer(object, "minAppVersion");
        String publishedAt = string(object, "publishedAt");
        // Séquence anti-recul (constat M-2) : optionnelle — les manifestes
        // antérieurs au mécanisme (et ceux produits sans numéro) valent 0.
        long sequence = 0;
        Object sequenceRaw = object.get("séquence");
        if (sequenceRaw instanceof Number count) {
            sequence = count.longValue();
        } else if (sequenceRaw != null) {
            throw new ManifestException("Champ séquence non numérique");
        }
        Object raw = object.get("components");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw new ManifestException("components doit être un tableau non vide");
        }
        List<ComponentManifest> components = new ArrayList<>();
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> component)) {
                throw new ManifestException("Chaque composant doit être un objet JSON");
            }
            components.add(parseComponent(component));
        }
        return new EngineManifest(manifestVersion, engineVersion,
                minAppVersion, publishedAt, components, sequence);
    }

    /**
     * Sérialise un manifeste (ordre des champs stable, pour la relecture et le diff).
     * L'empreinte de contenu, présente depuis v0.2.9, n'est écrite que quand elle
     * existe — les manifestes sans empreinte restent conformes au format lu par les
     * coquilles antérieures (les champs inconnus sont ignorés à l'analyse).
     *
     * @param manifest manifeste à sérialiser.
     * @return le texte JSON correspondant.
     */
    public static String write(EngineManifest manifest) {
        List<Object> components = new ArrayList<>();
        for (ComponentManifest component : manifest.components()) {
            Map<String, Object> object = new java.util.LinkedHashMap<>();
            object.put("id", component.id());
            object.put("version", component.version());
            object.put("size", component.size());
            object.put("sha256", component.sha256());
            object.put("urls", component.urls());
            object.put("abis", component.abis());
            object.put("minAppVersion", component.minAppVersion());
            object.put("depends", component.depends());
            if (component.fingerprint() != null) {
                object.put("empreinte", component.fingerprint());
            }
            components.add(object);
        }
        Map<String, Object> root = new java.util.LinkedHashMap<>();
        root.put("manifestVersion", manifest.manifestVersion());
        root.put("engineVersion", manifest.engineVersion());
        root.put("minAppVersion", manifest.minAppVersion());
        root.put("publishedAt", manifest.publishedAt());
        root.put("components", components);
        if (manifest.sequence() > 0) {
            // Séquence anti-recul (constat M-2) : écrite seulement quand elle
            // existe — les sorties des manifestes sans séquence restent octet
            // pour octet celles d'avant (tests et coquilles anciennes).
            root.put("séquence", manifest.sequence());
        }
        return Json.write(root);
    }

    /**
     * Analyse un composant individuel. Le schéma HTTPS est vérifié ici : c'est la
     * frontière de confiance (le constructeur programme n'impose rien).
     */
    private static ComponentManifest parseComponent(Map<?, ?> component) {
        String id = string(component, "id");
        String version = string(component, "version");
        long size = integer(component, "size");
        String sha256 = string(component, "sha256");
        List<String> urls = listOfStrings(component.get("urls"), "urls de " + id);
        for (String url : urls) {
            if (!url.startsWith("https://")) {
                throw new ManifestException(
                        "URL non HTTPS refusée pour " + id + " : " + url);
            }
        }
        List<String> abis = listOfStrings(component.get("abis"), "abis de " + id);
        int minAppVersion = integer(component, "minAppVersion");
        List<String> depends = listOfStrings(component.get("depends"), "depends de " + id);
        // Empreinte de contenu : optionnelle (manifestes antérieurs à v0.2.9),
        // contrôlée quand présente — une empreinte mal formée est un manifeste
        // mal construit, pas un cas tolérable.
        String fingerprint = component.get("empreinte") == null
                ? null : string(component, "empreinte");
        return new ComponentManifest(id, version, size, sha256, urls, abis, minAppVersion,
                depends, fingerprint);
    }

    private static String string(Map<?, ?> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new ManifestException("Champ " + key + " manquant ou invalide");
        }
        return text;
    }

    private static int integer(Map<?, ?> object, String key) {
        Object value = object.get(key);
        if (!(value instanceof Number count)) {
            throw new ManifestException("Champ " + key + " manquant ou non numérique");
        }
        return count.intValue();
    }

    private static List<String> listOfStrings(Object value, String description) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new ManifestException(description + " doit être un tableau");
        }
        List<String> strings = new ArrayList<>();
        for (Object element : list) {
            if (!(element instanceof String text)) {
                throw new ManifestException(description + " contient un non-texte");
            }
            strings.add(text);
        }
        return strings;
    }
}

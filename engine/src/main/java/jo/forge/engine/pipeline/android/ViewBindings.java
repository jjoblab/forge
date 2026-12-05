package jo.forge.engine.pipeline.android;

import jo.forge.engine.util.SafeDom;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Le modèle d'une classe ViewBinding dérivée d'un layout Android (v0.2.18) :
 * ce que la tâche {@code generateViewBinding} compile — une réimplémentation
 * de la SÉMANTIQUE du générateur d'AGP (écrite à partir de son comportement
 * documenté et observé, pas de son code).
 *
 * <p>Règles reprises d'AGP :</p>
 * <ul>
 *   <li>une classe {@code <Layout>Binding} par NOM de layout (les variantes
 *       de configuration {@code layout/}, {@code layout-land/}… fusionnent :
 *       l'UNION de leurs ids — une vue présente dans UNE configuration a son
 *       champ) ;</li>
 *   <li>un champ public final par {@code android:id="@+id/…"} (les ids du
 *       framework {@code @android:id/…} n'en produisent pas), nommé en
 *       camelCase depuis l'id ({@code foo_bar} → {@code fooBar}), typé par la
 *       classe de la balise résolue comme le fait l'inflater ;</li>
 *   <li>un {@code <include>} DANS ce module expose la LIAISON du layout
 *       inclus (le champ appelle sa méthode {@code bind}) ; un include d'un
 *       autre module ou sans identifiant reste une {@code android.view.View} ;
 *       un include SANS id ne produit AUCUN champ (rien à quoi le lier) ;</li>
 *   <li>{@code tools:viewBindingIgnore="true"} sur la racine écarte le layout
 *       entier, sur une vue écarte cette vue ;</li>
 *   <li>la racine d'un layout {@code <merge>} est la {@code android.view.View}
 *       passée à l'attach (le binding des sous-vues se fait par
 *       findViewById sur cette racine).</li>
 * </ul>
 *
 * <p>Limite assumée (consignée dans limites-et-suite.md) : un
 * {@code <ViewStub>} porte un champ de type {@code android.view.ViewStub} —
 * AGP l'enveloppe dans un {@code ViewStubProxy} qui re-lie à l'inflation ;
 * le type brut compile et s'utilite de la même façon à la compilation.</p>
 */
final class ViewBindings {

    /** L'espace de noms android des attributs de layout. */
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    /** L'espace de noms tools (viewBindingIgnore). */
    private static final String TOOLS_NS = "http://schemas.android.com/tools";

    /** Le suffixe de paquet des classes générées (convention AGP). */
    private static final String SUFFIXED_PKG = "databinding";

    /** Les balises de vues du framework qui vivent en android.view (pas widget). */
    private static final Set<String> PKG_VIEW = Set.of("View", "ViewGroup",
            "ViewStub", "SurfaceView", "TextureView");

    /** Une liaison dérivée d'un layout. */
    record Binding(String nameLayout, String nameClazz, String pkg,
                   String typeViewRoot, List<Field> fields) {
    }

    /**
     * Un champ de liaison (une vue identifiée du layout).
     *
     * @param nullable la vue est ABSENTE d'au moins une configuration
     *                 (layout-land, layout-v21…) — AGP annote alors
     *                 {@code @Nullable} : sans elle, Kotlin traite le champ
     *                 comme non nul et un NullPointerException guette en
     *                 paysage (constat F8).
     */
    record Field(String name, String idResource, String typeView,
                 boolean bindingIncluded, boolean nullable) {

        /** Forme historique sans nullabilité (toujours présente). */
        Field(String name, String idResource, String typeView,
              boolean bindingIncluded) {
            this(name, idResource, typeView, bindingIncluded, false);
        }
    }

    private ViewBindings() {
    }

    /** Le paquet des liaisons d'un module : {@code <namespace>.databinding}. */
    static String pkg(String namespace) {
        return namespace.isBlank() ? SUFFIXED_PKG
                : namespace + "." + SUFFIXED_PKG;
    }

    /** {@code activity_main} → {@code ActivityMainBinding} (règle AGP). */
    static String nameClazz(String nameLayout) {
        StringBuilder name = new StringBuilder();
        for (String segment : nameLayout.split("_")) {
            if (segment.isEmpty()) {
                continue;
            }
            name.append(Character.toUpperCase(segment.charAt(0)))
                    .append(segment.substring(1));
        }
        return name + "Binding";
    }

    /** {@code foo_bar} → {@code fooBar} (règle AGP). */
    static String nameField(String id) {
        String[] segments = id.split("_");
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].isEmpty()) {
                continue;
            }
            if (i == 0) {
                name.append(segments[i]);
            } else {
                name.append(Character.toUpperCase(segments[i].charAt(0)))
                        .append(segments[i].substring(1));
            }
        }
        return name.isEmpty() ? id : name.toString();
    }

    /**
     * Toutes les liaisons des layouts PROPRES du module (les rés d'un AAR ne
     * génèrent rien chez le consommateur), triées par nom — sortie stable et
     * dédupliquée.
     *
     * @param répertoiresRes les répertoires res du module.
     * @param namespace      l'espace de noms du module.
     * @return les liaisons, triées par nom de layout.
     * @throws IOException si un layout est illisible.
     */
    static List<Binding> bindings(List<Path> directoriesRes, String namespace)
            throws IOException {
        Map<String, List<Path>> perName = new LinkedHashMap<>();
        for (Path res : directoriesRes) {
            if (!Files.isDirectory(res)) {
                continue;
            }
            try (var dir = Files.list(res)) {
                dir.filter(Files::isDirectory)
                        .filter(of -> of.getFileName().toString()
                                .split("-", 2)[0].equals("layout"))
                        .forEach(of -> {
                            try (var files = Files.list(of)) {
                                files.filter(f -> f.toString().endsWith(".xml"))
                                        .forEach(f -> perName
                                                .computeIfAbsent(nameWithoutExtension(f),
                                                        k -> new ArrayList<>())
                                                .add(f));
                            } catch (IOException failure) {
                                throw new java.io.UncheckedIOException(failure);
                            }
                        });
            } catch (java.io.UncheckedIOException failure) {
                throw failure.getCause();
            }
        }
        Set<String> layoutsKnown = perName.keySet();
        List<Binding> bindings = new ArrayList<>();
        for (Map.Entry<String, List<Path>> entered : perName.entrySet()) {
            Binding binding = binding(entered.getKey(), entered.getValue(),
                    namespace, layoutsKnown);
            if (binding != null) {
                bindings.add(binding);
            }
        }
        bindings.sort((a, b) -> a.nameLayout().compareTo(b.nameLayout()));
        return bindings;
    }

    /** La liaison d'un nom de layout, union de toutes ses configurations. */
    private static Binding binding(String nameLayout, List<Path> files,
                                   String namespace, Set<String> layoutsKnown)
            throws IOException {
        List<LayoutAnalysis> analyses = new ArrayList<>();
        for (Path file : files) {
            LayoutAnalysis analysis = analyze(file);
            if (analysis != null) {
                analyses.add(analysis);
            }
        }
        if (analyses.isEmpty()) {
            return null;
        }
        // tools:viewBindingIgnore sur la racine d'UNE configuration écarte le
        // layout ENTIER (le binding ne peut pas ignorer une config : le champ
        // manquerait au runtime).
        if (analyses.stream().anyMatch(a -> a.ignored)) {
            return null;
        }
        Map<String, Field> fields = new LinkedHashMap<>();
        String typeRoot = "android.view.View";
        for (LayoutAnalysis analysis : analyses) {
            if (!analysis.rootMerge) {
                typeRoot = typeOfView(analysis.tagRoot, analysis.clazzRoot);
            }
            for (ViewRaw view : analysis.views) {
                fields.computeIfAbsent(nameField(view.id),
                        name -> fieldOf(name, view, namespace, layoutsKnown));
            }
        }
        // Constat F8 : un id absent d'AU MOINS UNE configuration rend la vue
        // nulle dans cette configuration — le champ est @Nullable, comme AGP
        // (sinon Kotlin le croit non nul, et le paysage le dément).
        Map<String, Boolean> presentInAll = new LinkedHashMap<>();
        for (String id : fields.values().stream().map(Field::idResource).toList()) {
            presentInAll.put(id, analyses.stream()
                    .allMatch(a -> a.ids.contains(id)));
        }
        List<Field> fieldsFinal = new ArrayList<>();
        for (Field field : fields.values()) {
            fieldsFinal.add(presentInAll.get(field.idResource())
                    ? field : new Field(field.name(), field.idResource(),
                    field.typeView(), field.bindingIncluded(), true));
        }
        return new Binding(nameLayout, nameClazz(nameLayout), pkg(namespace),
                typeRoot, fieldsFinal);
    }

    /** Le champ dérivé d'une vue identifiée (vue simple ou include interne). */
    private static Field fieldOf(String name, ViewRaw view, String namespace,
                                 Set<String> layoutsKnown) {
        if (view.layoutIncluded != null && layoutsKnown.contains(view.layoutIncluded)) {
            return new Field(name, view.id,
                    pkg(namespace) + "." + nameClazz(view.layoutIncluded), true);
        }
        return new Field(name, view.id, typeOfView(view.tag, view.clazz), false);
    }

    /** Le type pleinement qualifié d'une balise de vue, comme l'inflater la résout. */
    private static String typeOfView(String tag, String attributeClazz) {
        if (tag.contains(".")) {
            return tag; // Déjà qualifiée : vue AndroidX ou personnalisée.
        }
        return switch (tag) {
            case "merge", "include", "fragment" -> "android.view.View";
            case "view" -> attributeClazz.isBlank() ? "android.view.View"
                    : attributeClazz;
            case "WebView" -> "android.webkit.WebView";
            default -> PKG_VIEW.contains(tag)
                    ? "android.view." + tag : "android.widget." + tag;
        };
    }

    /** Le résultat de l'analyse d'un fichier de layout. */
    private record LayoutAnalysis(boolean ignored, boolean rootMerge,
                                  java.util.Set<String> ids,
                                 String tagRoot, String clazzRoot,
                                 List<ViewRaw> views) {
    }

    /** Une vue identifiée du layout, avant résolution de type. */
    private record ViewRaw(String id, String tag, String clazz,
                            String layoutIncluded) {
    }

    /**
     * Analyse un layout par le DOM durci (DOCTYPE refusé par scan, résolveur
     * d'entités vide — un layout est une donnée locale, jamais une entité
     * externe).
     */
    private static LayoutAnalysis analyze(Path file) throws IOException {
        Document document;
        try {
            byte[] bytes = Files.readAllBytes(file);
            SafeDom.refuseDoctype(bytes);
            document = SafeDom.newParseur(true)
                    .parse(new java.io.ByteArrayInputStream(bytes));
        } catch (Exception failure) {
            throw new IOException("layout illisible : " + file + " ("
                    + failure.getMessage() + ")", failure);
        }
        Element root = document.getDocumentElement();
        boolean ignored = "true".equals(
                root.getAttributeNS(TOOLS_NS, "viewBindingIgnore"));
        String tagRoot = root.getTagName();
        List<ViewRaw> views = new ArrayList<>();
        walk(root, views);
        // Constat F8 : les IDS de CETTE configuration — l'absence d'un id
        // dans l'une d'elles rend la vue @Nullable.
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        for (ViewRaw view : views) {
            ids.add(view.id);
        }
        return new LayoutAnalysis(ignored, "merge".equals(tagRoot),
                java.util.Collections.unmodifiableSet(ids),
                tagRoot, root.getAttribute("class"), views);
    }

    /** Parcourt les éléments en profondeur, collectant les vues identifiées. */
    private static void walk(Element root, List<ViewRaw> views) {
        List<Element> stack = new ArrayList<>();
        stack.add(root);
        while (!stack.isEmpty()) {
            Element element = stack.remove(stack.size() - 1);
            if (!"true".equals(
                    element.getAttributeNS(TOOLS_NS, "viewBindingIgnore"))) {
                String id = idOf(element);
                if (id != null) {
                    String layoutIncluded = "include".equals(element.getTagName())
                            && element.getAttribute("layout")
                                    .startsWith("@layout/")
                            ? element.getAttribute("layout")
                                    .substring("@layout/".length())
                            : null;
                    views.add(new ViewRaw(id, element.getTagName(),
                            element.getAttribute("class"), layoutIncluded));
                }
            }
            for (Node nœud = element.getFirstChild(); nœud != null;
                 nœud = nœud.getNextSibling()) {
                if (nœud instanceof Element child) {
                    stack.add(child);
                }
            }
        }
    }

    /**
     * L'id LOCAL d'une vue ({@code @+id/foo} → {@code foo}) ; les ids du
     * framework ({@code @android:id/…}) ne portent pas de champ.
     */
    private static String idOf(Element element) {
        String raw = element.getAttributeNS(ANDROID_NS, "id");
        if (raw.isBlank()) {
            return null;
        }
        String body = raw.startsWith("@+") ? raw.substring(2)
                : raw.startsWith("@") ? raw.substring(1) : raw;
        if (body.startsWith("android:")) {
            return null;
        }
        int bar = body.lastIndexOf('/');
        String name = bar < 0 ? body : body.substring(bar + 1);
        return !name.isEmpty()
                && name.chars().allMatch(c -> Character.isLetterOrDigit(c) || c == '_')
                ? name : null;
    }

    /** Le nom de fichier sans extension. */
    private static String nameWithoutExtension(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".xml") ? name.substring(0, name.length() - 4) : name;
    }
}

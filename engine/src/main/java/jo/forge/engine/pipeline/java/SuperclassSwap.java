package jo.forge.engine.pipeline.java;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Chirurgie MINIMALE du fichier {@code .class} pour la transformation
 * post-compilation de Hilt (décision D-29, la réécriture des classes
 * {@code @AndroidEntryPoint} — jamais en place) : lecture de la superclasse et
 * des annotations VISIBLES de niveau classe, réécriture de la superclasse ET
 * des appels de constructeur super.
 *
 * <p><b>Pourquoi pas ASM</b> : la transformation s'exécute aussi sur l'appareil
 * (ART, le moteur y est le même code) ; un éditeur maison qui ne touche qu'à la
 * structure STABLE du format (JVMS §4, gelée) est auditable ligne à ligne, sans
 * dépendance. Trois écritures seulement :</p>
 * <ol>
 *   <li>l'attribut {@code super_class} (u2 après le pool) pointe l'entrée
 *       {@code CONSTANT_Class} de la base Hilt_ ;</li>
 *   <li>deux entrées APPENDUES au pool — {@code CONSTANT_Utf8} du nom puis
 *       {@code CONSTANT_Class} qui le référence — insérées à la FIN du pool :
 *       aucun octet d'avant ne se décale, tout ce qui suit se décale d'autant ;</li>
 *   <li>dans les codes des CONSTRUCTEURS, l'opérande u2 de chaque
 *       {@code invokespecial AncienneBase.<init>} devient l'index d'un
 *       MethodRef NOUVEAU vers {@code Hilt_Nom.<init>} (même
 *       nom/type) — le MethodRef original reste pour les {@code new
 *       AncienneBase()} éventuels, jamais touchés.</li>
 * </ol>
 *
 * <p><b>Pourquoi les appels super DOIVENT suivre</b> : la règle
 * {@code invokespecial} (JVMS §6.5) exige que l'appel d'un
 * {@code <init>} vise la classe COURANTE ou sa superclasse DIRECTE — permuter
 * le seul attribut {@code super_class} produit un fichier que le vérificateur
 * REFUSE ({@code VerifyError: Bad <init> method call}), constat mesuré au
 * premier test de la réécriture. Le plugin Gradle de Hilt fait de même par
 * ASM (interception des appels de méthode) ; ici la même précision sans
 * bibliothèque : les instructions sont PARCOURUES (table des longueurs
 * complète, commutateurs et {@code wide} compris), jamais cherchées en octets
 * bruts.</p>
 *
 * <p><b>Pourquoi une copie, jamais l'original</b> (spécification D-28 reprise
 * par D-29) : la sortie de compilation est l'oracle d'empreinte des tâches de
 * compilation — la réécrire en place la ferait mentir ; le moteur de référence
 * transforme lui aussi une sortie intermédiaire. La tâche appelante copie le
 * répertoire de classes vers le sien et ne réécrit que dans la copie.</p>
 *
 * <p><b>L'annotation cherchée</b> : les points d'entrée Hilt
 * ({@code @AndroidEntryPoint}, {@code @HiltAndroidApp}) sont de rétention
 * RUNTIME et de niveau CLASSE — l'attribut {@code RuntimeVisibleAnnotations}
 * du fichier, le même que lit le moteur de référence pour sa propre
 * transformation. La lecture est exacte (structure parcourue : une chaîne de
 * descripteur dans le pool sans annotation posée n'est PAS un point
 * d'entrée).</p>
 */
public final class SuperclassSwap {

    /** Le descripteur de {@code @AndroidEntryPoint} (tous les points d'entrée). */
    public static final String ENTRY_POINT = "Ldagger/hilt/android/AndroidEntryPoint;";

    /** Le descripteur de {@code @HiltAndroidApp} (l'application). */
    public static final String APP_HILT = "Ldagger/hilt/android/HiltAndroidApp;";

    /** Tous les descripteurs de points d'entrée Hilt (niveau classe, runtime). */
    public static final java.util.Set<String> ENTRIES_HILT =
            java.util.Set.of(ENTRY_POINT, APP_HILT);

    /** Étiquette {@code CONSTANT_Utf8} du pool de constantes (JVMS §4.4.7). */
    private static final int TAG_UTF8 = 1;

    /** Étiquette {@code CONSTANT_Class} du pool de constantes (JVMS §4.4.1). */
    private static final int TAG_CLASS = 7;

    /** Étiquette {@code CONSTANT_Methodref} du pool (JVMS §4.4.2). */
    private static final int TAG_METHODREF = 10;

    /** L'attribut des annotations de rétention RUNTIME (JVMS §4.7.16). */
    private static final String ATTRIBUT_ANNOTATIONS_VISIBLES =
            "RuntimeVisibleAnnotations";

    /** L'attribut du code d'une méthode (JVMS §4.7.3). */
    private static final String ATTRIBUT_CODE = "Code";

    /** Opcode {@code invokespecial} (JVMS §6.5). */
    private static final int OP_INVOKESPECIAL = 0xb7;

    /** Opcode {@code tableswitch} (variable, alignement). */
    private static final int OP_TABLESWITCH = 0xaa;

    /** Opcode {@code lookupswitch} (variable, alignement). */
    private static final int OP_LOOKUPSWITCH = 0xab;

    /** Opcode {@code wide} (variable selon l'opcode élargi). */
    private static final int OP_WIDE = 0xc4;

    /** Opcode {@code iinc}, le seul élargi à SIX octets par {@code wide}. */
    private static final int OP_IINC = 0x84;

    /**
     * La longueur TOTALE de chaque instruction à opcode fixe (JVMS §6.5) ;
     * {@code -1} pour les quatre variables (commutateurs, wide) ; les indices
     * au-delà de {@code jsr_w} n'existent pas (pas de opcode 0xca+).
     */
    private static final int[] LONGUEURS = longueurs();

    /** Ce que la lecture d'un fichier de classe rend : identité, superclasse, entrée Hilt. */
    public record ClassInfo(String thisClass, String superclass, boolean entryHilt) {
    }

    private SuperclassSwap() {
    }

    /**
     * Lit l'identité, la superclasse et la présence d'un point d'entrée Hilt
     * d'un fichier de classe.
     *
     * @param file le fichier {@code .class}.
     * @return les informations lues.
     * @throws IOException si le fichier est illisible ou que la structure est
     *                     invalide (le message cite la cause exacte).
     */
    public static ClassInfo read(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length < 12) {
            throw new IOException("fichier de classe tronqué : " + file);
        }
        Pool pool = new Pool(bytes);
        // Après le pool : access_flags (u2), this_class (u2), super_class (u2)
        // — des positions qui DÉPENDENT de la taille du pool, jamais absolues.
        String thisClass = pool.className(pool.poolIndexOfThisClass(bytes));
        String superclass = pool.className(pool.poolIndexOfSuperclass(bytes));
        boolean entryHilt = entryHilt(bytes, pool);
        return new ClassInfo(thisClass, superclass, entryHilt);
    }

    /**
     * Réécrit la superclasse (et les appels de constructeur super) d'un
     * fichier de classe vers une copie — l'original n'est JAMAIS touché.
     *
     * <p>La transformation porte TROIS écritures (le rôle du plugin Gradle
     * de Hilt, par ASM chez la référence — mesuré sur hilt-compiler 2.56.2 :
     * sans la valeur d'annotation, le processeur ÉCHOUE de « Expected
     * @AndroidEntryPoint to have a value ») :</p>
     * <ol>
     *   <li>l'attribut {@code super_class} pointe l'entrée
     *       {@code CONSTANT_Class} de la base Hilt_ ;</li>
     *   <li>l'annotation {@code @AndroidEntryPoint} reçoit son élément
     *       {@code value} — la classe de la base Hilt_ : la paire posée dans
     *       {@code RuntimeVisibleAnnotations} (posée par INSERTION de quatre
     *       octets quand l'élément est absent — la valeur par défaut n'est
     *       JAMAIS dans le bytecode) ;</li>
     *   <li>dans les codes des constructeurs, l'opérande u2 de chaque
     *       {@code invokespecial AncienneBase.<init>} devient l'index d'un
     *       MethodRef NOUVEAU vers {@code Hilt_Nom.<init>}.</li>
     * </ol>
     *
     * <p>Si la classe porte déjà la superclasse cible ET la valeur
     * d'annotation (transformation rejouée), la copie est posée à l'identique
     * : l'opération est IDEMPOTENTE, la rejouer ne double aucune entrée de
     * pool.</p>
     *
     * @param source        le fichier {@code .class} original (jamais modifié).
     * @param target        le fichier copie (réécrit ; son répertoire doit exister).
     * @param newSuperclass la superclasse cible en forme interne
     *                      ({@code paquet/Hilt_Nom}, JVMS §4.2.1).
     * @return vrai si le fichier a été réécrit, faux s'il portait déjà la
     *         transformation cible (copie simple).
     * @throws IOException si la structure est invalide ou l'écriture échoue.
     */
    public static boolean rewrite(Path source, Path target, String newSuperclass)
            throws IOException {
        byte[] bytes = Files.readAllBytes(source);
        if (bytes.length < 12) {
            throw new IOException("fichier de classe tronqué : " + source);
        }
        Pool pool = new Pool(bytes);
        String oldSuperclass = pool.className(pool.poolIndexOfSuperclass(bytes));
        // L'annotation @AndroidEntryPoint et son élément value (position sur
        // les octets ORIGINAUX, 0 si l'élément est absent — l'index pointe un
        // CONSTANT_Utf8 portant le DESCRIPTEUR de la classe, la convention des
        // compilateurs réels).
        AnnotationEntryPoint annotation = annotationEntryPoint(bytes, pool);
        String valuePresent = annotation != null && annotation.indexValueDescriptor() > 0
                ? pool.utf8(annotation.indexValueDescriptor()) : null;
        boolean swapNeeded = !newSuperclass.equals(oldSuperclass);
        boolean valueNeeded = annotation != null
                && !valuePresente(valuePresent, newSuperclass);
        if (!swapNeeded && !valueNeeded) {
            Files.copy(source, target,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return false;
        }

        // La cible au pool : entrée existante (référencée ailleurs) ou
        // APPENDUE. Les append ne décalent RIEN d'avant le pool : les
        // positions calculées sur les octets originaux restent exactes, il
        // suffira d'ajouter la taille appendue aux positions D'APRÈS.
        int indexClass = pool.indexOfClass(newSuperclass);
        if (indexClass == 0) {
            indexClass = pool.appendClass(pool.appendUtf8(newSuperclass));
        }
        // Les MethodRefs de l'ANCIENNE base <init> — chaque appel super
        // distinct a le sien (par descripteur) ; un MethodRef NEUF vers la
        // base Hilt_ est apposé pour chacun, le même nom/type. Les
        // {@code new AncienneBase()} éventuels gardent l'ancien : leur
        // récepteur n'est pas {@code this}.
        Map<Integer, Integer> refsReplacees = new HashMap<>();
        if (swapNeeded) {
            for (int index = 1; index < pool.countEntries(); index++) {
                Integer old = pool.methodRefInitOf(index, oldSuperclass);
                if (old == null) {
                    continue;
                }
                int neuf = pool.indexOfMethodRef(newSuperclass, old);
                if (neuf == 0) {
                    neuf = pool.appendMethodRef(indexClass, old);
                }
                refsReplacees.put(index, neuf);
            }
        }
        List<Mutation> mutations = new ArrayList<>();
        List<Mutation> insertions = new ArrayList<>();
        if (swapNeeded) {
            mutations.add(new Mutation(pool.end + 4, u2(indexClass)));
        }
        // Les appels super dans les constructeurs : l'opérande du
        // invokespecial (u2 APRÈS l'opcode) prend l'index du MethodRef neuf
        // (mutation à longueur constante, positions sur les octets
        // ORIGINAUX).
        for (int[] patch : invokesSpecialSuper(bytes, pool, refsReplacees)) {
            mutations.add(new Mutation(patch[0], u2(patch[1])));
        }

        // Les MUTATIONS (octets remplacés À LONGUEUR CONSTANTE) et la
        // ou les INSERTIONS (octets AJOUTÉS au milieu) : toutes en positions
        // ORIGINALES, appliquées après l'assemblage du pool.
        if (valueNeeded) {
            // L'élément value : remplacé s'il est déjà posé (l'utilisateur
            // l'écrit rarement — la valeur par défaut n'est JAMAIS dans le
            // bytecode), sinon INSÉRÉ en fin de paires de l'annotation —
            // CINQ octets : u2 nom ("value"), u1 étiquette 'c', u2 index du
            // DESCRIPTEUR DE CLASSE (JVMS : « class_info_index » — mais les
            // compilateurs réels — javac mesuré, ASM, kotlinc — y posent un
            // CONSTANT_Utf8 portant le DESCRIPTEUR interne
            // « Lpaquet/Hilt_Nom; », pas une entrée CONSTANT_Class : le
            // lecteur ASM du frontal Kotlin, lui, lit UN UTF8 — mesuré sur
            // le crash du sondage v0.4.5) — les compteurs qui l'entourent
            // grandissent d'autant.
            String descripteur = "L" + newSuperclass + ";";
            int indexDescripteur = pool.indexOfUtf8(descripteur);
            if (indexDescripteur == 0) {
                indexDescripteur = pool.appendUtf8(descripteur);
            }
            int indexNameValue = pool.indexOfUtf8("value");
            if (indexNameValue == 0) {
                indexNameValue = pool.appendUtf8("value");
            }
            if (annotation.indexValueDescriptor() > 0) {
                mutations.add(new Mutation(
                        annotation.positionClassValue(), u2(indexDescripteur)));
            } else {
                mutations.add(new Mutation(
                        annotation.positionNumPairs(),
                        u2(annotation.pairs() + 1)));
                mutations.add(new Mutation(
                        annotation.positionAttribute() + 2,
                        u4(annotation.lengthAttribute() + 5)));
                insertions.add(new Mutation(annotation.positionEndPairs(),
                        new byte[]{(byte) (indexNameValue >>> 8),
                                (byte) indexNameValue, 'c',
                                (byte) (indexDescripteur >>> 8),
                                (byte) indexDescripteur}));
            }
        }

        byte[] rewritten = assembler(bytes, pool, insertions, mutations);
        Files.write(target, rewritten);
        // La vérification de l'invariant : relire sa propre écriture — une
        // écriture de pool invalide meurt ICI, jamais au dexage trois tâches
        // plus tard.
        Pool relue = new Pool(rewritten);
        String superclassRead = relue.className(
                relue.poolIndexOfSuperclass(rewritten));
        if (swapNeeded && !newSuperclass.equals(superclassRead)) {
            throw new IOException("réécriture de superclasse incohérente : "
                    + superclassRead + " != " + newSuperclass);
        }
        if (valueNeeded) {
            AnnotationEntryPoint relue2 = annotationEntryPoint(rewritten, relue);
            String valueRead = relue2 != null && relue2.indexValueDescriptor() > 0
                    ? relue.utf8(relue2.indexValueDescriptor()) : null;
            if (!valuePresente(valueRead, newSuperclass)) {
                throw new IOException("valeur d'annotation @AndroidEntryPoint"
                        + " incohérente : " + valueRead + " != L" + newSuperclass + ";");
            }
        }
        return true;
    }

    /**
     * La valeur d'annotation posée désigne-t-elle la superclasse cible ? (Le
     * descripteur « Lpaquet/Nom; » de la cible, éventuellement déjà posé sous
     * la forme interne « paquet/Nom » lue par javap.)
     */
    private static boolean valuePresente(String descriptor, String newSuperclass) {
        return ("L" + newSuperclass + ";").equals(descriptor)
                || newSuperclass.equals(descriptor);
    }

    /**
     * Assemble le fichier réécrit : le pool (entrées appendues INSÉRÉES à sa
     * fin, compteur corrigé), puis les insertions au milieu (les positions
     * ORIGINALES, appliquées de gauche à droite, décalage cumulé), puis les
     * mutations (remplacements à longueur constante, positions décalées du
     * pool appendu et des insertions qui les précèdent).
     */
    private static byte[] assembler(byte[] bytes, Pool pool,
                                    List<Mutation> insertions,
                                    List<Mutation> mutations) throws IOException {
        insertions.sort(java.util.Comparator.comparingInt(Mutation::position));
        mutations.sort(java.util.Comparator.comparingInt(Mutation::position));
        ByteArrayOutputStream out = new ByteArrayOutputStream(
                bytes.length + pool.appendedSize() + 64);
        // L'en-tête et le pool appendu.
        out.write(bytes, 0, 8);
        int count = pool.countEntries() + pool.appendedEntries();
        out.write((count >>> 8) & 0xff);
        out.write(count & 0xff);
        out.write(bytes, 10, pool.end - 10);
        out.writeBytes(pool.appendedBytes());
        // Le reste du fichier, insertion par insertion : chaque octet du
        // ORIGINAL est posé, les octets insérés s'y glissent — les positions
        // d'insertion sont ORIGINALES (le pool n'existe qu'une fois passé).
        int written = pool.end;
        for (Mutation insertion : insertions) {
            out.write(bytes, written, insertion.position() - written);
            out.writeBytes(insertion.bytes());
            written = insertion.position();
        }
        out.write(bytes, written, bytes.length - written);
        byte[] assembled = out.toByteArray();
        // Les mutations : positions ORIGINALES, chacune décalée du pool appendu
        // et des SEULES insertions qui la précèdent.
        for (Mutation mutation : mutations) {
            int shift = pool.appendedSize();
            for (Mutation insertion : insertions) {
                if (insertion.position() < mutation.position()) {
                    shift += insertion.bytes().length;
                }
            }
            int position = mutation.position() + shift;
            if (position + mutation.bytes().length > assembled.length) {
                throw new IOException("mutation hors fichier : " + position);
            }
            for (int i = 0; i < mutation.bytes().length; i++) {
                assembled[position + i] = mutation.bytes()[i];
            }
        }
        return assembled;
    }

    /** Une écriture : une position ORIGINALE et des octets. */
    private record Mutation(int position, byte[] bytes) {
    }

    /** Un u2 en octets big-endian. */
    private static byte[] u2(int value) {
        return new byte[]{(byte) (value >>> 8), (byte) value};
    }

    /** Un u4 en octets big-endian. */
    private static byte[] u4(long value) {
        return new byte[]{(byte) (value >>> 24), (byte) (value >>> 16),
                (byte) (value >>> 8), (byte) value};
    }

    /**
     * L'annotation {@code @AndroidEntryPoint} de niveau CLASSE, avec les
     * positions (sur les octets ORIGINAUX) de ses compteurs et de son
     * élément {@code value} — l'état de la transformation du plugin Hilt.
     *
     * @param bytes les octets du fichier.
     * @param pool  le pool parsé.
     * @return l'annotation ({@code null} si absente) ; l'élément value est
     *         absent quand {@link AnnotationEntryPoint#indexClassValue()} est 0.
     */
    private static AnnotationEntryPoint annotationEntryPoint(byte[] bytes,
                                                             Pool pool)
            throws IOException {
        int position = positionAnnotationsClasse(bytes, pool);
        if (position < 0) {
            return null;
        }
        // L'en-tête de l'attribut (nom, longueur) précède num_annotations.
        int positionAttribute = position - 6;
        long lengthAttribute = unsignedInt(bytes, positionAttribute + 2);
        int count = unsignedShort(bytes, position);
        int inAttributes = position + 2;
        for (int a = 0; a < count; a++) {
            int typeIndex = unsignedShort(bytes, inAttributes);
            if (ENTRY_POINT.equals(pool.utf8(typeIndex))) {
                int positionPairs = inAttributes + 2;
                int pairs = unsignedShort(bytes, positionPairs);
                int end = positionPairs + 2;
                int positionValue = 0;
                int indexValueDescriptor = 0;
                for (int p = 0; p < pairs; p++) {
                    int nameIndex = unsignedShort(bytes, end);
                    String name = pool.utf8(nameIndex);
                    int debutValeur = end + 2;
                    if ("value".equals(name)
                            && bytes[debutValeur] == 'c') {
                        positionValue = debutValeur + 1;
                        indexValueDescriptor = unsignedShort(bytes, positionValue);
                    }
                    end = skipElementValue(bytes, debutValeur);
                }
                return new AnnotationEntryPoint(positionAttribute,
                        lengthAttribute, positionPairs, pairs, end,
                        positionValue, indexValueDescriptor);
            }
            inAttributes = skipAnnotation(bytes, inAttributes);
        }
        return null;
    }

    /** Une annotation de point d'entrée : ses positions et son élément value. */
    private record AnnotationEntryPoint(int positionAttribute,
                                        long lengthAttribute,
                                        int positionNumPairs,
                                        int pairs,
                                        int positionEndPairs,
                                        int positionClassValue,
                                        int indexValueDescriptor) {
    }

    /**
     * La position de {@code num_annotations} de l'attribut
     * {@code RuntimeVisibleAnnotations} de niveau CLASSE (la longueur de
     * l'attribut se lit à position - 4), ou -1.
     */
    private static int positionAnnotationsClasse(byte[] bytes, Pool pool)
            throws IOException {
        int position = debutMembres(bytes, pool);
        int interfacesCount = unsignedShort(bytes, position);
        position += 2 + 2 * interfacesCount;
        position = skipMembers(bytes, position);
        position = skipMembers(bytes, position);
        int attributesCount = unsignedShort(bytes, position);
        position += 2;
        for (int i = 0; i < attributesCount; i++) {
            int nameIndex = unsignedShort(bytes, position);
            long length = unsignedInt(bytes, position + 2);
            if (ATTRIBUT_ANNOTATIONS_VISIBLES.equals(pool.utf8(nameIndex))) {
                return position + 6;
            }
            position += 6 + (int) length;
        }
        return -1;
    }

    /**
     * La classe porte-t-elle un point d'entrée Hilt ({@code @AndroidEntryPoint}
     * ou {@code @HiltAndroidApp}) au niveau CLASSE ?
     */
    private static boolean entryHilt(byte[] bytes, Pool pool) throws IOException {
        for (String descriptor : descriptorsAnnotations(bytes, pool)) {
            if (ENTRIES_HILT.contains(descriptor)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Les descripteurs des annotations de niveau CLASSE : la structure est
     * parcourue (pool, en-tête, interfaces, champs, méthodes) jusqu'aux
     * attributs de classe, où l'attribut {@code RuntimeVisibleAnnotations}
     * est décodé.
     */
    private static List<String> descriptorsAnnotations(byte[] bytes, Pool pool)
            throws IOException {
        List<String> descriptors = new ArrayList<>();
        int position = debutMembres(bytes, pool);
        int interfacesCount = unsignedShort(bytes, position);
        position += 2 + 2 * interfacesCount;
        position = skipMembers(bytes, position);
        position = skipMembers(bytes, position);
        int attributesCount = unsignedShort(bytes, position);
        position += 2;
        for (int i = 0; i < attributesCount; i++) {
            int nameIndex = unsignedShort(bytes, position);
            long length = unsignedInt(bytes, position + 2);
            String name = pool.utf8(nameIndex);
            if (ATTRIBUT_ANNOTATIONS_VISIBLES.equals(name)) {
                int count = unsignedShort(bytes, position + 6);
                int inAttributes = position + 8;
                for (int a = 0; a < count; a++) {
                    int typeIndex = unsignedShort(bytes, inAttributes);
                    descriptors.add(pool.utf8(typeIndex));
                    inAttributes = skipAnnotation(bytes, inAttributes);
                }
            }
            position += 6 + (int) length;
        }
        return descriptors;
    }

    /**
     * Les positions (sur les octets ORIGINAUX) des opérandes
     * {@code invokespecial AncienneBase.<init>} dans les CONSTRUCTEURS, et
     * l'index de MethodRef qui doit les remplacer —
     * {@code [position, nouveauIndex]}.
     *
     * <p>Les instructions sont PARCOURUES par la table complète des longueurs
     * (les commutateurs alignés et {@code wide} compris) : chercher
     * {@code b7 xx xx} en octets bruts confondrait des immédiats avec des
     * opérandes de pool — un faux positif corromprait le code.</p>
     */
    private static List<int[]> invokesSpecialSuper(byte[] bytes, Pool pool,
                                                  Map<Integer, Integer> refs)
            throws IOException {
        List<int[]> patches = new ArrayList<>();
        int position = debutMembres(bytes, pool);
        int interfacesCount = unsignedShort(bytes, position);
        position += 2 + 2 * interfacesCount;
        position = skipMembers(bytes, position);   // les champs
        int methodsCount = unsignedShort(bytes, position);
        position += 2;
        for (int m = 0; m < methodsCount; m++) {
            // access_flags, name_index, descriptor_index : 3 u2.
            String name = pool.utf8(unsignedShort(bytes, position + 2));
            int attributesCount = unsignedShort(bytes, position + 6);
            position += 8;
            for (int a = 0; a < attributesCount; a++) {
                int nameIndex = unsignedShort(bytes, position);
                long length = unsignedInt(bytes, position + 2);
                String attributeName = pool.utf8(nameIndex);
                if (ATTRIBUT_CODE.equals(attributeName)
                        && "<init>".equals(name) && !refs.isEmpty()) {
                    // Code : max_stack (u2), max_locals (u2), code_length (u4),
                    // code (code_length), table d'exceptions, attributs.
                    int debutCode = position + 14;
                    patches.addAll(invokesSpecial(bytes, debutCode,
                            debutCode + (int) unsignedInt(bytes, position + 10),
                            refs));
                }
                position += 6 + (int) length;
            }
        }
        return patches;
    }

    /**
     * Le parcours d'un tableau de code : chaque instruction saute de sa
     * longueur ; un {@code invokespecial} (0xb7) dont l'opérande est un
     * MethodRef remplacé rend sa position d'opérande.
     */
    private static List<int[]> invokesSpecial(byte[] bytes, int debut, int fin,
                                              Map<Integer, Integer> refs) {
        List<int[]> patches = new ArrayList<>();
        int position = debut;
        while (position < fin) {
            int opcode = bytes[position] & 0xff;
            switch (opcode) {
                case OP_INVOKESPECIAL -> {
                    int operand = unsignedShort(bytes, position + 1);
                    Integer replacement = refs.get(operand);
                    if (replacement != null) {
                        patches.add(new int[]{position + 1, replacement});
                    }
                    position += 3;
                }
                case OP_TABLESWITCH -> {
                    int padding = (4 - ((position - debut + 1) % 4)) % 4;
                    int base = position + 1 + padding;
                    long low = unsignedInt(bytes, base + 4);
                    long high = unsignedInt(bytes, base + 8);
                    position = base + 12
                            + (int) (4 * (high - low + 1));
                }
                case OP_LOOKUPSWITCH -> {
                    int padding = (4 - ((position - debut + 1) % 4)) % 4;
                    int base = position + 1 + padding;
                    long pairs = unsignedInt(bytes, base + 4);
                    position = base + 8 + (int) (8 * pairs);
                }
                case OP_WIDE -> {
                    int elargi = bytes[position + 1] & 0xff;
                    position += elargi == OP_IINC ? 6 : 4;
                }
                default -> {
                    int length = LONGUEURS[opcode];
                    if (length <= 0) {
                        throw new IllegalStateException("opcode inconnu 0x"
                                + Integer.toHexString(opcode) + " à "
                                + position + " — code non parcourable");
                    }
                    position += length;
                }
            }
        }
        return patches;
    }

    /** La position de interfaces_count, après le pool et l'en-tête de classe. */
    private static int debutMembres(byte[] bytes, Pool pool) {
        return pool.end + 6;
    }

    /** Saute une liste de membres (champs ou méthodes), rend la position suivante. */
    private static int skipMembers(byte[] bytes, int position) {
        int count = unsignedShort(bytes, position);
        position += 2;
        for (int i = 0; i < count; i++) {
            // access_flags, name_index, descriptor_index : 3 longueurs.
            position += 6;
            position = skipAttributes(bytes, position);
        }
        return position;
    }

    /** Saute une liste d'attributs, rend la position suivante. */
    private static int skipAttributes(byte[] bytes, int position) {
        int count = unsignedShort(bytes, position);
        position += 2;
        for (int i = 0; i < count; i++) {
            long length = unsignedInt(bytes, position + 2);
            position += 6 + (int) length;
        }
        return position;
    }

    /** Saute une annotation entière (descripteur + paires élément/valeur). */
    private static int skipAnnotation(byte[] bytes, int position) {
        int pairs = unsignedShort(bytes, position + 2);
        position += 4;
        for (int i = 0; i < pairs; i++) {
            position += 2; // element_name_index
            position = skipElementValue(bytes, position);
        }
        return position;
    }

    /** Saute une valeur d'élément d'annotation (JVMS §4.7.16.1, récursif). */
    private static int skipElementValue(byte[] bytes, int position) {
        int tag = bytes[position] & 0xff;
        position += 1;
        return switch (tag) {
            case 'e' -> position + 4;  // enum : type_index + const_name_index
            case '@' -> skipAnnotation(bytes, position);
            case '[' -> {
                int count = unsignedShort(bytes, position);
                position += 2;
                for (int i = 0; i < count; i++) {
                    position = skipElementValue(bytes, position);
                }
                yield position;
            }
            case 'c' -> position + 2;  // class_info_index
            default -> position + 2;   // constante (B C D F I J S Z s) : index
        };
    }

    /** Réécrit l'index de superclasse (u2 big-endian, après le pool). */
    private static void rewriteIndexOfSuperclass(byte[] bytes, int position,
                                                 int index) {
        bytes[position] = (byte) (index >>> 8);
        bytes[position + 1] = (byte) index;
    }

    /** Lit un u2 à la position donnée (big-endian, non signé). */
    private static int unsignedShort(byte[] bytes, int position) {
        return ((bytes[position] & 0xff) << 8) | (bytes[position + 1] & 0xff);
    }

    /** Lit un u4 à la position donnée (big-endian, non signé, en long). */
    private static long unsignedInt(byte[] bytes, int position) {
        return ((long) (bytes[position] & 0xff) << 24)
                | ((bytes[position + 1] & 0xff) << 16)
                | ((bytes[position + 2] & 0xff) << 8)
                | (bytes[position + 3] & 0xff);
    }

    /**
     * La table des longueurs d'instruction (JVMS §6.5) : chaque case est la
     * longueur TOTALE de l'instruction (opcode compris), {@code -1} pour les
     * quatre variables (0xaa, 0xab, 0xc4, et l'inexistant 0xca).
     */
    private static int[] longueurs() {
        int[] lengths = new int[0xcb];
        java.util.Arrays.fill(lengths, 1);
        // Charges à index immédiat (u1).
        for (int opcode : new int[]{0x10, 0x12, 0x15, 0x16, 0x17, 0x18, 0x19,
                0x36, 0x37, 0x38, 0x39, 0x3a, 0xa9, 0xbc}) {
            lengths[opcode] = 2;
        }
        // Charges à index étendu (u2) et sauts courts.
        for (int opcode : new int[]{0x11, 0x13, 0x14, 0x84, 0x99, 0x9a, 0x9b,
                0x9c, 0x9d, 0x9e, 0x9f, 0xa0, 0xa1, 0xa2, 0xa3, 0xa4, 0xa5,
                0xa6, 0xa7, 0xa8, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8,
                0xbb, 0xbd, 0xc0, 0xc1, 0xc6, 0xc7}) {
            lengths[opcode] = 3;
        }
        // iinc étendu, multianewarray, goto_w, jsr_w : 0xc5 en 4 ;
        lengths[0xc5] = 4;
        lengths[0xc8] = 5;
        lengths[0xc9] = 5;
        // invokeinterface, invokedynamic : 5 (u2 index, u1 compteur, u1 zéro).
        lengths[0xb9] = 5;
        lengths[0xba] = 5;
        // Les variables.
        lengths[OP_TABLESWITCH] = -1;
        lengths[OP_LOOKUPSWITCH] = -1;
        lengths[OP_WIDE] = -1;
        lengths[0xca] = -1; // inexistant : le parcours doit le refuser
        return lengths;
    }

    /**
     * Le pool de constantes, LU pour l'identité (noms de classes, chaînes,
     * références de méthodes) puis ÉTENDU par append : les nouvelles entrées
     * sont sérialisées à part et le pool réassemblé — les entrées appendues
     * sont INSÉRÉES à la fin du pool, tout ce qui suit se décale d'autant.
     *
     * <p>La correspondance index → entrée est portée en PARALLÈLE du
     * parcours : les {@code CONSTANT_Long} et {@code CONSTANT_Double}
     * occupent DEUX index (JVMS §4.4.5) — un parcours qui les compte pour un
     * désaligne tout le pool, et tout ce qui suit.</p>
     */
    private static final class Pool {

        /** Le compteur maximal d'index du pool (JVMS : 65534 entrées réelles). */
        private static final int MAX_ENTRIES = 0xffff;

        private final byte[] original;
        private final String[] utf8ByIndex;
        private final String[] classByIndex;
        private final int[] classNameIndexOfClass;
        /** Classe référencée (tags 9/10/11), 0 sinon. */
        private final int[] refClass;
        /** Nom et type référencés (tags 9/10/11), 0 sinon. */
        private final int[] refNameAndType;
        /** Nom d'une paire NameAndType (tag 12), 0 sinon. */
        private final int[] natNameIndex;
        /** Type d'une paire NameAndType (tag 12), 0 sinon. */
        private final int[] natTypeIndex;
        private final ByteArrayOutputStream appended = new ByteArrayOutputStream();
        private int appendedUtf8 = 0;
        private int appendedClass = 0;
        private int appendedRef = 0;

        /** La position du PREMIER octet après le pool. */
        final int end;

        Pool(byte[] bytes) throws IOException {
            this.original = bytes;
            int count = unsignedShort(bytes, 8);
            utf8ByIndex = new String[count];
            classByIndex = new String[count];
            classNameIndexOfClass = new int[count];
            refClass = new int[count];
            refNameAndType = new int[count];
            natNameIndex = new int[count];
            natTypeIndex = new int[count];
            int position = 10;
            for (int index = 1; index < count; index++) {
                int tag = bytes[position] & 0xff;
                position += 1;
                switch (tag) {
                    case TAG_UTF8 -> {
                        int length = unsignedShort(bytes, position);
                        utf8ByIndex[index] = new String(bytes, position + 2,
                                length, java.nio.charset.StandardCharsets.UTF_8);
                        position += 2 + length;
                    }
                    case 3, 4 -> position += 4;             // Integer, Float
                    case 5, 6 -> {                          // Long, Double : 2 index
                        position += 8;
                        index++;
                    }
                    case TAG_CLASS -> {
                        classNameIndexOfClass[index] = unsignedShort(bytes, position);
                        position += 2;
                    }
                    case 8, 16, 19, 20 -> position += 2;     // String, MethodType, Module, Package
                    case 9, 10, 11 -> {                      // Field, Method, InterfaceMethod
                        refClass[index] = unsignedShort(bytes, position);
                        refNameAndType[index] = unsignedShort(bytes, position + 2);
                        position += 4;
                    }
                    case 12 -> {                              // NameAndType
                        natNameIndex[index] = unsignedShort(bytes, position);
                        natTypeIndex[index] = unsignedShort(bytes, position + 2);
                        position += 4;
                    }
                    case 15 -> position += 3;                // MethodHandle
                    case 17, 18 -> position += 4;            // Dynamic, InvokeDynamic
                    default -> throw new IOException("étiquette de pool inconnue : "
                            + tag + " (index " + index + ")");
                }
            }
            end = position;
            for (int index = 1; index < count; index++) {
                if (classByIndex[index] == null && classNameIndexOfClass[index] != 0) {
                    classByIndex[index] = utf8ByIndex[classNameIndexOfClass[index]];
                }
            }
        }

        /** Le nom interne d'une entrée CONSTANT_Class ({@code null} si inconnue). */
        String className(int index) {
            return index >= 0 && index < classByIndex.length
                    ? classByIndex[index] : null;
        }

        /** La chaîne d'une entrée CONSTANT_Utf8 ({@code null} si inconnue). */
        String utf8(int index) {
            return index >= 0 && index < utf8ByIndex.length
                    ? utf8ByIndex[index] : null;
        }

        /** L'index DE POOL de this_class (u2 lu après le pool). */
        int poolIndexOfThisClass(byte[] bytes) {
            return unsignedShort(bytes, end + 2);
        }

        /** L'index DE POOL de super_class (u2 lu après this_class). */
        int poolIndexOfSuperclass(byte[] bytes) {
            return unsignedShort(bytes, end + 4);
        }

        /** L'index d'une entrée CONSTANT_Utf8 de cette valeur ({@code 0} si absente). */
        int indexOfUtf8(String value) {
            for (int index = 1; index < utf8ByIndex.length; index++) {
                if (value.equals(utf8ByIndex[index])) {
                    return index;
                }
            }
            return 0;
        }

        /** L'index d'une entrée CONSTANT_Class du nom ({@code 0} si absente). */
        int indexOfClass(String internalName) {
            for (int index = 1; index < classByIndex.length; index++) {
                if (internalName.equals(classByIndex[index])) {
                    return index;
                }
            }
            return 0;
        }

        /**
         * L'entrée {@code NameAndType} d'un MethodRef
         * {@code nomInterne.<init>} ({@code null} si l'index n'est pas un tel
         * MethodRef) — la paire à RECONSTRUIRE vers la base Hilt_.
         */
        Integer methodRefInitOf(int index, String internalName) {
            if (refClass[index] == 0 || refClass[index] >= classByIndex.length
                    || !internalName.equals(classByIndex[refClass[index]])
                    || refNameAndType[index] == 0
                    || refNameAndType[index] >= natNameIndex.length
                    || natNameIndex[refNameAndType[index]] == 0
                    || !"<init>".equals(utf8ByIndex[
                            natNameIndex[refNameAndType[index]]])) {
                return null;
            }
            return refNameAndType[index];
        }

        /**
         * L'index d'un MethodRef existant {@code classe + nom/type}
         * ({@code 0} si absent) — la réécriture idempotente réutilise.
         */
        int indexOfMethodRef(String internalName, int indexNameAndType) {
            for (int index = 1; index < classByIndex.length; index++) {
                if (refClass[index] != 0 && refClass[index] < classByIndex.length
                        && internalName.equals(classByIndex[refClass[index]])
                        && refNameAndType[index] == indexNameAndType) {
                    return index;
                }
            }
            return 0;
        }

        /**
         * Ajoute une entrée {@code CONSTANT_Utf8} : rend son INDEX. Les
         * entrées appendues vivent dans un tampon séparé, l'index de
         * superclasse les désignera.
         */
        int appendUtf8(String value) throws IOException {
            if (countEntries() + appendedUtf8 + appendedClass + appendedRef
                    >= MAX_ENTRIES) {
                throw new IOException("pool de constantes saturé (65535 entrées) —"
                        + " la superclasse ne peut pas y être ajoutée");
            }
            int index = countEntries() + appendedUtf8 + appendedClass + appendedRef;
            byte[] encoded = value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            appended.write(TAG_UTF8);
            appended.write((encoded.length >>> 8) & 0xff);
            appended.write(encoded.length & 0xff);
            appended.write(encoded);
            appendedUtf8++;
            return index;
        }

        /** Ajoute une entrée {@code CONSTANT_Class} référençant un {@code Utf8}. */
        int appendClass(int indexUtf8) throws IOException {
            int index = countEntries() + appendedUtf8 + appendedClass + appendedRef;
            appended.write(TAG_CLASS);
            appended.write((indexUtf8 >>> 8) & 0xff);
            appended.write(indexUtf8 & 0xff);
            appendedClass++;
            return index;
        }

        /** Ajoute un MethodRef (classe, nom/type) — tag 10. */
        int appendMethodRef(int indexClass, int indexNameAndType) throws IOException {
            int index = countEntries() + appendedUtf8 + appendedClass + appendedRef;
            appended.write(TAG_METHODREF);
            appended.write((indexClass >>> 8) & 0xff);
            appended.write(indexClass & 0xff);
            appended.write((indexNameAndType >>> 8) & 0xff);
            appended.write(indexNameAndType & 0xff);
            appendedRef++;
            return index;
        }

        /**
         * Le fichier réassemblé : les entrées APPENDUES sont INSÉRÉES à la
         * fin du POOL (jamais en fin de fichier — elles DOIVENT précéder
         * access_flags), le reste du fichier suit, décalé d'autant.
         */
        byte[] bytes() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(
                    original.length + appended.size());
            out.write(original, 0, 8);
            int count = countEntries() + appendedEntries();
            out.write((count >>> 8) & 0xff);
            out.write(count & 0xff);
            out.write(original, 10, end - 10);
            out.writeBytes(appendedBytes());
            out.write(original, end, original.length - end);
            return out.toByteArray();
        }

        /** Les octets des entrées appendues (le décalage du fichier). */
        byte[] appendedBytes() {
            return appended.toByteArray();
        }

        /** Le nombre d'entrées appendues (Utf8 + Class + MethodRef). */
        int appendedEntries() {
            return appendedUtf8 + appendedClass + appendedRef;
        }

        /** Le compteur d'entrées du pool original. */
        int countEntries() {
            return classByIndex.length;
        }

        /** La taille en octets des entrées appendues (le décalage du fichier). */
        int appendedSize() {
            return appended.size();
        }
    }
}

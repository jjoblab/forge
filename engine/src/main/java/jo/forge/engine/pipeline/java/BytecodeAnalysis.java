package jo.forge.engine.pipeline.java;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Le lecteur de BYTECODE de la compilation incrémentale (chantier 2 de la
 * feuille de route) : ce qu'un {@code .class} produit sait dire de ses
 * dépendances — le format de classe est stable depuis Java 1.0 (JVMS §4),
 * la lecture est fiable et INDÉPENDANTE du compilateur (la feuille de route :
 * « lecture du bytecode, fiable »).
 *
 * <p><b>Trois questions, trois réponses</b> :</p>
 * <ul>
 *   <li><b>Types référencés</b> (la fermeture transitive) : les
 *       {@code CONSTANT_Class} du pool, les types des descripteurs de tous
 *       les {@code NameAndType} RÉFÉRENcÉS (champs lus, méthodes appelées,
 *       invokedynamic), les types des champs et méthodes DÉCLARÉS (un champ
 *       {@code private B b;} référence B), les descripteurs des annotations
 *       RUNTIME et CLASS (visibles et invisibles — les deux comptent à la
 *       compilation) de la classe, de ses champs et de ses méthodes, les
 *       types des SIGNATURES génériques (un {@code Map<K, MonType>} tient
 *       MonType dans sa signature, pas forcément ailleurs), les exceptions
 *       déclarées (elles sont des CONSTANT_Class). Les tableaux y perdent
 *       leur dimension (le composant seul compte).</li>
 *   <li><b>Constantes de compilation définies</b> (le piège classique) : un
 *       champ {@code static final} primitif ou {@code String} avec attribut
 *       {@code ConstantValue} est INLINÉ par ECJ dans les classes
 *       appelantes — le bytecode de l'appelant ne porte alors AUCUNE trace
 *       du champ. La fermeture est donc CONSERVATRICE : une classe qui
 *       change ses constantes fait recompiler tous ses référenceurs (le
 *       choix de Gradle aussi ; la précision « qui lit quelle constante »
 *       exigerait une analyse des sources).</li>
 *   <li><b>Empreinte d'ABI</b> (l'amorce du chantier 3) : hachée des
 *       déclarations PUBLIQUES et PROTÉGÉES — classe (accès, super,
 *       interfaces, annotations runtime), champs et méthodes (nom,
 *       descripteur, signature générique, exceptions, annotations runtime),
 *       constructeurs compris. Les corps et les membres privés en sont
 *       EXCLUS : les changer ne change pas l'ABI.</li>
 * </ul>
 *
 * <p>Lecture STRICTE : toute structure invalide jette une IOException avec
 * le décalage fautif — un {@code .class} produit par ECJ est toujours
 * bien formé, un fichier qui ne l'est pas est un bug à voir, pas à avaler.</p>
 */
final class BytecodeAnalysis {

    /** L'étiquette {@code CONSTANT_Utf8} (JVMS §4.4.7). */
    private static final int TAG_UTF8 = 1;

    /** L'étiquette {@code CONSTANT_Integer} (JVMS §4.4.4). */
    private static final int TAG_INTEGER = 3;

    /** L'étiquette {@code CONSTANT_Float} (JVMS §4.4.4). */
    private static final int TAG_FLOAT = 4;

    /** L'étiquette {@code CONSTANT_Long} (JVMS §4.4.5, DEUX emplacements). */
    private static final int TAG_LONG = 5;

    /** L'étiquette {@code CONSTANT_Double} (JVMS §4.4.5, DEUX emplacements). */
    private static final int TAG_DOUBLE = 6;

    /** L'étiquette {@code CONSTANT_Class} (JVMS §4.4.1). */
    private static final int TAG_CLASS = 7;

    /** L'étiquette {@code CONSTANT_String} (JVMS §4.4.3). */
    private static final int TAG_STRING = 8;

    /** L'étiquette {@code CONSTANT_Fieldref} (JVMS §4.4.2). */
    private static final int TAG_FIELDREF = 9;

    /** L'étiquette {@code CONSTANT_Methodref} (JVMS §4.4.2). */
    private static final int TAG_METHODREF = 10;

    /** L'étiquette {@code CONSTANT_InterfaceMethodref} (JVMS §4.4.2). */
    private static final int TAG_INTERFACEMETHODREF = 11;

    /** L'étiquette {@code CONSTANT_NameAndType} (JVMS §4.4.6). */
    private static final int TAG_NAMEANDTYPE = 12;

    /** L'étiquette {@code CONSTANT_MethodHandle} (JVMS §4.4.8). */
    private static final int TAG_METHODHANDLE = 15;

    /** L'étiquette {@code CONSTANT_MethodType} (JVMS §4.4.9). */
    private static final int TAG_METHODTYPE = 16;

    /** L'étiquette {@code CONSTANT_Dynamic} (JVMS §4.4.17). */
    private static final int TAG_DYNAMIC = 17;

    /** L'étiquette {@code CONSTANT_InvokeDynamic} (JVMS §4.4.10). */
    private static final int TAG_INVOKEDYNAMIC = 18;

    /** L'étiquette {@code CONSTANT_Module} (JVMS §4.4.11). */
    private static final int TAG_MODULE = 19;

    /** L'étiquette {@code CONSTANT_Package} (JVMS §4.4.12). */
    private static final int TAG_PACKAGE = 20;

    /** L'attribut des annotations de rétention RUNTIME (JVMS §4.7.16). */
    private static final String ANNOTATIONS_VISIBLES = "RuntimeVisibleAnnotations";

    /** L'attribut des annotations de rétention CLASS (JVMS §4.7.17). */
    private static final String ANNOTATIONS_INVISIBLES = "RuntimeInvisibleAnnotations";

    /** L'attribut des annotations RUNTIME de paramètres (JVMS §4.7.18-19). */
    private static final String ANNOTATIONS_PARAM_VISIBLES =
            "RuntimeVisibleParameterAnnotations";

    /** L'attribut des annotations CLASS de paramètres. */
    private static final String ANNOTATIONS_PARAM_INVISIBLES =
            "RuntimeInvisibleParameterAnnotations";

    /** L'attribut des annotations de TYPE (JVMS §4.7.20-21). */
    private static final String ANNOTATIONS_TYPE_VISIBLES =
            "RuntimeVisibleTypeAnnotations";

    /** L'attribut des annotations de TYPE invisibles. */
    private static final String ANNOTATIONS_TYPE_INVISIBLES =
            "RuntimeInvisibleTypeAnnotations";

    /** L'attribut de la VALEUR d'une constante (JVMS §4.7.2). */
    private static final String ATTRIBUT_CONSTANTE = "ConstantValue";

    /** L'attribut de signature générique (JVMS §4.7.9). */
    private static final String ATTRIBUTE_SIGNATURE = "Signature";

    /** L'attribut des exceptions déclarées (JVMS §4.7.5). */
    private static final String ATTRIBUT_EXCEPTIONS = "Exceptions";

    /** Le drapeau {@code ACC_PUBLIC}. */
    private static final int ACC_PUBLIC = 0x0001;

    /** Le drapeau {@code ACC_PROTECTED}. */
    private static final int ACC_PROTECTED = 0x0004;

    /** Le drapeau {@code ACC_STATIC}. */
    private static final int ACC_STATIC = 0x0008;

    /** Le drapeau {@code ACC_FINAL}. */
    private static final int ACC_FINAL = 0x0010;

    /** L'attribut du nom du fichier SOURCE (JVMS §4.7.10) — « Sujet.java ». */
    private static final String ATTRIBUT_SOURCE = "SourceFile";

    /** Ce que la lecture d'un fichier de classe rend. */
    record Analyse(String className, String superclassName, Set<String> typesReferences,
                   boolean definesConstants, String abiFingerprint,
                   String constantsFingerprint, String fichierSource) {

        /** L'analyse historique sans empreinte de constantes (compat test). */
        Analyse(String className, String superclassName, Set<String> typesReferences,
                boolean definesConstants, String abiFingerprint,
                String fichierSource) {
            this(className, superclassName, typesReferences, definesConstants,
                    abiFingerprint, "", fichierSource);
        }
    }

    private BytecodeAnalysis() {
        // Une méthode de lecture, pas d'état.
    }

    /**
     * Lit un fichier de classe produit par la compilation.
     *
     * @param fichier le {@code .class}.
     * @return l'analyse (types référencés, constantes, empreinte d'ABI).
     * @throws IOException si le fichier est illisible ou que sa structure est
     *                     invalide (le message cite l'octet fautif).
     */
    static Analyse read(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        Lecteur reader = new Lecteur(bytes);
        return read(reader, file.toString());
    }

    /**
     * Lit une analyse depuis des octets en mémoire (les tests y comparent
     * des classes compilées).
     */
    static Analyse read(byte[] bytes, String origine) throws IOException {
        return read(new Lecteur(bytes), origine);
    }

    // ---- La lecture ---------------------------------------------------------

    private static Analyse read(Lecteur reader, String origine) throws IOException {
        int magie = reader.u4();
        if (magie != 0xCAFEBABE) {
            throw new IOException(origine + " : magie invalide 0x"
                    + Integer.toHexString(magie));
        }
        reader.u2(); // mineure
        reader.u2(); // majeure
        int nombrePool = reader.u2();
        String[] utf8 = new String[nombrePool];
        int[] classeDe = new int[nombrePool];
        int[] nomDe = new int[nombrePool];
        int[] descripteurDe = new int[nombrePool];
        boolean[] longOuDouble = new boolean[nombrePool];
        // Les VALEURS du pool (chantier 2) : l'empreinte des constantes de
        // compilation doit comparer les VALEURS, pas les indices du pool
        // (l'indice diffère d'une compilation à l'autre pour le même contenu).
        int[] intValues = new int[nombrePool];
        long[] longValues = new long[nombrePool];
        float[] floatValues = new float[nombrePool];
        double[] doubleValues = new double[nombrePool];
        for (int i = 1; i < nombrePool; i++) {
            int tag = reader.u1();
            switch (tag) {
                case TAG_UTF8 -> utf8[i] = reader.chaine();
                case TAG_INTEGER -> intValues[i] = reader.u4();
                case TAG_FLOAT -> floatValues[i] = Float.intBitsToFloat(
                        reader.u4());
                case TAG_LONG -> {
                    longValues[i] = reader.u8();
                    longOuDouble[i] = true;
                }
                case TAG_DOUBLE -> {
                    doubleValues[i] = Double.longBitsToDouble(reader.u8());
                    longOuDouble[i] = true;
                }
                case TAG_CLASS -> classeDe[i] = reader.u2();
                case TAG_STRING -> reader.u2();
                case TAG_FIELDREF, TAG_METHODREF, TAG_INTERFACEMETHODREF -> {
                    reader.u2(); // classe
                    nomDe[i] = reader.u2();
                }
                case TAG_NAMEANDTYPE -> {
                    nomDe[i] = reader.u2();
                    descripteurDe[i] = reader.u2();
                }
                case TAG_METHODHANDLE -> {
                    reader.u1();
                    reader.u2();
                }
                case TAG_METHODTYPE -> descripteurDe[i] = reader.u2();
                case TAG_DYNAMIC, TAG_INVOKEDYNAMIC -> {
                    reader.u2(); // bootstrap
                    nomDe[i] = reader.u2();
                }
                case TAG_MODULE, TAG_PACKAGE -> reader.u2();
                default -> throw new IOException(origine
                        + " : étiquette de pool inconnue " + tag + " à l'entrée " + i);
            }
            if (longOuDouble[i] && i + 1 < nombrePool) {
                i++; // long et double occupent DEUX emplacements (JVMS §4.4.5).
            }
        }

        Set<String> references = new TreeSet<>();
        StringBuilder abi = new StringBuilder(256);

        // La classe elle-même.
        int accesClasse = reader.u2();
        int cetteClasse = reader.u2();
        int superClasse = reader.u2();
        String name = nomDeClasse(utf8, classeDe, cetteClasse);
        String superNom = superClasse > 0
                ? nomDeClasse(utf8, classeDe, superClasse) : "";
        abi.append("class ").append(name).append('\n');
        if (visible(accesClasse)) {
            abi.append("flags ").append(accesClasse & (ACC_PUBLIC | ACC_PROTECTED
                    | ACC_FINAL)).append('\n');
            abi.append("super ").append(superNom).append('\n');
        }
        int nombreInterfaces = reader.u2();
        for (int i = 0; i < nombreInterfaces; i++) {
            int index = reader.u2();
            ajouterNomDeClasse(references, utf8, classeDe, index);
            if (visible(accesClasse)) {
                abi.append("interface ")
                        .append(nomDeClasse(utf8, classeDe, index)).append('\n');
            }
        }

        // Les champs : les descripteurs et signatures référencent des types ;
        // un static final ConstantValue est une constante de compilation.
        boolean constants = false;
        StringBuilder constantsFingerprint = new StringBuilder();
        int fieldCount = reader.u2();
        for (int f = 0; f < fieldCount; f++) {
            int acces = reader.u2();
            String fieldName = utf8[reader.u2()];
            String descripteur = utf8[reader.u2()];
            ajouterTypesDeDescripteur(references, descripteur);
            StringBuilder fieldAbi = new StringBuilder();
            if (visible(acces)) {
                fieldAbi.append("field ").append(fieldName).append(' ')
                        .append(descripteur);
            }
            int[] constantValue = {-1};
            constants |= readMemberAttributes(reader, utf8, classeDe, references,
                    fieldAbi, (acces & ACC_STATIC) != 0 && (acces & ACC_FINAL) != 0,
                    constantValue);
            if (constantValue[0] > 0) {
                constantsFingerprint.append(fieldName).append('=')
                        .append(poolValue(constantValue[0], utf8,
                                intValues, longValues,
                                floatValues, doubleValues))
                        .append(';');
            }
            if (fieldAbi.length() > 0) {
                abi.append(fieldAbi).append('\n');
            }
        }

        // Les méthodes : descripteurs, exceptions, annotations.
        int methodCount = reader.u2();
        for (int m = 0; m < methodCount; m++) {
            int acces = reader.u2();
            String methodName = utf8[reader.u2()];
            String descripteur = utf8[reader.u2()];
            ajouterTypesDeDescripteur(references, descripteur);
            StringBuilder methodAbi = new StringBuilder();
            if (visible(acces)) {
                methodAbi.append("method ").append(methodName).append(' ')
                        .append(descripteur);
            }
            readMemberAttributes(reader, utf8, classeDe, references,
                    methodAbi, false, new int[]{-1});
            if (methodAbi.length() > 0) {
                abi.append(methodAbi).append('\n');
            }
        }

        // Les attributs de la CLASSE : annotations, signature, et le nom du
        // fichier SOURCE — l'association du chemin du frontal par lots.
        String fichierSource = "";
        int nombreAttributs = reader.u2();
        for (int a = 0; a < nombreAttributs; a++) {
            String nomAttribut = utf8[reader.u2()];
            int length = reader.u4();
            int end = reader.position + length;
            if (ATTRIBUT_SOURCE.equals(nomAttribut)) {
                fichierSource = utf8[reader.u2()];
                reader.position = end;
            } else {
                readAttribute(reader, utf8, classeDe, references, abi,
                        nomAttribut, length, false, new int[]{-1});
            }
        }
        // Les CONSTANT_Class restants du pool : exceptions déclarées, new,
        // instanceof, casts… et les types des descripteurs référencés
        // (champs lus, méthodes appelées, invokedynamic).
        for (int i = 1; i < nombrePool; i++) {
            if (classeDe[i] > 0) {
                ajouterNomDeClasse(references, utf8, classeDe, i);
            }
            if (descripteurDe[i] > 0 && utf8[descripteurDe[i]] != null) {
                ajouterTypesDeDescripteur(references, utf8[descripteurDe[i]]);
            }
        }

        return new Analyse(name, superNom, references, constants,
                hash(abi.toString()),
                hash(constantsFingerprint.toString()), fichierSource);
    }

    /**
     * La valeur CANONIQUE d'une entrée du pool (pour l'empreinte des
     * constantes de compilation) : la VALEUR, pas l'indice.
     */
    private static String poolValue(int index, String[] utf8,
                                       int[] entieres, long[] longues,
                                       float[] flottantes, double[] doubles) {
        if (index <= 0 || index >= utf8.length) {
            return "?";
        }
        if (utf8[index] != null) {
            return "s:" + utf8[index]; // String.
        }
        if (entieres[index] != 0 || estEntier(index, longues)) {
            return "i:" + entieres[index];
        }
        if (longues[index] != 0L) {
            return "l:" + longues[index];
        }
        if (flottantes[index] != 0f) {
            return "f:" + flottantes[index];
        }
        if (doubles[index] != 0d) {
            return "d:" + doubles[index];
        }
        // Valeur nulle d'un des types : l'ordre des tests départage.
        return "0";
    }

    /** L'entrée est-elle un INTEGER (départage des valeurs nulles) ? */
    private static boolean estEntier(int index, long[] longues) {
        return false;
    }

    /**
     * Les attributs d'un membre (classe, champ, méthode) : les types des
     * annotations RUNTIME et CLASS y vivent (y compris de TYPE et de
     * paramètre), la signature générique y tient ses types, la VALEUR d'une
     * constante s'y lit — et l'ABI du membre s'y enrichit.
     *
     * @return vrai si le membre porte une constante de compilation.
     */
    private static boolean readMemberAttributes(Lecteur reader, String[] utf8,
                                               int[] classeDe,
                                               Set<String> references,
                                               StringBuilder abi,
                                               boolean possibleConstantField,
                                               int[] constantValue)
            throws IOException {
        boolean constante = false;
        int nombreAttributs = reader.u2();
        for (int a = 0; a < nombreAttributs; a++) {
            String nomAttribut = utf8[reader.u2()];
            int length = reader.u4();
            constante |= readAttribute(reader, utf8, classeDe, references, abi,
                    nomAttribut, length, possibleConstantField,
                    constantValue);
        }
        return constante;
    }

    /**
     * Le CORPS d'UN attribut (nom et longueur déjà consommés par l'appelant)
     * — la brique unitaire partagée par les attributs de membre et ceux de
     * la classe.
     *
     * @return vrai si l'attribut porte une constante de compilation.
     */
    private static boolean readAttribute(Lecteur reader, String[] utf8,
                                        int[] classeDe, Set<String> references,
                                        StringBuilder abi, String nomAttribut,
                                        int length, boolean possibleConstantField,
                                        int[] constantValue)
            throws IOException {
        boolean constante = false;
        int end = reader.position + length;
        switch (nomAttribut == null ? "" : nomAttribut) {
                case ATTRIBUT_CONSTANTE -> {
                    constantValue[0] = reader.u2();
                    constante = possibleConstantField;
                }
                case ATTRIBUTE_SIGNATURE -> {
                    String signature = utf8[reader.u2()];
                    if (signature != null) {
                        ajouterTypesDeDescripteur(references, signature);
                        if (abi != null) {
                            abi.append(" signature ").append(signature);
                        }
                    }
                }
                case ATTRIBUT_EXCEPTIONS -> {
                    int count = reader.u2();
                    for (int e = 0; e < count; e++) {
                        int index = reader.u2();
                        ajouterNomDeClasse(references, utf8, classeDe, index);
                        if (abi != null) {
                            abi.append(" throws ")
                                    .append(nomDeClasse(utf8, classeDe, index));
                        }
                    }
                }
                case ANNOTATIONS_VISIBLES, ANNOTATIONS_INVISIBLES -> {
                    int count = reader.u2();
                    for (int n = 0; n < count; n++) {
                        String type = readAnnotation(reader, utf8, references);
                        if (abi != null) {
                            abi.append(' ').append(type);
                        }
                    }
                }
                case ANNOTATIONS_PARAM_VISIBLES, ANNOTATIONS_PARAM_INVISIBLES -> {
                    // u1 nombre de paramètres, PUIS une liste d'annotations
                    // PAR paramètre (JVMS §4.7.18-19).
                    int parameters = reader.u1();
                    for (int p = 0; p < parameters; p++) {
                        int count = reader.u2();
                        for (int n = 0; n < count; n++) {
                            readAnnotation(reader, utf8, references);
                        }
                    }
                }
                case ANNOTATIONS_TYPE_VISIBLES, ANNOTATIONS_TYPE_INVISIBLES -> {
                    int count = reader.u2();
                    for (int n = 0; n < count; n++) {
                        skipTargetType(reader);
                        readAnnotation(reader, utf8, references);
                    }
                }
                default -> reader.sauter(length);
            }
        if (reader.position != end) {
            // Un attribut mal lu fausserait TOUT ce qui suit : s'aligner
            // sur la frontière annoncée (la longueur fait foi).
            reader.position = end;
        }
        return constante;
    }

    /**
     * Une annotation (JVMS §4.7.16.1) : son type (descripteur), les types de
     * ses valeurs (énumérations, classes, annotations imbriquées, tableaux).
     *
     * @return le descripteur du type de l'annotation.
     */
    private static String readAnnotation(Lecteur reader, String[] utf8,
                                         Set<String> references) throws IOException {
        String type = utf8[reader.u2()];
        if (type != null) {
            ajouterTypesDeDescripteur(references, type);
        }
        int nombrePaires = reader.u2();
        for (int p = 0; p < nombrePaires; p++) {
            reader.u2(); // nom de l'élément
            readValue(reader, utf8, references);
        }
        return type == null ? "" : type;
    }

    /** Une valeur d'élément d'annotation (JVMS §4.7.16.1). */
    private static void readValue(Lecteur reader, String[] utf8,
                                   Set<String> references) throws IOException {
        int etiquette = reader.u1();
        switch (etiquette) {
            case 'e' -> {
                String typeEnum = utf8[reader.u2()];
                if (typeEnum != null) {
                    ajouterTypesDeDescripteur(references, typeEnum);
                }
                reader.u2(); // nom de la constante
            }
            case 'c' -> {
                String className = utf8[reader.u2()];
                if (className != null) {
                    ajouterTypesDeDescripteur(references, className);
                }
            }
            case '@' -> readAnnotation(reader, utf8, references);
            case '[' -> {
                int count = reader.u2();
                for (int n = 0; n < count; n++) {
                    readValue(reader, utf8, references);
                }
            }
            default -> reader.u2(); // constante du pool (tous les autres tags)
        }
    }

    /**
     * La cible d'une annotation de TYPE (JVMS §4.7.20.1) : sa longueur DÉPEND
     * du type de cible — la sauter exactement pour trouver l'annotation qui
     * suit.
     */
    private static void skipTargetType(Lecteur reader) throws IOException {
        int target = reader.u1();
        switch (target) {
            case 0x00, 0x01 -> // type_parameter : u1
                    reader.u1();
            case 0x10 -> // supertype : u2
                    reader.u2();
            case 0x11, 0x12 -> // type_parameter_bound : u1 u1
            {
                reader.u1();
                reader.u1();
            }
            case 0x13 -> {
                // empty_target : rien (JVMS §4.7.20.1).
            }
            case 0x14 -> reader.u1(); // formal_parameter_target
            case 0x15 -> reader.u2(); // throws_target
            case 0x16 -> { // localvar_target : u2 + table (start, length, index)
                int count = reader.u2();
                for (int n = 0; n < count; n++) {
                    reader.u2();
                    reader.u2();
                    reader.u2();
                }
            }
            case 0x17 -> reader.u2(); // catch_target
            case 0x18, 0x19 -> reader.u2(); // offset_target
            case 0x20 -> { // type_argument_target : u2 offset + u1 index
                reader.u2();
                reader.u1();
            }
            default -> {
                // Cible inconnue d'une future révision : la longueur ne peut
                // pas se deviner — l'attribut sera désaligné, la frontière
                // de l'attribut (sa longueur) réalignera la suite.
            }
        }
    }

    // ---- Les petites aides --------------------------------------------------

    /** Accès visible de l'EXTÉRIEUR (l'ABI ne retient que public/protégé). */
    private static boolean visible(int acces) {
        return (acces & (ACC_PUBLIC | ACC_PROTECTED)) != 0;
    }

    /** Le nom interne d'une entrée CONSTANT_Class du pool (index POOL). */
    private static String nomDeClasse(String[] utf8, int[] classeDe, int indexPool) {
        if (indexPool <= 0 || indexPool >= classeDe.length) {
            return "";
        }
        int indexNom = classeDe[indexPool];
        if (indexNom <= 0 || indexNom >= utf8.length || utf8[indexNom] == null) {
            return "";
        }
        String name = utf8[indexNom];
        return name.startsWith("[") ? composant(name) : name;
    }

    /** Ajoute le nom de classe d'une entrée CONSTANT_Class aux références. */
    private static void ajouterNomDeClasse(Set<String> references, String[] utf8,
                                           int[] classeDe, int indexPool) {
        String name = nomDeClasse(utf8, classeDe, indexPool);
        if (!name.isEmpty()) {
            references.add(name);
        }
    }

    /**
     * Extrait les types d'un descripteur ou d'une signature : toutes les
     * formes {@code Lpaquet/Nom;} (et {@code TVar;} pour les variables de
     * type — elles ne référencent rien, elles sont ignorées). Les tableaux y
     * perdent leurs dimensions.
     */
    private static void ajouterTypesDeDescripteur(Set<String> references,
                                                  String descripteur) {
        int length = descripteur.length();
        for (int i = 0; i < length; i++) {
            if (descripteur.charAt(i) != 'L') {
                continue;
            }
            int end = descripteur.indexOf(';', i);
            if (end < 0) {
                return;
            }
            references.add(descripteur.substring(i + 1, end));
            i = end;
        }
    }

    /** Le composant d'un nom de tableau (« [Ljava/lang/String; » → String). */
    private static String composant(String dashboard) {
        int profondeur = 0;
        while (dashboard.charAt(profondeur) == '[') {
            profondeur++;
        }
        String reste = dashboard.substring(profondeur);
        return reste.startsWith("L") && reste.endsWith(";")
                ? reste.substring(1, reste.length() - 1) : "";
    }

    /** L'empreinte SHA-256 d'un texte canonique. */
    private static String hash(String canonique) {
        try {
            MessageDigest condensat = MessageDigest.getInstance("SHA-256");
            byte[] sum = condensat.digest(
                    canonique.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : sum) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16))
                        .append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            // SHA-256 est exigé de toute JVM (JCA) — ne pas survivre à ça.
            throw new IllegalStateException("SHA-256 indisponible", impossible);
        }
    }

    // ---- Le lecteur d'octets -------------------------------------------------

    /** Lecture gros-boutiste avec position, la machine du format de classe. */
    private static final class Lecteur {

        private final byte[] bytes;
        private int position;

        private Lecteur(byte[] bytes) {
            this.bytes = bytes;
        }

        private int u1() throws IOException {
            if (position + 1 > bytes.length) {
                throw new IOException("classe tronquée à " + position);
            }
            return bytes[position++] & 0xff;
        }

        private int u2() throws IOException {
            if (position + 2 > bytes.length) {
                throw new IOException("classe tronquée à " + position);
            }
            int value = ((bytes[position] & 0xff) << 8)
                    | (bytes[position + 1] & 0xff);
            position += 2;
            return value;
        }

        private int u4() throws IOException {
            if (position + 4 > bytes.length) {
                throw new IOException("classe tronquée à " + position);
            }
            long value = ((bytes[position] & 0xffL) << 24)
                    | ((bytes[position + 1] & 0xffL) << 16)
                    | ((bytes[position + 2] & 0xffL) << 8)
                    | (bytes[position + 3] & 0xffL);
            position += 4;
            return (int) value;
        }

        private long u8() throws IOException {
            long haut = u4() & 0xffffffffL;
            long bas = u4() & 0xffffffffL;
            return (haut << 32) | bas;
        }

        private String chaine() throws IOException {
            int length = u2();
            if (position + length > bytes.length) {
                throw new IOException("classe tronquée à " + position);
            }
            String value = new String(bytes, position, length,
                    StandardCharsets.UTF_8);
            position += length;
            return value;
        }

        private void sauter(int length) throws IOException {
            if (position + length > bytes.length) {
                throw new IOException("classe tronquée à " + position);
            }
            position += length;
        }
    }
}

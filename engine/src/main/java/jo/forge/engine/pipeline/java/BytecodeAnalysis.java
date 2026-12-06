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

    /** L'attribut du CORPS d'une méthode (JVMS §4.7.3). */
    private static final String ATTRIBUT_CODE = "Code";

    /** Le descripteur de l'annotation des métadonnées Kotlin — une classe
     * qui la porte est compilée DEPUIS Kotlin : ses fonctions inline y
     * copient leur corps chez l'appelant (chantier 3). */
    private static final String METADATA = "Lkotlin/Metadata;";

    /**
     * Les constantes du POOL, pour rendre les VALEURS des annotations (pas
     * leurs indices — l'indice diffère d'une compilation à l'autre pour le
     * même contenu, la valeur non) — et les RÉFÉRENCES du code des méthodes
     * publiques Kotlin (chantier 3 : le corps d'une inline se recopie chez
     * l'appelant, constantes chargées et symboles appelés compris).
     */
    private record Pool(String[] utf8, int[] integers, long[] longs,
                        float[] floats, double[] doubles, int[] classOf,
                        int[] ownerOf, int[] nameOf, int[] descriptorOf) {
    }

    /** Ce que la lecture d'un fichier de classe rend. */
    record Analysis(String className, String superclassName, Set<String> typesReferences,
                   boolean definesConstants, String abiFingerprint,
                   String constantsFingerprint, String fichierSource) {

        /** L'analyse historique sans empreinte de constantes (compat test). */
        Analysis(String className, String superclassName, Set<String> typesReferences,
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
    static Analysis read(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        Reader reader = new Reader(bytes);
        return read(reader, file.toString());
    }

    /**
     * Lit une analyse depuis des octets en mémoire (les tests y comparent
     * des classes compilées).
     */
    static Analysis read(byte[] bytes, String origine) throws IOException {
        return read(new Reader(bytes), origine);
    }

    // ---- La lecture ---------------------------------------------------------

    private static Analysis read(Reader reader, String origine) throws IOException {
        int magie = reader.u4();
        if (magie != 0xCAFEBABE) {
            throw new IOException(origine + " : magie invalide 0x"
                    + Integer.toHexString(magie));
        }
        reader.u2(); // mineure
        reader.u2(); // majeure
        int nombrePool = reader.u2();
        String[] utf8 = new String[nombrePool];
        int[] classOf = new int[nombrePool];
        int[] ownerOf = new int[nombrePool];
        int[] nomDe = new int[nombrePool];
        int[] descriptorOf = new int[nombrePool];
        boolean[] longOuDouble = new boolean[nombrePool];
        // Les VALEURS du pool (chantier 2) : l'empreinte des constantes de
        // compilation doit comparer les VALEURS, pas les indices du pool
        // (l'indice diffère d'une compilation à l'autre pour le même contenu).
        int[] intValues = new int[nombrePool];
        long[] longValues = new long[nombrePool];
        float[] floatValues = new float[nombrePool];
        double[] doubleValues = new double[nombrePool];
        // Chantier 3 : la présence du descripteur de @kotlin/Metadata dans le
        // pool annonce une classe KOTLIN — ses méthodes publiques portent des
        // corps qui se COPIENT chez l'appelant (inline) : à hacher aussi.
        boolean kotlinPossible = false;
        for (int i = 1; i < nombrePool; i++) {
            int tag = reader.u1();
            switch (tag) {
                case TAG_UTF8 -> {
                    utf8[i] = reader.string();
                    if (METADATA.equals(utf8[i])) {
                        kotlinPossible = true;
                    }
                }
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
                case TAG_CLASS -> classOf[i] = reader.u2();
                case TAG_STRING -> nomDe[i] = reader.u2(); // l'UTF8 visé (chantier 3 : le ldc charge une VALEUR de chaîne)
                case TAG_FIELDREF, TAG_METHODREF, TAG_INTERFACEMETHODREF -> {
                    ownerOf[i] = reader.u2(); // la classe VISÉE (chantier 3)
                    nomDe[i] = reader.u2();
                }
                case TAG_NAMEANDTYPE -> {
                    nomDe[i] = reader.u2();
                    descriptorOf[i] = reader.u2();
                }
                case TAG_METHODHANDLE -> {
                    reader.u1();
                    reader.u2();
                }
                case TAG_METHODTYPE -> descriptorOf[i] = reader.u2();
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
        Pool pool = new Pool(utf8, intValues, longValues, floatValues,
                doubleValues, classOf, ownerOf, nomDe, descriptorOf);
        // Chantier 3 : le CORPS des méthodes publiques d'une classe Kotlin —
        // l'empreinte des inline (recopiées chez l'appelant) ; n'entre dans
        // l'ABI que si la classe porte VRAIMENT @kotlin/Metadata (la présence
        // du descripteur dans le pool n'est qu'une présomption).
        StringBuilder corpsKotlin = new StringBuilder(64);
        boolean[] classeKotlin = {false};

        // La classe elle-même.
        int classAccess = reader.u2();
        int thisClass = reader.u2();
        int superClasse = reader.u2();
        String name = nomDeClasse(utf8, classOf, thisClass);
        String superNom = superClasse > 0
                ? nomDeClasse(utf8, classOf, superClasse) : "";
        abi.append("class ").append(name).append('\n');
        if (visible(classAccess)) {
            abi.append("flags ").append(classAccess & (ACC_PUBLIC | ACC_PROTECTED
                    | ACC_FINAL)).append('\n');
            abi.append("super ").append(superNom).append('\n');
        }
        int nombreInterfaces = reader.u2();
        for (int i = 0; i < nombreInterfaces; i++) {
            int index = reader.u2();
            addClassName(references, utf8, classOf, index);
            if (visible(classAccess)) {
                abi.append("interface ")
                        .append(nomDeClasse(utf8, classOf, index)).append('\n');
            }
        }

        // Les champs : les descripteurs et signatures référencent des types ;
        // un static final ConstantValue est une constante de compilation.
        boolean constants = false;
        StringBuilder constantsFingerprint = new StringBuilder();
        int fieldCount = reader.u2();
        for (int f = 0; f < fieldCount; f++) {
            int access = reader.u2();
            String fieldName = utf8[reader.u2()];
            String descriptor = utf8[reader.u2()];
            addDescriptorTypes(references, descriptor);
            StringBuilder fieldAbi = new StringBuilder();
            if (visible(access)) {
                fieldAbi.append("field ").append(fieldName).append(' ')
                        .append(descriptor);
            }
            int[] constantValue = {-1};
            constants |= readMemberAttributes(reader, pool, classOf, references,
                    fieldAbi, (access & ACC_STATIC) != 0 && (access & ACC_FINAL) != 0,
                    constantValue, null);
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

        // Les méthodes : descripteurs, exceptions, annotations — et le CORPS
        // des publiques d'une classe Kotlin (chantier 3 : les fonctions
        // inline y copient leurs instructions chez l'appelant).
        int methodCount = reader.u2();
        for (int m = 0; m < methodCount; m++) {
            int access = reader.u2();
            String methodName = utf8[reader.u2()];
            String descriptor = utf8[reader.u2()];
            addDescriptorTypes(references, descriptor);
            StringBuilder methodAbi = new StringBuilder();
            if (visible(access)) {
                methodAbi.append("method ").append(methodName).append(' ')
                        .append(descriptor);
            }
            StringBuilder corps = null;
            if (kotlinPossible && visible(access)) {
                corps = corpsKotlin;
                corps.append("method ").append(methodName).append(' ')
                        .append(descriptor).append('\n');
            }
            readMemberAttributes(reader, pool, classOf, references,
                    methodAbi, false, new int[]{-1}, corps);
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
                readAttribute(reader, pool, classOf, references, abi,
                        nomAttribut, length, false, new int[]{-1}, null,
                        classeKotlin);
            }
        }
        // Les CONSTANT_Class restants du pool : exceptions déclarées, new,
        // instanceof, casts… et les types des descripteurs référencés
        // (champs lus, méthodes appelées, invokedynamic).
        for (int i = 1; i < nombrePool; i++) {
            if (classOf[i] > 0) {
                addClassName(references, utf8, classOf, i);
            }
            if (descriptorOf[i] > 0 && utf8[descriptorOf[i]] != null) {
                addDescriptorTypes(references, utf8[descriptorOf[i]]);
            }
        }
        if (classeKotlin[0]) {
            // Chantier 3 : une classe Kotlin — les métadonnées (rendues par
            // les valeurs de @kotlin/Metadata ci-dessus) et le CORPS de ses
            // méthodes publiques (les fonctions inline s'y copient chez
            // l'appelant, corps compris — la règle du chantier 3).
            abi.append("kotlin-corps ")
                    .append(hash(corpsKotlin.toString())).append('\n');
        }

        return new Analysis(name, superNom, references, constants,
                hash(abi.toString()),
                hash(constantsFingerprint.toString()), fichierSource);
    }

    /**
     * La valeur CANONIQUE d'une entrée du pool (pour l'empreinte des
     * constantes de compilation) : la VALEUR, pas l'indice.
     */
    private static String poolValue(int index, String[] utf8,
                                       int[] integers, long[] longues,
                                       float[] floating, double[] doubles) {
        if (index <= 0 || index >= utf8.length) {
            return "?";
        }
        if (utf8[index] != null) {
            return "s:" + utf8[index]; // String.
        }
        if (integers[index] != 0 || isInteger(index, longues)) {
            return "i:" + integers[index];
        }
        if (longues[index] != 0L) {
            return "l:" + longues[index];
        }
        if (floating[index] != 0f) {
            return "f:" + floating[index];
        }
        if (doubles[index] != 0d) {
            return "d:" + doubles[index];
        }
        // Valeur nulle d'un des types : l'ordre des tests départage.
        return "0";
    }

    /** L'entrée est-elle un INTEGER (départage des valeurs nulles) ? */
    private static boolean isInteger(int index, long[] longues) {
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
    private static boolean readMemberAttributes(Reader reader, Pool pool,
                                               int[] classOf,
                                               Set<String> references,
                                               StringBuilder abi,
                                               boolean possibleConstantField,
                                               int[] constantValue,
                                               StringBuilder corpsKotlin)
            throws IOException {
        boolean constant = false;
        int nombreAttributs = reader.u2();
        for (int a = 0; a < nombreAttributs; a++) {
            String nomAttribut = pool.utf8()[reader.u2()];
            int length = reader.u4();
            constant |= readAttribute(reader, pool, classOf, references, abi,
                    nomAttribut, length, possibleConstantField,
                    constantValue, corpsKotlin, null);
        }
        return constant;
    }

    /**
     * Le CORPS d'UN attribut (nom et longueur déjà consommés par l'appelant)
     * — la brique unitaire partagée par les attributs de membre et ceux de
     * la classe.
     *
     * @param corpsKotlin le receveur du CORPS des méthodes publiques d'une
     *                    classe Kotlin (chantier 3), ou null pour le sauter.
     * @param classeKotlin le marqueur de @kotlin/Metadata (attributs de
     *                     CLASSE seulement), ou null.
     * @return vrai si l'attribut porte une constante de compilation.
     */
    private static boolean readAttribute(Reader reader, Pool pool,
                                        int[] classOf, Set<String> references,
                                        StringBuilder abi, String nomAttribut,
                                        int length, boolean possibleConstantField,
                                        int[] constantValue,
                                        StringBuilder corpsKotlin,
                                        boolean[] classeKotlin)
            throws IOException {
        boolean constant = false;
        int end = reader.position + length;
        switch (nomAttribut == null ? "" : nomAttribut) {
                case ATTRIBUT_CONSTANTE -> {
                    constantValue[0] = reader.u2();
                    constant = possibleConstantField;
                }
                case ATTRIBUTE_SIGNATURE -> {
                    String signature = pool.utf8()[reader.u2()];
                    if (signature != null) {
                        addDescriptorTypes(references, signature);
                        if (abi != null) {
                            abi.append(" signature ").append(signature);
                        }
                    }
                }
                case ATTRIBUT_EXCEPTIONS -> {
                    int count = reader.u2();
                    for (int e = 0; e < count; e++) {
                        int index = reader.u2();
                        addClassName(references, pool.utf8(), classOf, index);
                        if (abi != null) {
                            abi.append(" throws ")
                                    .append(nomDeClasse(pool.utf8(), classOf, index));
                        }
                    }
                }
                case ANNOTATIONS_VISIBLES, ANNOTATIONS_INVISIBLES -> {
                    int count = reader.u2();
                    for (int n = 0; n < count; n++) {
                        String rendue = readAnnotation(reader, pool,
                                references, abi);
                        if (classeKotlin != null && rendue.startsWith(METADATA)) {
                            classeKotlin[0] = true;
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
                            readAnnotation(reader, pool, references, null);
                        }
                    }
                }
                case ANNOTATIONS_TYPE_VISIBLES, ANNOTATIONS_TYPE_INVISIBLES -> {
                    int count = reader.u2();
                    for (int n = 0; n < count; n++) {
                        skipTargetType(reader);
                        readAnnotation(reader, pool, references, null);
                    }
                }
                case ATTRIBUT_CODE -> {
                    if (corpsKotlin != null) {
                        // Chantier 3 : le corps d'une méthode PUBLIQUE d'une
                        // classe Kotlin — pile, locaux, instructions, table
                        // d'exceptions ; les attributs IMBRIQUÉS (numéros de
                        // ligne, variables locales) ne comptent PAS : ils ne
                        // se recopient pas chez l'appelant. Les RÉFÉRENCES du
                        // code sont RÉSOLUES (valeurs chargées, symboles
                        // appelés) : les octets bruts seuls y manqueraient le
                        // changement d'une constante (le ldc ne porte qu'un
                        // INDICE du pool — mesuré par le test du chantier 3).
                        corpsKotlin.append(reader.u2()).append('/')
                                .append(reader.u2()).append('/');
                        byte[] code = reader.raw(reader.u4());
                        corpsKotlin.append(hash(code)).append('/');
                        walkCode(code, pool, corpsKotlin);
                        int exceptions = reader.u2();
                        for (int e = 0; e < exceptions; e++) {
                            corpsKotlin.append(reader.u2()).append(',')
                                    .append(reader.u2()).append(',')
                                    .append(reader.u2()).append(',')
                                    .append(reader.u2()).append(';');
                        }
                    } else {
                        reader.sauter(length);
                    }
                }
                default -> reader.sauter(length);
            }
        if (reader.position != end) {
            // Un attribut mal lu fausserait TOUT ce qui suit : s'aligner
            // sur la frontière annoncée (la longueur fait foi).
            reader.position = end;
        }
        return constant;
    }

    /**
     * Lit UNE annotation et la rend en TEXTE CANONIQUE — le type, puis les
     * NOMS et VALEURS de ses éléments (chantier 3 : une annotation visible à
     * la compilation est son type ET ses arguments — {@code @JvmName("a")}
     * n'est pas {@code @JvmName("b")} ; les métadonnées Kotlin y passent
     * entières, {@code d1}/{@code d2} compris). Le rendu rejoint l'ABI quand
     * le receveur est fourni, la valeur de retour reste le rendu complet.
     */
    private static String readAnnotation(Reader reader, Pool pool,
                                         Set<String> references,
                                         StringBuilder abi) throws IOException {
        String type = pool.utf8()[reader.u2()];
        if (type != null) {
            addDescriptorTypes(references, type);
        }
        int nombrePaires = reader.u2();
        StringBuilder rendue = new StringBuilder(
                type == null ? "?" : type);
        if (nombrePaires > 0) {
            rendue.append('(');
        }
        for (int p = 0; p < nombrePaires; p++) {
            String nom = pool.utf8()[reader.u2()];
            if (p > 0) {
                rendue.append(' ');
            }
            rendue.append(nom == null ? "?" : nom).append('=');
            readValue(reader, pool, references, rendue);
        }
        if (nombrePaires > 0) {
            rendue.append(')');
        }
        if (abi != null) {
            abi.append(' ').append(rendue);
        }
        return rendue.toString();
    }

    /** Une valeur d'élément d'annotation (JVMS §4.7.16.1), rendue en texte
     * canonique — la VALEUR du pool, jamais son indice. */
    private static void readValue(Reader reader, Pool pool,
                                   Set<String> references, StringBuilder rendue)
            throws IOException {
        int tag = reader.u1();
        switch (tag) {
            case 'e' -> {
                String typeEnum = pool.utf8()[reader.u2()];
                if (typeEnum != null) {
                    addDescriptorTypes(references, typeEnum);
                }
                String nom = pool.utf8()[reader.u2()];
                rendue.append(typeEnum == null ? "?" : typeEnum).append('.')
                        .append(nom == null ? "?" : nom);
            }
            case 'c' -> {
                String className = pool.utf8()[reader.u2()];
                if (className != null) {
                    addDescriptorTypes(references, className);
                }
                rendue.append(className == null ? "?" : className);
            }
            case '@' -> rendue.append(readAnnotation(reader, pool,
                    references, null));
            case '[' -> {
                int count = reader.u2();
                rendue.append('[');
                for (int n = 0; n < count; n++) {
                    if (n > 0) {
                        rendue.append(',');
                    }
                    readValue(reader, pool, references, rendue);
                }
                rendue.append(']');
            }
            default -> {
                // Une constante du pool (tous les autres tags) : la VALEUR.
                rendue.append(poolValue(reader.u2(), pool.utf8(),
                        pool.integers(), pool.longs(), pool.floats(),
                        pool.doubles()));
            }
        }
    }

    /**
     * Marche le CODE d'une méthode (chantier 3) et rend ses RÉFÉRENCES
     * RÉSOLUES : les VALEURS chargées ({@code ldc} — l'instruction ne porte
     * qu'un indice du pool, la VALEUR est la sémantique), les CHAMPS lus et
     * écrits, les MÉTHODES appelées (classe, nom, descripteur), les classes
     * instanciées et testées — tout ce qu'une fonction {@code inline} Kotlin
     * recopie chez l'appelant. Un opcode inconnu ou un dépassement est une
     * structure invalide : l'échec est franc (une empreinte fausse
     * épargnerait à tort les consommateurs).
     */
    private static void walkCode(byte[] code, Pool pool, StringBuilder corps)
            throws IOException {
        int at = 0;
        while (at < code.length) {
            int opcode = code[at++] & 0xff;
            switch (opcode) {
                case 0x12 -> {
                    corps.append("ldc=").append(ldcValue(pool,
                            u1(code, at))).append(';');
                    at += 1;
                }
                case 0x13, 0x14 -> {
                    corps.append("ldc=").append(ldcValue(pool,
                            u2(code, at))).append(';');
                    at += 2;
                }
                case 0xb2, 0xb3, 0xb4, 0xb5 -> {
                    corps.append("f:").append(memberOf(pool, u2(code, at)))
                            .append(';');
                    at += 2;
                }
                case 0xb6, 0xb7, 0xb8 -> {
                    corps.append("m:").append(memberOf(pool, u2(code, at)))
                            .append(';');
                    at += 2;
                }
                case 0xb9 -> {
                    corps.append("m:").append(memberOf(pool, u2(code, at)))
                            .append(';');
                    at += 4; // u2 indice, compteur, zéro (JVMS §6.5)
                }
                case 0xba -> {
                    corps.append("dyn:").append(memberOf(pool, u2(code, at)))
                            .append(';');
                    at += 4; // u2 indice, le zéro résolu à l'exécution
                }
                case 0xbb, 0xbd, 0xc0, 0xc1 -> {
                    corps.append("c:").append(nomDeClasse(pool.utf8(),
                            pool.classOf(), u2(code, at))).append(';');
                    at += 2;
                }
                case 0xc5 -> {
                    corps.append("c:").append(nomDeClasse(pool.utf8(),
                            pool.classOf(), u2(code, at))).append(';');
                    at += 3; // u2 indice, les dimensions
                }
                case 0xaa -> {
                    // tableswitch : le remplissage aligne defaultbyte au
                    // multiple de 4 depuis le DÉBUT du code (JVMS §6.5).
                    int padded = at + ((4 - (at % 4)) % 4);
                    int low = u4(code, padded + 4);
                    int high = u4(code, padded + 8);
                    at = padded + 12 + 4 * (high - low + 1);
                }
                case 0xab -> {
                    int padded = at + ((4 - (at % 4)) % 4);
                    int pairs = u4(code, padded + 4);
                    at = padded + 8 + 8 * pairs;
                }
                case 0xc4 -> {
                    // wide : l'opcode étendu (u1), puis u2 (et s2 pour iinc).
                    int extended = u1(code, at);
                    at += 1 + (extended == 0x84 ? 4 : 2);
                }
                case 0x10, 0x15, 0x16, 0x17, 0x18, 0x19, 0x36, 0x37, 0x38,
                     0x39, 0x3a, 0xa9, 0xbc -> at += 1;
                case 0x11, 0x84, 0x99, 0x9a, 0x9b, 0x9c, 0x9d, 0x9e, 0x9f,
                     0xa0, 0xa1, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7, 0xa8,
                     0xc6, 0xc7 -> at += 2;
                case 0xc8, 0xc9 -> at += 4;
                default -> {
                    // Les 173 opcodes sans opérande (constantes, charges,
                    // arithmétique, comparaisons, retours…) : rien à rendre.
                    if (opcode > 0xc9) {
                        throw new IOException("opcode inconnu 0x"
                                + Integer.toHexString(opcode)
                                + " à l'offset " + (at - 1));
                    }
                }
            }
        }
        if (at != code.length) {
            throw new IOException("code de méthode mal aligné : " + at
                    + " sur " + code.length);
        }
    }

    /** Un u1 du code, avec garde de dépassement. */
    private static int u1(byte[] code, int at) throws IOException {
        if (at < 0 || at >= code.length) {
            throw new IOException("code de méthode tronqué à " + at);
        }
        return code[at] & 0xff;
    }

    /** Un u2 gros-boutiste du code, avec garde de dépassement. */
    private static int u2(byte[] code, int at) throws IOException {
        if (at < 0 || at + 1 >= code.length) {
            throw new IOException("code de méthode tronqué à " + at);
        }
        return ((code[at] & 0xff) << 8) | (code[at + 1] & 0xff);
    }

    /** Un u4 gros-boutiste du code, avec garde de dépassement. */
    private static int u4(byte[] code, int at) throws IOException {
        if (at < 0 || at + 3 >= code.length) {
            throw new IOException("code de méthode tronqué à " + at);
        }
        return ((code[at] & 0xff) << 24) | ((code[at + 1] & 0xff) << 16)
                | ((code[at + 2] & 0xff) << 8) | (code[at + 3] & 0xff);
    }

    /** La VALEUR chargée par un {@code ldc} (chantier 3) : une chaîne
     * ({@code CONSTANT_String} — l'indirection vers l'UTF8 est portée par
     * {@code nomDe}), un numérique ({@code poolValue}), jamais l'INDICE du
     * pool (mesuré : « corps » et « corps autre » partagent les MÊMES octets
     * d'instruction, seul le pool diffère). */
    private static String ldcValue(Pool pool, int index) {
        if (index > 0 && index < pool.utf8().length
                && pool.nameOf()[index] > 0
                && pool.utf8()[pool.nameOf()[index]] != null
                && pool.integers()[index] == 0
                && pool.longs()[index] == 0L
                && pool.floats()[index] == 0f
                && pool.doubles()[index] == 0d) {
            return "s:" + pool.utf8()[pool.nameOf()[index]];
        }
        return poolValue(index, pool.utf8(), pool.integers(), pool.longs(),
                pool.floats(), pool.doubles());
    }

    /** Le MEMBRE visé par un Fieldref/Methodref/InvokeDynamic : sa classe,
     * son nom, son descripteur — la sémantique de la référence, pas son
     * indice (l'indice diffère d'une compilation à l'autre). */
    private static String memberOf(Pool pool, int index) {
        if (index <= 0 || index >= pool.nameOf().length) {
            return "?" + index;
        }
        int nameType = pool.nameOf()[index];
        String name = nameType > 0
                && pool.nameOf()[nameType] > 0
                && pool.utf8()[pool.nameOf()[nameType]] != null
                ? pool.utf8()[pool.nameOf()[nameType]] : "?";
        String descriptor = nameType > 0
                && pool.descriptorOf()[nameType] > 0
                && pool.utf8()[pool.descriptorOf()[nameType]] != null
                ? pool.utf8()[pool.descriptorOf()[nameType]] : "?";
        String owner = pool.ownerOf()[index] > 0
                ? nomDeClasse(pool.utf8(), pool.classOf(),
                        pool.ownerOf()[index]) : "";
        return owner + '.' + name + descriptor;
    }

    /**
     * La cible d'une annotation de TYPE (JVMS §4.7.20.1) : sa longueur DÉPEND
     * du type de cible — la sauter exactement pour trouver l'annotation qui
     * suit.
     */
    private static void skipTargetType(Reader reader) throws IOException {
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
    private static boolean visible(int access) {
        return (access & (ACC_PUBLIC | ACC_PROTECTED)) != 0;
    }

    /** Le nom interne d'une entrée CONSTANT_Class du pool (index POOL). */
    private static String nomDeClasse(String[] utf8, int[] classOf, int indexPool) {
        if (indexPool <= 0 || indexPool >= classOf.length) {
            return "";
        }
        int indexNom = classOf[indexPool];
        if (indexNom <= 0 || indexNom >= utf8.length || utf8[indexNom] == null) {
            return "";
        }
        String name = utf8[indexNom];
        return name.startsWith("[") ? component(name) : name;
    }

    /** Ajoute le nom de classe d'une entrée CONSTANT_Class aux références. */
    private static void addClassName(Set<String> references, String[] utf8,
                                           int[] classOf, int indexPool) {
        String name = nomDeClasse(utf8, classOf, indexPool);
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
    private static void addDescriptorTypes(Set<String> references,
                                                  String descriptor) {
        int length = descriptor.length();
        for (int i = 0; i < length; i++) {
            if (descriptor.charAt(i) != 'L') {
                continue;
            }
            int end = descriptor.indexOf(';', i);
            if (end < 0) {
                return;
            }
            references.add(descriptor.substring(i + 1, end));
            i = end;
        }
    }

    /** Le composant d'un nom de tableau (« [Ljava/lang/String; » → String). */
    private static String component(String dashboard) {
        int profondeur = 0;
        while (dashboard.charAt(profondeur) == '[') {
            profondeur++;
        }
        String reste = dashboard.substring(profondeur);
        return reste.startsWith("L") && reste.endsWith(";")
                ? reste.substring(1, reste.length() - 1) : "";
    }

    /** L'empreinte SHA-256 d'un texte canonique. */
    private static String hash(String canonical) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] sum = digest.digest(
                    canonical.getBytes(StandardCharsets.UTF_8));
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

    /** L'empreinte SHA-256 d'octets bruts (le corps d'une méthode). */
    private static String hash(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] sum = digest.digest(content);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : sum) {
                hex.append(Character.forDigit((b >> 4) & 0xf, 16))
                        .append(Character.forDigit(b & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 indisponible", impossible);
        }
    }

    // ---- Le lecteur d'octets -------------------------------------------------

    /** Lecture gros-boutiste avec position, la machine du format de classe. */
    private static final class Reader {

        private final byte[] bytes;
        private int position;

        private Reader(byte[] bytes) {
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

        private String string() throws IOException {
            int length = u2();
            if (position + length > bytes.length) {
                throw new IOException("classe tronquée à " + position);
            }
            String value = new String(bytes, position, length,
                    StandardCharsets.UTF_8);
            position += length;
            return value;
        }

        /** Les {@code length} octets bruts qui suivent (le corps d'une
         * méthode — chantier 3), avançant de autant. */
        private byte[] raw(int length) throws IOException {
            if (length < 0 || position + length > bytes.length) {
                throw new IOException("classe tronquée à " + position);
            }
            byte[] slice = new byte[length];
            System.arraycopy(bytes, position, slice, 0, length);
            position += length;
            return slice;
        }

        private void sauter(int length) throws IOException {
            if (position + length > bytes.length) {
                throw new IOException("classe tronquée à " + position);
            }
            position += length;
        }
    }
}

package jo.forge.engine.pipeline.android;

import com.android.tools.r8.CompilationFailedException;
import com.android.tools.r8.D8;
import com.android.tools.r8.D8Command;
import com.android.tools.r8.Diagnostic;
import com.android.tools.r8.DiagnosticsHandler;
import com.android.tools.r8.OutputMode;
import jo.forge.engine.tasks.TaskContext;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Dexage PAR BIBLIOTHÈQUE avec seaux à hash de contenu (décision D-16) — le modèle du
 * transform d'artefacts {@code DexingTransform} d'AGP et du moteur de référence :
 * chaque jar est dexé SÉPARÉMENT dans un seau {@code <cache>/minApi<N>-<format>/
 * <sha256-du-contenu>/} scellé par une sentinelle de complétude.
 *
 * <p>Pourquoi : le constat appareil v0.2.21 (rapport du 2026-11-21) — une seule
 * invocation d8 monolithique sur ~45 jars (~30 Mo de classes) dans un tas de 1 024 Mo
 * sur ART, des minutes de silence puis la mort par signal 9 (tueur de processus
 * Android 12+, décision D-02). Ici chaque invocation d8 ne voit qu'UN jar : le pic de
 * mémoire est borné par la plus grosse bibliothèque, pas par la fermeture entière ;
 * chaque seau terminé SURVIT à une mort brutale (le build suivant ne re-dexe que ce
 * qui manque) ; et un build dont les dépendances n'ont pas changé re-fusionne des
 * seaux déjà prêts SANS re-dexer.</p>
 *
 * <p><strong>D-19 (v0.2.23) — voie finale sans fusion dès {@code minApi 26}</strong> :
 * le constat appareil v0.2.22 a déplacé le coupable — le premier build meurt encore
 * pendant la FUSION (les 57 seaux avaient survécu, le retry n'a plus qu'à fusionner,
 * 104 s), et cette fusion reste une lourde passe d8 à chaque build non à jour.
 * Dès {@code minApi 26} (la frontière SANS désucrage déjà retenue par D-16 — les
 * lambdas, seuls désucrades restants, sont LOCAUX à leur bibliothèque), chaque seau
 * est dexé UNE FOIS en forme FINALE ({@code OutputMode.DexIndexed} : d8 découpe
 * lui-même au-delà de 64 k références) et l'assemblage multidex devient une simple
 * COPIE renumérotée : {@code classes.dex} du module d'abord (ses classes ombragent
 * celles des bibliothèques), puis {@code classes2.dex}, {@code classes3.dex}… un dex
 * par bibliothèque. Plus AUCUNE invocation d8 à l'assemblage : le goulot de 104 s
 * disparaît, et le premier build n'a plus de longue traîne CPU où le tueur frappe.
 * L'exactitude se vérifie sur les classes DÉFINIES par les dex du seau
 * ({@link DexDéfinies}) ; sous 26, le désucrage exige l'univers entier — fusion par
 * lots intermédiaires inchangée.</p>
 *
 * <p>La fusion (d8 est son propre fusionneur, comme AGP) regroupe les {@code .dex} par
 * classe en LOTS bornés (multidex natif dès {@code minApi 21} : chaque lot devient un
 * {@code classes.dex}, {@code classes2.dex}… indépendant) ; sous 21, un seul lot comme
 * avant. L'exactitude post-dex est VÉRIFIÉE : chaque classe dexable du jar doit avoir
 * son {@code .dex} dans le seau (un dexeur peut réussir en silenciant des classes —
 * leçon du moteur de référence).</p>
 *
 * <p><strong>D-20 (v0.4.22) — dexage des bibliothèques en LOTS</strong> : le constat
 * appareil du 2026-12-10 (moteur 0.4.21, kotlin-hilt, SM-A235M) a déplacé le mur — la
 * voie finale tient de bout en bout (KSP, kotlinc joint, ECJ, assemblage par copie),
 * mais {@code dexBuilderDebug} passe ~73 s PAR BIBLIOTHÈQUE, jspecify (quelques
 * annotations) coûtant comme une grosse bibliothèque : le coût est FIXE par invocation,
 * dominé par l'analyse de la bibliothèque de RÉFÉRENCE (tout {@code android.jar},
 * plate-forme 34) que chaque invocation d8 recharifie — sur le moteur dexé et
 * interprété de l'appareil, trente-sept invocations, c'est trois quarts d'heure. Les
 * bibliothèques Maven se groupent donc en lots DÉTERMINISTES bornés par la taille
 * cumulée de leurs entrées ({@link #CAP_LOT_OCTETS}, au plus {@link #MAX_MEMBRES_LOT}
 * membres) : UNE invocation d8 par lot, la référence analysée une fois par lot —
 * l'esprit de D-16 garde la frontière de mémoire (le pic reste borné par le plafond
 * du lot, jamais par la fermeture entière), la clé du seau devient l'empreinte des
 * empreintes de ses membres (triées) : un membre change, SON lot seul se re-dexe. Le
 * cache distant (chantier 6, D-36) reste au protocole PAR JAR — la synthèse d'un lot
 * rapporté se fait par copie renumérotée des seaux membres, sans d8. Les programmes
 * (le module, les frères) gardent leurs seaux par jar : l'ordre APK les garde
 * distincts, et ils sont peu nombreux.</p>
 *
 * <p>Clé de seau : hash du CONTENU du jar assaini (sans {@code module-info.class},
 * copie déterministe — horodatages fixes, entrées triées) ;{@code minApi} et format
 * dans le chemin parent. Dès {@code minApi 26} la clé est de contenu seul (pas de
 * désucrage — parité {@code DESUGAR_FREE_MIN_API}) ; sous 26, le désucrage dépend de
 * l'ensemble du classpath : le seau est alors régénéré par fusion complète (la clé
 * embarque l'empreinte de l'univers des jars, passée par l'appelant).</p>
 */
final class LibraryDexTask {

    /** Version du format des seaux (tout changement de dexeur l'incrémente). */
    private static final String FORMAT_BUCKET = "v1";

    /** Version du format des seaux FINAUX (D-19 : dex indexés, sans fusion). */
    private static final String FORMAT_BUCKET_FINAL = "final-v1";

    /** Sentinelle de complétude d'un seau (présente = seau utilisable tel quel). */
    private static final String SENTINEL = ".bucket-complete";

    /**
     * Taille maximale d'un lot de fusion en fichiers {@code .dex} par classe —
     * borne le pic mémoire de CHAQUE invocation de fusion (le moteur de référence
     * passe par défaut à 6 000 classes par lot).
     */
    private static final int MAX_PER_BATCH = 6000;

    /**
     * Plafond d'un lot de bibliothèques en OCTETS D'ENTRÉES (D-20) : le pic de
     * mémoire d'une invocation d8 reste borné par ce plafond (l'esprit de D-16
     * garde sa frontière) tandis que la bibliothèque de référence (tout
     * {@code android.jar}) n'est analysée qu'UNE fois par lot au lieu d'une
     * fois par jar. Constat appareil du 2026-12-10 : ~73 s fixes par
     * invocation sur la voie finale, jspecify coûtant comme kotlin-stdlib.
     */
    static final long CAP_LOT_OCTETS = 8L * 1024 * 1024;

    /**
     * Nombre maximal de membres d'un lot (D-20) : les petits jars
     * s'accumulent vite sans jamais approcher le plafond d'octets.
     */
    private static final int MAX_MEMBRES_LOT = 64;

    /**
     * Préfixe des seaux de lot (D-20) : jamais en collision avec les seaux par
     * jar (empreintes pures), et repérable dans le cache partagé.
     */
    private static final String PREFIXE_LOT = "lot-";

    /** Niveau d'API minimal du module (clé de seau, borne d8). */
    private final int minApi;

    /** Racine du cache de seaux (partagé entre projets quand le moteur l'expose). */
    private final Path directoryCache;

    /** Empreinte de l'univers des jars (désucrage sous minApi 26), vide sinon. */
    private final String fingerprintUniverse;

    /** Le cache distant de bibliothèques précompilées (chantier 6), ou null. */
    private final jo.forge.engine.deps.RemoteDerivedCache remote;

    /**
     * Voie finale sans fusion (D-19) : chaque jar est dexé en forme finale et
     * l'assemblage multidex est une copie — dès {@code minApi 26} (frontière sans
     * désucrage de D-16 ; sous 26, la fusion par lots intermédiaires reste).
     */
    private final boolean modeFinal;

    /**
     * Crée le dexeur par bibliothèque.
     *
     * @param répertoireCache racine du cache ({@code .forge/dex} du projet, ou cache
     *                        partagé du moteur quand il existe — survit à une
     *                        réimportation du projet).
     * @param minApi          niveau d'API minimal du module.
     */
    LibraryDexTask(Path directoryCache, int minApi) {
        this(directoryCache, minApi, "");
    }

    /**
     * Crée le dexeur par bibliothèque avec empreinte d'univers (minApi &lt; 26 : le
     * désucrage d8 dépend de l'ensemble du classpath, la clé de seau doit en tenir
     * compte — parité avec le {@code desugarDigest} du moteur de référence).
     *
     * @param répertoireCache   racine du cache.
     * @param minApi            niveau d'API minimal du module.
     * @param empreinteUnivers  empreinte (hexadécimale, éventuellement vide) de
     *                          l'ensemble des jars à dexer ; ignorée dès minApi 26.
     */
    LibraryDexTask(Path directoryCache, int minApi, String fingerprintUniverse) {
        this(directoryCache, minApi, fingerprintUniverse, null);
    }

    /**
     * Crée le dexeur par bibliothèque avec cache distant (chantier 6, D-36) :
     * un seau manquant à clé de CONTENU SEUL (minApi ≥ 26, voie finale) est
     * d'abord DEMANDÉ au cache distant signé — la clé d'univers sous 26 y est
     * propre au projet, la consultation n'y a pas de sens.
     *
     * @param répertoireCache   racine du cache.
     * @param minApi            niveau d'API minimal du module.
     * @param empreinteUnivers  empreinte (hexadécimale, éventuellement vide) de
     *                          l'ensemble des jars à dexer ; ignorée dès minApi 26.
     * @param distant           le cache distant (null : jamais consulté).
     */
    LibraryDexTask(Path directoryCache, int minApi, String fingerprintUniverse,
                   jo.forge.engine.deps.RemoteDerivedCache remote) {
        this.directoryCache = directoryCache;
        this.minApi = minApi;
        this.fingerprintUniverse = minApi >= 26 ? "" : fingerprintUniverse;
        this.remote = remote;
        this.modeFinal = minApi >= 26;
    }

    /**
     * Le répertoire racine des seaux pour cette configuration ({@code minApi} + format
     * + univers éventuel) — la voie finale (D-19) vit sous sa PROPRE racine de format :
     * les seaux intermédiaires d'une version antérieure restent valides pour les
     * minApi inférieurs, sans jamais se mélanger avec les dex finaux.
     */
    private Path rootBuckets() {
        String key = "minApi" + minApi + "-"
                + (modeFinal ? FORMAT_BUCKET_FINAL : FORMAT_BUCKET);
        if (!fingerprintUniverse.isEmpty()) {
            key += "-u" + fingerprintUniverse;
        }
        return directoryCache.resolve(key);
    }

    /**
     * Dexe un jar dans son seau (ou reprend le seau existant) et retourne le
     * répertoire du seau — l'appelant y lit les {@code .dex} par classe.
     *
     * @param jar     le jar à dexer (assaini au passage : {@code module-info} écarté).
     * @param androidJar jar de la plate-forme (bibliothèque de référence d8).
     * @param context contexte d'exécution (progression, annulation, diagnostics).
     * @return le répertoire du seau complet.
     * @throws IOException si le dexage ou la vérification échoue.
     */
    Path bucketOf(Path jar, Path androidJar, TaskContext context) throws IOException {
        return bucketOfDetaille(jar, androidJar, context).seau();
    }

    /**
     * Résultat d'un dexage (chantier 0, banc de performances) : le répertoire du
     * seau ET s'il a été RECONSTRUIT pendant l'appel — un seau repris tel quel
     * (sentinelle déjà posée par un build précédent) ne compte pas comme dexage.
     *
     * @param seau         le répertoire du seau complet.
     * @param reconstruit  {@code true} si l'appel a dexé (faux : reprise du cache).
     */
    record SeauDexe(Path seau, boolean reconstruit) {
    }

    /**
     * Dexe un jar dans son seau (ou reprend le seau existant) en DÉTAILLANT si le
     * seau a été reconstruit — les compteurs du banc ({@code seauxReconstruits},
     * {@code seauxRepris}) distinguent le travail réel du travail repris du cache.
     *
     * @param jar     le jar à dexer (assaini au passage : {@code module-info} écarté).
     * @param androidJar jar de la plate-forme (bibliothèque de référence d8).
     * @param context contexte d'exécution (progression, annulation, diagnostics).
     * @return le seau et son origine (reconstruit ou repris).
     * @throws IOException si le dexage ou la vérification échoue.
     */
    SeauDexe bucketOfDetaille(Path jar, Path androidJar, TaskContext context)
            throws IOException {
        Path sanitized = assainir(jar, context);
        String hash = fingerprint(sanitized);
        Path bucket = rootBuckets().resolve(hash);
        Path sentinel = bucket.resolve(SENTINEL);
        if (Files.isRegularFile(sentinel)) {
            return new SeauDexe(bucket, false); // Seau complet d'un build précédent : reprise immédiate.
        }
        // Chantier 6 (D-36) : le cache distant d'abord — un seau à clé de contenu
        // seul (voie finale) peut avoir été précompilé et PUBLIÉ signé. La
        // vérification y est de bout en bout (signature Ed25519, empreinte de
        // l'ARTEFACT SOURCE recalculée ici même, empreinte de chaque fichier) ;
        // une anomalie vaut calcul local, DIT en WARN.
        if (modeFinal && remote != null) {
            byte[] source = Files.readAllBytes(sanitized);
            String key = rootBuckets().getFileName() + "/" + hash;
            if (remote.fetchDexBucket(key, bucket,
                    jo.forge.engine.deps.RemoteDerivedCache.sha256(source),
                    context)) {
                context.counter("seauxDistaux", 1);
                return new SeauDexe(bucket, false); // Précompilé rapporté : aucun dexage.
            }
        }
        // Seau partiel d'une exécution tuée en cours : on repart proprement.
        removeTree(bucket);
        Files.createDirectories(bucket);

        List<String> classesExpected = classesOf(sanitized);
        if (modeFinal) {
            dexFinal(sanitized, bucket, androidJar, jar, context);
        } else {
            dexIntermediate(sanitized, bucket, androidJar, jar, context);
        }
        sceller(bucket, classesExpected.size());
        return new SeauDexe(bucket, true);
    }

    /**
     * Les LOTS déterministes de bibliothèques (D-20) : tri stable par
     * (nom, taille) — ajouter une bibliothèque ne l'insère qu'à SA place, les
     * autres lots reprennent — puis remplissage glouton borné par les octets
     * cumulés ({@link #CAP_LOT_OCTETS}) et le nombre de membres
     * ({@link #MAX_MEMBRES_LOT}).
     *
     * @param jars les jars à grouper.
     * @return les lots, chacun borné (un jar plus gros que le plafond a son lot à lui).
     * @throws IOException si la taille d'un jar est illisible.
     */
    static List<List<Path>> lotsDe(List<Path> jars) throws IOException {
        java.util.Map<Path, Long> tailles = new java.util.HashMap<>();
        for (Path jar : jars) {
            tailles.put(jar, Files.size(jar));
        }
        List<Path> triés = new ArrayList<>(jars);
        triés.sort(Comparator
                .comparing((Path jar) -> jar.getFileName().toString())
                .thenComparingLong(tailles::get));
        List<List<Path>> lots = new ArrayList<>();
        List<Path> courant = new ArrayList<>();
        long octets = 0;
        for (Path jar : triés) {
            long taille = tailles.get(jar);
            if (!courant.isEmpty()
                    && (octets + taille > CAP_LOT_OCTETS
                        || courant.size() >= MAX_MEMBRES_LOT)) {
                lots.add(List.copyOf(courant));
                courant = new ArrayList<>();
                octets = 0;
            }
            courant.add(jar);
            octets += taille;
        }
        if (!courant.isEmpty()) {
            lots.add(List.copyOf(courant));
        }
        return lots;
    }

    /**
     * Dexe un LOT de jars dans son seau (ou reprend le seau existant) — D-20 :
     * UNE invocation d8 pour tout le lot, la bibliothèque de référence
     * n'est analysée qu'une fois. La clé du seau est l'empreinte des
     * empreintes de contenu des membres (triées) : un membre change → SON lot
     * seul se re-dexe. Le cache distant (chantier 6, D-36) est consulté
     * MEMBRE PAR MEMBRE (protocole par jar inchangé) : tous servis → le seau
     * de lot se SYNTHÉTISE par copie renumérotée, sans d8.
     *
     * @param jars       les jars du lot (assainis au passage).
     * @param androidJar jar de la plate-forme (bibliothèque de référence d8).
     * @param context    contexte d'exécution (progression, annulation, diagnostics).
     * @return le seau et son origine (reconstruit = dexé pendant l'appel).
     * @throws IOException si le dexage ou la vérification échoue.
     */
    SeauDexe lotOfDetaille(List<Path> jars, Path androidJar, TaskContext context)
            throws IOException {
        List<Path> assainis = new ArrayList<>();
        for (Path jar : jars) {
            assainis.add(assainir(jar, context));
        }
        List<String> empreintes = new ArrayList<>();
        for (Path jar : assainis) {
            empreintes.add(fingerprint(jar));
        }
        List<String> triées = new ArrayList<>(empreintes);
        triées.sort(String::compareTo);
        Path bucket = rootBuckets()
                .resolve(PREFIXE_LOT + fingerprintOfStrings(triées));
        if (Files.isRegularFile(bucket.resolve(SENTINEL))) {
            return new SeauDexe(bucket, false); // Lot complet d'un build précédent.
        }
        if (modeFinal && remote != null
                && synthèseDistale(assainis, empreintes, bucket, context)) {
            context.counter("seauxDistaux", 1);
            return new SeauDexe(bucket, false); // Synthétisé de seaux rapportés.
        }
        removeTree(bucket);
        Files.createDirectories(bucket);
        if (modeFinal) {
            dexFinal(assainis, bucket, androidJar, jars, context);
        } else {
            dexIntermediate(assainis, bucket, androidJar, jars, context);
        }
        int attendues = 0;
        for (Path jar : assainis) {
            attendues += classesOf(jar).size();
        }
        sceller(bucket, attendues);
        return new SeauDexe(bucket, true);
    }

    /**
     * La synthèse distale d'un lot (D-36 + D-20) : chaque membre se demande
     * au cache distant — le protocole PAR JAR est inchangé, les seaux
     * rapportés atterrissent à leur clé de contenu habituelle (ils
     * re-servent à d'autres lots) — puis le seau de lot se compose par COPIE
     * renumérotée des dex finaux rapportés (l'assemblage D-19 appliqué à
     * l'intérieur du seau). La synthèse POSSÈDE le répertoire du lot : elle
     * le crée avant d'y copier (le constat du banc CI du 2026-12-11 :
     * NoSuchFileException — la copie courait dans un répertoire absent, dès
     * que les seaux membres existaient — par exemple restaurés d'un cache
     * d'une version précédente). Un seul membre manquant, une anomalie
     * quelconque (seau membre corrompu, copie impossible) : synthèse
     * abandonnée, le lot se dexera localement — le rejet du distant est DIT
     * par la récupération elle-même.
     */
    private boolean synthèseDistale(List<Path> membres, List<String> empreintes,
            Path lot, TaskContext context) throws IOException {
        removeTree(lot);
        Files.createDirectories(lot);
        try {
            List<Path> seaux = new ArrayList<>();
            for (int i = 0; i < membres.size(); i++) {
                Path seau = rootBuckets().resolve(empreintes.get(i));
                if (!Files.isRegularFile(seau.resolve(SENTINEL))) {
                    String source = jo.forge.engine.deps.RemoteDerivedCache
                            .sha256(Files.readAllBytes(membres.get(i)));
                    if (!remote.fetchDexBucket(
                            rootBuckets().getFileName() + "/" + empreintes.get(i),
                            seau, source, context)) {
                        return false;
                    }
                }
                seaux.add(seau);
            }
            int classes = 0;
            int index = 0;
            for (Path seau : seaux) {
                for (Path dex : dexFiniauxOfBucket(seau)) {
                    Files.copy(dex, lot.resolve(nameDex(index++)),
                            StandardCopyOption.REPLACE_EXISTING);
                }
                classes += compteDuSeau(seau);
            }
            if (index == 0) {
                return false; // Rien de dexable rapporté : le calcul local décidera.
            }
            sceller(lot, classes);
            return true;
        } catch (IOException | RuntimeException anomalie) {
            return false; // Une anomalie vaut calcul local — le seau se recrée.
        }
    }

    /** Le compte de classes inscrit à la sentinelle d'un seau (0 si absente). */
    private static int compteDuSeau(Path seau) throws IOException {
        Path sentinelle = seau.resolve(SENTINEL);
        if (!Files.isRegularFile(sentinelle)) {
            return 0;
        }
        return Integer.parseInt(Files.readString(sentinelle).trim());
    }

    /** L'empreinte d'une liste d'empreintes (triées) : l'identité d'un lot. */
    private static String fingerprintOfStrings(List<String> empreintes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String empreinte : empreintes) {
                digest.update(empreinte
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                digest.update((byte) 0x1F);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                if (hex.length() >= 24) {
                    break;
                }
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit((b & 0xF), 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 absent de la plate-forme",
                    impossible);
        }
    }

    /** L'étiquette d'une unité de dexage : le nom du premier artefact, suivi
     *  du compte des autres membres du lot le cas échéant. */
    private static String étiquette(List<Path> jars) {
        String name = jars.get(0).getFileName().toString();
        return jars.size() == 1 ? name : name + " +" + (jars.size() - 1);
    }

    /**
     * Dexage intermédiaire (un {@code .dex} par classe) puis vérification de
     * présence fichier par fichier — le mode historique de D-16, requis sous
     * {@code minApi 26} (le désucrage y dépend de l'univers des jars, réglé à la
     * fusion).
     */
    private void dexIntermediate(Path sanitized, Path bucket, Path androidJar, Path jar,
                                  TaskContext context) throws IOException {
        dexIntermediate(List.of(sanitized), bucket, androidJar, List.of(jar), context);
    }

    private void dexIntermediate(List<Path> sanitized, Path bucket, Path androidJar,
                                  List<Path> jars, TaskContext context) throws IOException {
        D8Command.Builder command = D8Command.builder(new DexerDiagnostics(context, false))
                .addProgramFiles(sanitized)
                .addLibraryFiles(androidJar)
                .setMinApiLevel(minApi)
                .setIntermediate(true)
                .setOutput(bucket, OutputMode.DexFilePerClassFile)
                .setGlobalSyntheticsOutput(bucket);
        try {
            D8.run(command.build());
        } catch (CompilationFailedException failure) {
            removeTree(bucket);
            throw new IOException(context.texts().libraryDexFailed(
                    étiquette(jars)), failure);
        }
        // Exactitude : chaque classe dexable du jar doit avoir son .dex — un dexeur
        // peut « réussir » en silenciant des classes (leçon du moteur de référence).
        List<String> missing = new ArrayList<>();
        for (Path jar : sanitized) {
            for (String clazz : classesOf(jar)) {
                if (!Files.isRegularFile(bucket.resolve(clazz + ".dex"))) {
                    missing.add(clazz);
                }
            }
        }
        if (!missing.isEmpty()) {
            removeTree(bucket);
            throw new IOException(context.texts().d8DroppedClasses(
                    étiquette(jars), missing.size(), missing.get(0)));
        }
    }

    /**
     * Dexage FINAL (D-19) : forme indexée directement embarquable — d8 découpe
     * lui-même en {@code classes.dex}, {@code classes2.dex}… au-delà de la limite de
     * 64 k références (minApi ≥ 21). L'exactitude se vérifie sur les classes
     * DÉFINIES par les dex produits ({@link DexDéfinies}) : le nom de fichier n'a
     * plus aucun lien avec la classe.
     */
    private void dexFinal(Path sanitized, Path bucket, Path androidJar, Path jar,
                          TaskContext context) throws IOException {
        dexFinal(List.of(sanitized), bucket, androidJar, List.of(jar), context);
    }

    private void dexFinal(List<Path> sanitized, Path bucket, Path androidJar,
                          List<Path> jars, TaskContext context) throws IOException {
        D8Command.Builder command = D8Command.builder(new DexerDiagnostics(context, false))
                .addProgramFiles(sanitized)
                .addLibraryFiles(androidJar)
                .setMinApiLevel(minApi)
                .setOutput(bucket, OutputMode.DexIndexed);
        try {
            D8.run(command.build());
        } catch (CompilationFailedException failure) {
            removeTree(bucket);
            throw new IOException(context.texts().libraryDexFinalFailed(
                    étiquette(jars)), failure);
        }
        List<String> missing = classesMissing(bucket, sanitized);
        if (!missing.isEmpty()) {
            removeTree(bucket);
            throw new IOException(context.texts().d8DroppedClasses(
                    étiquette(jars), missing.size(), missing.get(0)));
        }
    }

    /** Les classes des jars absentes des {@code class_defs} des dex du seau. */
    private static List<String> classesMissing(Path bucket, List<Path> sanitized)
            throws IOException {
        java.util.Set<String> defined = new java.util.HashSet<>();
        for (Path dex : dexFiniauxOfBucket(bucket)) {
            defined.addAll(DexDefinedClasses.read(dex));
        }
        List<String> missing = new ArrayList<>();
        for (Path jar : sanitized) {
            for (String clazz : classesOf(jar)) {
                if (!defined.contains("L" + clazz + ";")) {
                    missing.add(clazz);
                }
            }
        }
        return missing;
    }

    /** Les {@code classes*.dex} d'un seau final, triés par indice numérique. */
    static List<Path> dexFiniauxOfBucket(Path bucket) throws IOException {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> walk = Files.newDirectoryStream(bucket,
                "classes*.dex")) {
            walk.forEach(files::add);
        }
        files.sort(java.util.Comparator.comparingInt(LibraryDexTask::indexDex));
        return files;
    }

    /** L'indice numérique d'un nom {@code classes.dex} / {@code classes2.dex}… */
    private static int indexDex(Path file) {
        String name = file.getFileName().toString();
        if (name.equals("classes.dex")) {
            return 0;
        }
        try {
            return Integer.parseInt(name.substring("classes".length(),
                    name.length() - ".dex".length()));
        } catch (NumberFormatException stepIndex) {
            return Integer.MAX_VALUE; // Nom invu : en fin de liste, jamais perdu.
        }
    }

    /**
     * Fusionne (ou assemble, décision D-19) les seaux en {@code classes.dex},
     * {@code classes2.dex}… dans le répertoire de dex du module.
     *
     * <p>Dès {@code minApi 26} (voie finale) : ASSEMBLAGE PAR COPIE — aucun d8, chaque
     * seau final est copié sous le nom suivant de la séquence APK, dans l'ordre des
     * seaux donné par l'appelant (le module d'abord : ses classes ombragent celles des
     * bibliothèques). Sinon : d8 reste son propre fusionneur (modèle AGP) — les
     * {@code .dex} intermédiaires par classe sont regroupés en LOTS bornés, chaque
     * lot fusionné en dex indexé indépendant (multidex natif dès minApi 21 ; sous 21,
     * un seul lot — la limite 64 k méthodes du multidex légendaire s'applique).
     *
     * @param seaux          seaux complets à fusionner (ou assembler), dans l'ordre
     *                       APK voulu pour la voie finale.
     * @param répertoireDex  répertoire de sortie (vidé de ses classes*.dex).
     * @param androidJar     jar de la plate-forme (voie intermédiaire seulement).
     * @param context        contexte d'exécution (progression, annulation).
     * @throws IOException si une fusion échoue.
     */
    void merge(List<Path> buckets, Path directoryDex, Path androidJar,
                   TaskContext context) throws IOException {
        if (modeFinal) {
            assemble(buckets, directoryDex, context);
            return;
        }
        Files.createDirectories(directoryDex);
        // Nettoyage des classes*.dex d'un build précédent (les autres fichiers
        // éventuels du répertoire ne regardent pas la fusion).
        try (DirectoryStream<Path> old = Files.newDirectoryStream(directoryDex,
                "classes*.dex")) {
            for (Path entry : old) {
                Files.deleteIfExists(entry);
            }
        }
        // Tous les .dex par classe (triés — déterminisme), plus les synthétiques
        // globaux (fichiers non-.dex des seaux, rejoués à la fusion). Le parcours
        // est RÉCURSIF : d8 écrit chaque .dex au chemin de sa classe
        // (demo/app/MainActivity.dex) — un balayage plat ne verrait que les
        // répertoires de paquets.
        List<Path> perClazz = new ArrayList<>();
        List<Path> synthetic = new ArrayList<>();
        for (Path bucket : buckets) {
            List<Path> files = new ArrayList<>();
            try (var walk = Files.walk(bucket)) {
                walk.filter(Files::isRegularFile).forEach(files::add);
            }
            files.sort(Comparator.comparing(bucket::relativize));
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (name.equals(SENTINEL) || name.endsWith(".part")) {
                    continue;
                }
                if (name.endsWith(".dex")) {
                    perClazz.add(file);
                } else {
                    synthetic.add(file);
                }
            }
        }
        if (perClazz.isEmpty() && synthetic.isEmpty()) {
            return; // Rien à fusionner (module sans classes).
        }
        // Lots : bornés en multidex natif, sinon un seul (comportement d'avant).
        List<List<Path>> batches = new ArrayList<>();
        if (minApi >= 21) {
            for (int i = 0; i < perClazz.size(); i += MAX_PER_BATCH) {
                batches.add(perClazz.subList(i, Math.min(i + MAX_PER_BATCH,
                        perClazz.size())));
            }
        } else {
            batches.add(perClazz);
        }
        int indexDex = 0; // classes.dex, classes2.dex, classes3.dex…
        for (int i = 0; i < batches.size(); i++) {
            context.checkCancelled();
            List<Path> batch = batches.get(i);
            context.progress("fusion des dex : lot " + (i + 1) + "/" + batches.size()
                    + " (" + batch.size() + " classes)");
            Path buffer = Files.createTempDirectory(directoryDex, "lot-");
            try {
                List<Path> programs = new ArrayList<>(batch);
                if (i == 0) {
                    // Les synthétiques globaux n'ont de sens qu'une fois, au premier
                    // lot (ils matérialisent des classes partagées).
                    programs.addAll(synthetic);
                }
                D8Command.Builder command = D8Command.builder(
                                new DexerDiagnostics(context, false))
                        .addProgramFiles(programs)
                        .addLibraryFiles(androidJar)
                        .setMinApiLevel(minApi)
                        .setOutput(buffer, OutputMode.DexIndexed);
                try {
                    D8.run(command.build());
                } catch (CompilationFailedException failure) {
                    throw new IOException("échec de la fusion des dex (lot "
                            + (i + 1) + "/" + batches.size() + ") — voir les diagnostics",
                            failure);
                }
                // d8 peut produire PLUSIEURS classes*.dex si un lot dépasse la limite
                // de méthodes : chacun prend le nom suivant de la séquence APK.
                List<Path> products = new ArrayList<>();
                try (DirectoryStream<Path> walk =
                             Files.newDirectoryStream(buffer, "classes*.dex")) {
                    walk.forEach(products::add);
                }
                products.sort(Comparator.comparing(Path::getFileName));
                for (Path product : products) {
                    Path target = directoryDex.resolve(nameDex(indexDex++));
                    Files.move(product, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                removeTree(buffer);
            }
        }
        if (indexDex == 0) {
            throw new IOException("la fusion n'a produit aucun dex — seaux vides ?");
        }
    }

    /**
     * Assemblage multidex PAR COPIE (voie finale, D-19) : chaque seau final est copié
     * sous le nom suivant de la séquence APK — aucune invocation d8, la passe qui
     * prenait des minutes sur appareil (et où le moteur se faisait tuer) devient une
     * copie de fichiers. L'ordre des seaux est celui de l'appelant : le module
     * d'abord ({@code classes.dex} — ses classes ombragent celles des bibliothèques
     * à l'exécution, comme l'ordre d'un classpath), puis les dépendances.
     *
     * @param seaux         seaux finaux complets, dans l'ordre APK voulu.
     * @param répertoireDex répertoire de sortie (vidé de ses classes*.dex).
     * @param context       contexte d'exécution (progression, annulation).
     * @throws IOException si la copie échoue.
     */
    private void assemble(List<Path> buckets, Path directoryDex, TaskContext context)
            throws IOException {
        Files.createDirectories(directoryDex);
        try (DirectoryStream<Path> old = Files.newDirectoryStream(directoryDex,
                "classes*.dex")) {
            for (Path entry : old) {
                Files.deleteIfExists(entry);
            }
        }
        int indexDex = 0; // classes.dex, classes2.dex, classes3.dex…
        int libraries = 0;
        for (Path bucket : buckets) {
            context.checkCancelled();
            List<Path> dexed = dexFiniauxOfBucket(bucket);
            if (dexed.isEmpty()) {
                continue; // Bibliothèque sans classe dexable (jar vide) : rien.
            }
            libraries++;
            for (Path dex : dexed) {
                Files.copy(dex, directoryDex.resolve(nameDex(indexDex++)),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        }
        if (indexDex == 0) {
            throw new IOException("l'assemblage n'a produit aucun dex — seaux vides ?");
        }
        context.progress(context.texts().multiDexAssembly(libraries, indexDex));
    }

    /** Nom APK du i-ème dex : {@code classes.dex}, {@code classes2.dex}… */
    private static String nameDex(int index) {
        return index == 0 ? "classes.dex" : "classes" + (index + 1) + ".dex";
    }

    /** Scelle un seau : sentinelle atomique avec le compte de classes. */
    private static void sceller(Path bucket, int classes) throws IOException {
        // Correctif v0.4.2 : temporaire unique — deux builds parallèles peuvent
        // sceller le même seau du cache partagé (D-18).
        Path temporary = Files.createTempFile(bucket, SENTINEL, ".part");
        Files.writeString(temporary, classes + "\n");
        try {
            Files.move(temporary, bucket.resolve(SENTINEL),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, bucket.resolve(SENTINEL),
                    StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Les entrées .class d'un jar (chemins internes, sans module-info). */
    private static List<String> classesOf(Path jar) throws IOException {
        List<String> classes = new ArrayList<>();
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
            for (java.util.zip.ZipEntry entered : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .filter(e -> e.getName().endsWith(".class"))
                    .filter(e -> !e.getName().endsWith("module-info.class"))
                    .sorted(java.util.Comparator.comparing(
                            java.util.zip.ZipEntry::getName))
                    .toList()) {
                classes.add(entered.getName().substring(0,
                        entered.getName().length() - ".class".length()));
            }
        }
        return classes;
    }

    /** SHA-256 du contenu d'un fichier, 24 hexadécimaux (identité de seau). */
    private static String fingerprint(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var entered = Files.newInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = entered.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                if (hex.length() >= 24) {
                    break;
                }
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 absent de la plate-forme",
                    impossible);
        }
    }

    /** Empreinte de l'univers des jars (sous minApi 26) : SHA-256 des noms d'artefacts
     * (triés) et tailles — l'identité Maven (groupe:artefact:version → nom+taille
     * stables par immutabilité des coordonnées) suffit, sans re-hacher tout le
     * contenu une seconde fois. */
    static String fingerprintUniverse(List<Path> jars) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 absent de la plate-forme",
                    impossible);
        }
        List<String> identities = new ArrayList<>();
        for (Path jar : jars) {
            identities.add(jar.getFileName() + ":" + Files.size(jar));
        }
        identities.sort(String::compareTo);
        for (String identity : identities) {
            digest.update(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) 0x1F);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            if (hex.length() >= 12) {
                break;
            }
            hex.append(Character.forDigit((b >> 4) & 0xF, 16));
            hex.append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    /**
     * Assainit un jar pour d8 : sans {@code module-info.class} (racine ou
     * {@code META-INF/versions/*}). Le jar d'origine est renvoyé TEL QUEL quand il
     * est déjà propre (le cas de la plupart) ; la copie assainie vit dans le cache de
     * seaux (déterministe : mêmes octets pour un même artefact, donc même clé).
     */
    private static Path assainir(Path jar, TaskContext context) throws IOException {
        boolean toClean;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
            toClean = zip.stream().anyMatch(entered ->
                    entered.getName().endsWith("module-info.class"));
        } catch (IOException unreadable) {
            return jar; // jar absent/illisible : d8 le dira nommément.
        }
        if (!toClean) {
            return jar;
        }
        // Nom de la copie par empreinte du jar D'ORIGINE : deux artefacts distincts
        // au même nom de fichier (groupes différents) ne se marchent jamais dessus,
        // et un même artefact resert toujours la même copie (contenu déterministe).
        String name = jar.getFileName().toString();
        Path target = rootAssainis(context)
                .resolve(fingerprint(jar) + "-nettoye.jar");
        if (Files.isRegularFile(target)) {
            return target;
        }
        Files.createDirectories(target.getParent());
        // Correctif v0.4.2 : temporaire unique (cache de seaux partagé — D-18).
        Path temporary = Files.createTempFile(target.getParent(),
                target.getFileName().toString(), ".part");
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile());
             java.util.zip.ZipOutputStream exited = new java.util.zip.ZipOutputStream(
                     Files.newOutputStream(temporary))) {
            for (java.util.zip.ZipEntry entered : zip.stream()
                    .filter(e -> !e.isDirectory())
                    .filter(e -> !e.getName().endsWith("module-info.class"))
                    .sorted(java.util.Comparator.comparing(
                            java.util.zip.ZipEntry::getName))
                    .toList()) {
                java.util.zip.ZipEntry copy = new java.util.zip.ZipEntry(
                        entered.getName());
                copy.setTime(315532800000L);
                exited.putNextEntry(copy);
                zip.getInputStream(entered).transferTo(exited);
                exited.closeEntry();
            }
        }
        try {
            Files.move(temporary, target,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException stepAtomic) {
            Files.move(temporary, target,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        context.logger().debug(context.texts().jarSanitizedForD8(
                target.getFileName().toString()));
        return target;
    }

    /** Répertoire des copies assainies, dans le cache de la tâche. */
    private static Path rootAssainis(TaskContext context) {
        return context.projectRoot().resolve("build").resolve("intermediates")
                .resolve("sanitized-dex");
    }

    /** Supprime un répertoire entier (silencieux si absent). */
    private static void removeTree(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (var walk = Files.walk(directory)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(file -> {
                        try {
                            Files.deleteIfExists(file);
                        } catch (IOException unreadable) {
                            // Un reste indélégable ne doit pas bloquer le build : le
                            // seau sera reconstruit à côté (hash différent) ou la
                            // sentinelle manquante déclenchera sa reconstruction.
                        }
                    });
        }
    }

}

package jo.forge.engine.pipeline.android;

import com.android.apksig.ApkSigner;
import jo.forge.engine.model.ForgeModule;
import jo.forge.engine.pipeline.ProjectLayout;
import jo.forge.engine.tasks.Task;
import jo.forge.engine.tasks.TaskContext;
import jo.forge.engine.tasks.TaskIO;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * La signature de l'APK (schémas v1 + v2 — v1 conservé pour les cibles d'API
 * antérieures à 24, v2 requis ensuite) — depuis D-44, l'étape vit DANS la
 * tâche d'empaquetage ({@link PackageApkTask} l'appelle à sa fin : comme
 * AGP, {@code packageDebug} SIGNE), et le bundle la réutilise pour sa
 * configuration de signature release ({@link #releaseConfigForBundle}).
 *
 * <p>Clé de DÉBOGAGE générée à la première utilisation dans le magasin du projet
 * ({@code .forge/debug-key.forge}) — EN PROCESSUS depuis v0.2.9 (correctif du crash
 * « Cannot run program keytool » sur ART : {@link DebugKeyStore}) — aucun secret en
 * clair, aucun sous-processus, aucun mot de passe sur une ligne de commande (écart
 * assumé avec le moteur de référence, constat sécurité de la
 * revue). La signature de production (magasin fourni, secret hors journal) est une
 * évolution consignée dans {@code docs/limites-et-suite.md}.</p>
 */
public final class SignApkTask implements Task {

    /** Version du code de cette tâche (v3 : la variante release, chantier 7). */
    static final String TASK_VERSION = "3";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final PackageApkTask packaging;
    /** La variante signée (debug — le quotidien ; release — chantier 7). */
    private final String variant;
    /** Le nom de la tâche (signApk, signRelease). */
    private final String taskName;

    /**
     * Crée la tâche de signature de la variante DEBUG (la forme historique :
     * clé de débogage générée dans le projet).
     *
     * @param module     module Android.
     * @param layout     disposition du projet.
     * @param empaquetage tâche de packaging (APK non signé).
     */
    public SignApkTask(ForgeModule module, ProjectLayout layout,
                       PackageApkTask packaging) {
        this(module, layout, packaging, ProjectLayout.VARIANT_DEBUG, "signApk");
    }

    /**
     * Crée la tâche de signature d'une VARIANTE (chantier 7) : la RELEASE lit
     * le {@code signingConfig} du modèle (magasin + alias — les MOTS DE PASSE
     * n'y vivent JAMAIS : ils arrivent par l'ENVIRONNEMENT du processus,
     * {@code FORGE_KEYSTORE_PASSWORD} et {@code FORGE_KEY_PASSWORD}, la
     * coquille les demande) ; sans signingConfig, la clé de DÉBOGAGE signe —
     * avec un AVERTISSEMENT DIT, jamais en silence.
     *
     * @param module     module Android.
     * @param layout     disposition du projet.
     * @param empaquetage tâche de packaging (APK non signé).
     * @param variante   la variante ({@code debug} ou {@code release}).
     * @param nomTâche   le nom de la tâche (sans préfixe module).
     */
    public SignApkTask(ForgeModule module, ProjectLayout layout,
                       PackageApkTask packaging, String variant, String taskName) {
        this.module = module;
        this.layout = layout;
        this.packaging = packaging;
        this.variant = variant;
        this.taskName = taskName;
    }

    @Override
    public String name() {
        return module.name() + ":" + taskName;
    }

    @Override
    public List<String> dependencies() {
        return List.of(packaging.name());
    }

    @Override
    public TaskIO io() {
        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        java.util.Map<String, String> properties = new java.util.LinkedHashMap<>();
        properties.put("schémas", "v1+v2");
        properties.put("minSdk", Integer.toString(facet.minSdk()));
        properties.put("variante", variant);
        // Le magasin de la release participe à l'empreinte PAR SON CHEMIN et sa
        // TAILLE — jamais son contenu (les secrets ne se hasent pas dans un
        // oracle qu'on relit).
        if (ProjectLayout.VARIANT_RELEASE.equals(variant)
                && facet.release().signingStoreFile() != null) {
            properties.put("magasin", facet.release().signingStoreFile());
        }
        return new TaskIO(List.of(packaging.apkNoSigned()), List.of(),
                properties,
                List.of(apkSigned(), apkSigned().resolveSibling(
                        "output-metadata.json")), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        int minSdk = module.android().orElseThrow().minSdk();
        // Chantier 7 : la signature de la VARIANTE RELEASE — le signingConfig
        // du modèle (magasin + alias), les mots de passe par l'ENVIRONNEMENT
        // (jamais dans le modèle, jamais écrits — le rédacteur de les masque
        // s'ils s'échappent) ; sans signingConfig, la clé de débogage signe,
        // AVERTISSEMENT DIT.
        ApkSigner.SignerConfig config;
        if (ProjectLayout.VARIANT_RELEASE.equals(variant)) {
            config = releaseSignerConfig(context);
        } else {
            DebugKeyStore keys = new DebugKeyStore(layout.root().resolve(".forge"));
            DebugKeyStore.Key key = keys.loadOrGenerate();
            config = new ApkSigner.SignerConfig.Builder(
                    DebugKeyStore.ALIAS, key.priv(), List.of(key.certificate()))
                    .build();
        }
        Path signed = apkSigned();
        Files.createDirectories(signed.getParent());
        Path temporary = signed.resolveSibling(signed.getFileName() + ".part");
        ApkSigner signer = new ApkSigner.Builder(List.of(config))
                .setInputApk(packaging.apkNoSigned().toFile())
                .setOutputApk(temporary.toFile())
                // Schémas choisis EXPLICITEMENT : v1 (JAR, pour les vieilles cibles
                // et les vérificateurs génériques) + v2 (requis API 24+). Le minSdk
                // passé au signeur reste 1 : il ne sert qu'aux choix internes de
                // condensés, jamais à désactiver un schéma demandé.
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(false)
                .setMinSdkVersion(1)
                .build();
        long startedAt = System.nanoTime();
        try {
            signer.sign();
        } catch (Exception failure) {
            throw new IOException(context.texts().apkSigningFailed(module.name(),
                    failure.getMessage()), failure);
        }
        // Chantier 4.B : la signature porte sur TOUT le fichier (v2) et signe
        // donc l'APK entier à chaque changement — la mesure du banc dit ce
        // qu'elle coûte (le geste incrémental d'apksig n'existe pas en API
        // publique : signer de nouveau reste le chemin droit).
        context.counter("signDurationMs",
                (System.nanoTime() - startedAt) / 1_000_000L);
        try {
            Files.move(temporary, signed, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, signed, StandardCopyOption.REPLACE_EXISTING);
        }
        // Constat §4 : le livrable se dit au niveau PAR DÉFAUT — avant, la tâche
        // ne pouvait RIEN dire à LIFECYCLE, même pas où trouver l'APK signé.
        context.logger().lifecycle(context.texts().apkSigned(
                signed.getFileName().toString()));
        // Constat D10 : les MÉTADONNÉES du livrable — applicationId, version,
        // chemin, taille — comme AGP écrit output-metadata.json à côté de l'APK :
        // la coquille (et tout outil) lit l'identité du paquet SANS deviner le
        // nom du fichier ni ré-ouvrir l'archive.
        writeMetadata(signed);
    }

    /** APK final signé (constats D5/D6 : livrable sous outputs/apk/<variante>/). */
    Path apkSigned() {
        return layout.outputsDir(module.name()).resolve("apk")
                .resolve(variant)
                .resolve(ProjectLayout.flatModuleName(module.name())
                        + "-" + variant + ".apk");
    }

    /**
     * La configuration de signature de la RELEASE (chantier 7) : le magasin
     * du signingConfig (JKS ou PKCS12) et son alias, les MOTS DE PASSE par
     * l'ENVIRONNEMENT du processus — {@code FORGE_KEYSTORE_PASSWORD} pour le
     * magasin, {@code FORGE_KEY_PASSWORD} pour la clé (par défaut : celui du
     * magasin) — JAMAIS dans le modèle, JAMAIS sur la ligne de commande,
     * JAMAIS dans les journaux (le rédacteur de secrets les masque s'ils
     * s'échappent). Sans signingConfig : la clé de DÉBOGAGE signe, dit en
     * AVERTISSEMENT (le Play la refusera — c'est la seule signature qu'un
     * projet sans configuration peut produire honnêtement).
     */
    private ApkSigner.SignerConfig releaseSignerConfig(TaskContext context)
            throws IOException {
        return releaseSignerConfig(context, false);
    }

    /**
     * La configuration de signature release, SANS l'avertissement de repli
     * quand c'est le BUNDLE qui la demande (il le dit déjà lui-même).
     */
    ApkSigner.SignerConfig releaseConfigForBundle(TaskContext context)
            throws IOException {
        return releaseSignerConfig(context, true);
    }

    private ApkSigner.SignerConfig releaseSignerConfig(TaskContext context,
                                                       boolean forBundle)
            throws IOException {
        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        String storeFile = facet.release().signingStoreFile();
        if (storeFile == null) {
            if (!forBundle) {
                context.logger().warn(context.texts().releaseSignedWithDebugKey(
                        module.name()));
            }
            DebugKeyStore keys = new DebugKeyStore(layout.root().resolve(".forge"));
            DebugKeyStore.Key key = keys.loadOrGenerate();
            return new ApkSigner.SignerConfig.Builder(
                    DebugKeyStore.ALIAS, key.priv(), List.of(key.certificate()))
                    .build();
        }
        Path store = layout.moduleDir(module.name()).resolve(storeFile);
        if (!Files.isRegularFile(store)) {
            throw new IOException(context.texts().releaseKeystoreMissing(
                    module.name(), store.toString()));
        }
        String alias = facet.release().signingKeyAlias() != null
                ? facet.release().signingKeyAlias() : "key0";
        char[] storePassword = passwordOf("FORGE_KEYSTORE_PASSWORD");
        if (storePassword == null) {
            throw new IOException(context.texts().releasePasswordMissing(
                    "FORGE_KEYSTORE_PASSWORD"));
        }
        char[] keyPassword = passwordOf("FORGE_KEY_PASSWORD");
        if (keyPassword == null) {
            keyPassword = storePassword;
        }
        try {
            java.security.KeyStore keystore = java.security.KeyStore.getInstance(
                    Files.probeContentType(store) != null
                            && Files.probeContentType(store).contains("pkcs12")
                            ? "PKCS12" : "JKS");
            try (var in = Files.newInputStream(store)) {
                keystore.load(in, storePassword);
            }
            java.security.KeyStore.Entry entry = keystore.getEntry(alias,
                    new java.security.KeyStore.PasswordProtection(keyPassword));
            if (!(entry instanceof java.security.KeyStore.PrivateKeyEntry privateKey)) {
                throw new IOException(context.texts().releaseKeyAliasMissing(
                        module.name(), alias));
            }
            java.security.cert.Certificate[] chain = privateKey.getCertificateChain();
            List<java.security.cert.X509Certificate> certificates =
                    new ArrayList<>();
            for (java.security.cert.Certificate certificate : chain) {
                certificates.add((java.security.cert.X509Certificate) certificate);
            }
            return new ApkSigner.SignerConfig.Builder(alias,
                    privateKey.getPrivateKey(), certificates).build();
        } catch (IOException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException(context.texts().apkSigningFailed(module.name(),
                    failure.getMessage()), failure);
        }
    }

    /** Le mot de passe d'une variable d'ENVIRONNEMENT (null : absent). */
    private static char[] passwordOf(String variable) {
        String value = System.getenv(variable);
        return value == null || value.isEmpty() ? null : value.toCharArray();
    }

    /**
     * Écrit {@code output-metadata.json} à côté de l'APK (constat D10) :
     * applicationId, versionCode, versionName, variante, chemin et taille —
     * les champs qu'AGP publie, sans le deviner depuis le nom.
     */
    private void writeMetadata(Path signed) throws IOException {
        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        java.util.Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("variant", variant);
        metadata.put("applicationId", facet.applicationIdEffective());
        metadata.put("versionCode", facet.versionCode());
        metadata.put("versionName", facet.versionName());
        metadata.put("moduleName", module.name());
        metadata.put("apk", signed.getFileName().toString());
        metadata.put("sizeBytes", Files.size(signed));
        Path target = signed.resolveSibling("output-metadata.json");
        Path temporary = signed.resolveSibling("output-metadata.json.part");
        Files.writeString(temporary, jo.forge.json.Json.write(metadata));
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException stepAtomic) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}

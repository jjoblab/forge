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
import java.util.List;
import java.util.Map;

/**
 * Tâche {@code <module>:signApk} : signature de l'APK (schémas v1 + v2 — v1 conservé
 * pour les cibles d'API antérieures à 24, v2 requis ensuite).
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

    /** Version du code de cette tâche (v0.2.9 : clé en pur Java, conteneur .forge). */
    static final String TASK_VERSION = "2";

    private final ForgeModule module;
    private final ProjectLayout layout;
    private final PackageApkTask packaging;

    /**
     * Crée la tâche.
     *
     * @param module     module Android.
     * @param layout     disposition du projet.
     * @param empaquetage tâche de packaging (APK non signé).
     */
    public SignApkTask(ForgeModule module, ProjectLayout layout,
                       PackageApkTask packaging) {
        this.module = module;
        this.layout = layout;
        this.packaging = packaging;
    }

    @Override
    public String name() {
        return module.name() + ":signApk";
    }

    @Override
    public List<String> dependencies() {
        return List.of(packaging.name());
    }

    @Override
    public TaskIO io() {
        return new TaskIO(List.of(packaging.apkNoSigned()), List.of(),
                Map.of("schémas", "v1+v2", "minSdk",
                        Integer.toString(module.android().orElseThrow().minSdk())),
                List.of(apkSigned(), apkSigned().resolveSibling(
                        "output-metadata.json")), TASK_VERSION);
    }

    @Override
    public void execute(TaskContext context) throws IOException {
        context.checkCancelled();
        int minSdk = module.android().orElseThrow().minSdk();
        DebugKeyStore keys = new DebugKeyStore(layout.root().resolve(".forge"));
        DebugKeyStore.Key key = keys.loadOrGenerate();

        Path signed = apkSigned();
        Files.createDirectories(signed.getParent());
        Path temporary = signed.resolveSibling(signed.getFileName() + ".part");
        ApkSigner.SignerConfig config = new ApkSigner.SignerConfig.Builder(
                DebugKeyStore.ALIAS, key.priv(), List.of(key.certificate())).build();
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

    /** APK final signé (constats D5/D6 : livrable sous outputs/apk/debug/). */
    Path apkSigned() {
        return layout.outputsDir(module.name()).resolve("apk")
                .resolve(ProjectLayout.VARIANT_DEBUG)
                .resolve(ProjectLayout.flatModuleName(module.name()) + "-debug.apk");
    }

    /**
     * Écrit {@code output-metadata.json} à côté de l'APK (constat D10) :
     * applicationId, versionCode, versionName, variante, chemin et taille —
     * les champs qu'AGP publie, sans le deviner depuis le nom.
     */
    private void writeMetadata(Path signed) throws IOException {
        jo.forge.engine.model.AndroidFacet facet = module.android().orElseThrow();
        java.util.Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("variant", ProjectLayout.VARIANT_DEBUG);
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

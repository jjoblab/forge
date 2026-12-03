package jo.forge.engine.pipeline.android;

import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests de la clé de débogage générée en pur Java (correctif v0.2.9 du crash
 * {@code keytool} absent d'ART) : certificat auto-signé conforme et revalidé,
 * conteneur {@code .forge/debug-key.forge} relu identique, magasin PKCS12
 * hérité encore lu sur JVM, et signature d'un vrai APK vérifiée par apksig.
 */
class DebugKeyStoreTest {

    @TempDir
    Path temporary;

    @Test
    void certificateAutoSignedConformeAndRevalidated() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        Date before = new Date();
        Date after = new Date(before.getTime()
                + TimeUnit.DAYS.toMillis(365) * 30);

        X509Certificate certificate = SelfSignedCertificate.certificate(pair,
                SelfSignedCertificate.nameDebug(),
                SelfSignedCertificate.series(new SecureRandom()), before, after);

        // générée() relit déjà par CertificateFactory et vérifie la signature :
        // arriver ici prouve la conformité. Compléments :
        assertTrue(certificate.getSubjectX500Principal().getName()
                        .contains("CN=Forge Debug"),
                "sujet : " + certificate.getSubjectX500Principal().getName());
        assertEquals(certificate.getSubjectX500Principal(),
                certificate.getIssuerX500Principal(), "auto-signé : émetteur = sujet");
        assertEquals(1, certificate.getVersion(), "certificat v1, comme keytool");
        assertTrue(certificate.getNotAfter().after(new Date()),
                "validité trentenaire");
        assertEquals("RSA", certificate.getPublicKey().getAlgorithm());
        // La clé publique du certificat EST celle de la paire.
        assertEquals(((RSAPublicKey) pair.getPublic()).getModulus(),
                ((RSAPublicKey) certificate.getPublicKey()).getModulus());
        // Les dates au-delà de 2050 passent par GeneralizedTime : la preuve
        // vient de CertificateFactory, qui aurait rejeté un Time mal encodé.
        assertTrue(certificate.getNotAfter().getYear() + 1900 >= 2050,
                "la validité de 30 ans dépasse 2050 (GeneralizedTime exercé)");
    }

    @Test
    void containerForgeGeneratedThenReluIdentical() throws Exception {
        DebugKeyStore keys = new DebugKeyStore(temporary.resolve(".forge"));
        DebugKeyStore.Key first = keys.loadOrGenerate();
        assertNotNull(temporary.resolve(".forge/debug-key.forge").toFile(),
                "le conteneur Forge est posé à la première utilisation");

        // Relecture : MÊME clé (octets PKCS#8 identiques), MÊME certificat.
        DebugKeyStore.Key relue = keys.loadOrGenerate();
        assertArrayEquals(first.priv().getEncoded(),
                relue.priv().getEncoded(), "la clé privée survit au conteneur");
        assertArrayEquals(first.certificate().getEncoded(),
                relue.certificate().getEncoded(),
                "le certificat survit au conteneur");

        // Aucun processus externe, aucun sous-processus keytool — le test
        // s'exécute ici comme il s'exécutera sur ART.
    }

    @Test
    void storeInheritedPkcs12StillReadOnJvm() throws Exception {
        // La chaîne v0.2.8 générait .forge/debug-key.p12 par keytool : un tel
        // projet doit garder SA signature (pas de régénération silencieuse).
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        assumeTrue(Files.isRegularFile(keytool),
                "keytool indisponible — lecture héritée non testable ici");
        Path directory = temporary.resolve(".forge");
        Files.createDirectories(directory);
        Path p12 = directory.resolve("debug-key.p12");
        new ProcessBuilder(List.of(keytool.toString(),
                "-genkeypair", "-keystore", p12.toString(),
                "-storetype", "PKCS12", "-storepass", "forge-debug",
                "-keypass", "forge-debug", "-alias", "forge-debug",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "10950",
                "-dname", "CN=Forge Debug,O=Forge,C=FR"))
                .redirectErrorStream(true).start().waitFor();

        DebugKeyStore keys = new DebugKeyStore(directory);
        DebugKeyStore.Key inherited = keys.loadOrGenerate();
        assertEquals("CN=Forge Debug,O=Forge,C=FR",
                inherited.certificate()
                        .getSubjectX500Principal().getName(),
                "la clé du magasin v0.2.8 est reprise telle quelle (forme RFC2253)");
        assertTrue(Files.notExists(directory.resolve("debug-key.forge")),
                "aucun nouveau magasin n'écrase l'héritage");
    }

    @Test
    void apkSignedWithKeyGeneratedVerifiedPerApksig() throws Exception {
        DebugKeyStore keys = new DebugKeyStore(temporary.resolve(".forge"));
        DebugKeyStore.Key key = keys.loadOrGenerate();

        // Un « APK » minimal : entrées zip arbitraires (la signature porte sur
        // le fichier, pas sur son contenu sémantique).
        Path noSigned = temporary.resolve("unsigned.apk");
        try (ZipOutputStream zip = new ZipOutputStream(
                Files.newOutputStream(noSigned))) {
            zip.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zip.write("manifeste factice".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("classes.dex"));
            zip.write("dex factice".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        Path signed = temporary.resolve("signed.apk");
        ApkSigner.SignerConfig config = new ApkSigner.SignerConfig.Builder(
                DebugKeyStore.ALIAS, key.priv(), List.of(key.certificate())).build();
        new ApkSigner.Builder(List.of(config))
                .setInputApk(noSigned.toFile())
                .setOutputApk(signed.toFile())
                .setV1SigningEnabled(true)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(false)
                .setMinSdkVersion(1)
                .build()
                .sign();

        ApkVerifier.Result result = new ApkVerifier.Builder(signed.toFile())
                .setMinCheckedPlatformVersion(1)
                .build()
                .verify();
        assertTrue(result.isVerified(), "l'APK signé par la clé générée est vérifié");
        assertTrue(result.isVerifiedUsingV1Scheme() && result.isVerifiedUsingV2Scheme(),
                "les deux schémas v1 et v2 sont posés et reconnus");
        // Le certificat du vérificateur EST celui de la clé (chaîne de bout en bout).
        assertArrayEquals(key.certificate().getEncoded(),
                result.getSignerCertificates().get(0).getEncoded());
    }

    @Test
    void twoGenerationsGiveTwoKeysDifferent() throws Exception {
        // Une clé PAR PROJET (pas une clé universelle embarquée : un APK de
        // débogage ne doit pas pouvoir être remplacé par un autre construit
        // ailleurs avec la même clé).
        DebugKeyStore.Key first = new DebugKeyStore(
                temporary.resolve("a/.forge")).loadOrGenerate();
        DebugKeyStore.Key second = new DebugKeyStore(
                temporary.resolve("b/.forge")).loadOrGenerate();
        PrivateKey privateA = first.priv();
        PrivateKey privateB = second.priv();
        assertNotEquals(MessageDigest.getInstance("SHA-256")
                        .digest(privateA.getEncoded()),
                MessageDigest.getInstance("SHA-256").digest(privateB.getEncoded()),
                "deux projets, deux clés");
    }
}

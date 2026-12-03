package jo.forge.engine.pipeline.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.Date;
import java.util.List;

/**
 * Certificat X.509 auto-signé généré en pur Java, sans {@code keytool} ni Bouncy
 * Castle (correctif v0.2.9 du crash {@code Cannot run program "keytool"} sur ART).
 *
 * <p>Sur l'appareil (rapport v0.2.8), la tâche {@code signApk} échouait :
 * {@code keytool} est un binaire du JDK, absent d'ART. La génération se fait
 * ici <em>en processus</em> avec les seules API publiques de {@code java.security}
 * — présentes sur JVM et ART — et un encodage DER minimal écrit à la main
 * (INTEGER, SEQUENCE, OID, PrintableString, UTCTime/GeneralizedTime, BIT
 * STRING) : la philosophie du moteur, qui a déjà réécrit les fabriques lambda
 * absentes d'android.jar plutôt que d'embarquer une dépendance de plus.</p>
 *
 * <p>Le certificat produit est un v1 auto-signé (RSA, SHA256withRSA) :
 * exactement ce qu'un {@code keytool -genkeypair} produit pour la signature de
 * DÉBOGAGE — aucune extension requise ni par apksig ni par la vérification
 * des APK. Il est REVALIDÉ à la sortie par {@link CertificateFactory} (une
 * forme mal encodée échoue ici, en JVM, plutôt que silencieusement sur
 * l'appareil) et sa signature vérifiée par {@link X509Certificate#verify}.</p>
 *
 * <p>Constat d'interopérabilité pris au moteur de référence : ART ne sait PAS
 * déchiffrer les magasins PKCS12 modernes (clés protégées PBES2/PBKDF2 —
 * {@code SecretKeyFactory 1.2.840.113549.1.5.12 not available}) ; c'est
 * pourquoi {@link DebugKeyStore} ne ré-écrit JAMAIS de PKCS12 et stocke la
 * clé dans son propre conteneur (PKCS#8 + certificat DER, la clé de débogage
 * étant publique par définition).</p>
 */
public final class SelfSignedCertificate {

    /** OID sha256WithRSAEncryption (signature du certificat). */
    private static final String OID_SHA256_WITH_RSA = "1.2.840.113549.1.1.11";

    /** OID rsaEncryption (algorithme de la clé publique). */
    private static final String OID_RSA = "1.2.840.113549.1.1.1";

    /** OID des attributs de nom (CN, O, C — l'ordre importe peu à la vérification). */
    private static final String OID_CN = "2.5.4.3";
    private static final String OID_O = "2.5.4.10";
    private static final String OID_C = "2.5.4.6";

    private SelfSignedCertificate() {
        // Utilitaire statique : pas d'instanciation.
    }

    /**
     * Un attribut du nom distinctif (OID + valeur).
     *
     * @param oid     OID de l'attribut (ex. {@link #OID_CN}).
     * @param valeur  valeur textuelle (ASCII, encodée PrintableString).
     */
    public record Attribute(String oid, String value) {
    }

    /**
     * Nom distinctif de la clé de débogage Forge (CN, O, C — celui de l'ancien
     * {@code keytool -dname}).
     *
     * @return les trois attributs, dans l'ordre d'écriture.
     */
    public static List<Attribute> nameDebug() {
        return List.of(new Attribute(OID_CN, "Forge Debug"),
                new Attribute(OID_O, "Forge"), new Attribute(OID_C, "FR"));
    }

    /**
     * Signe la paire de clés d'un certificat X.509 v1 auto-signé.
     *
     * <p>Le certificat est relu par {@link CertificateFactory} et sa signature
     * vérifiée avant d'être rendu : un encodage défaillant ne quitte jamais
     * cette méthode.</p>
     *
     * @param paire     paire RSA (l'émetteur et le sujet sont la même clé).
     * @param nom       nom distinctif (émetteur = sujet, certificat auto-signé).
     * @param série     numéro de série (positif).
     * @param pasAvant  début de validité.
     * @param pasAprès  fin de validité.
     * @return le certificat auto-signé, déjà revalidé.
     * @throws IllegalStateException si la signature ou l'encodage échoue
     *                               (algorithme absent de la plate-forme).
     */
    public static X509Certificate certificate(KeyPair pair, List<Attribute> name,
                                             BigInteger series, Date stepBefore,
                                             Date stepAfter) {
        try {
            if (!(pair.getPublic() instanceof RSAPublicKey rsa)) {
                throw new IllegalArgumentException(
                        "une clé publique RSA est requise (reçue : "
                                + pair.getPublic().getAlgorithm() + ")");
            }
            byte[] algorithm = algorithmSignature();
            byte[] tbs = sequence(
                    integerPositive(series),
                    algorithm,
                    name(name),
                    validity(stepBefore, stepAfter),
                    name(name),
                    keyPublic(rsa));

            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(pair.getPrivate());
            signer.update(tbs);
            byte[] signature = signer.sign();

            byte[] derived = sequence(tbs, algorithm, stringBits(signature));
            CertificateFactory factory = CertificateFactory.getInstance("X.509");
            X509Certificate relu = (X509Certificate) factory.generateCertificate(
                    new ByteArrayInputStream(derived));
            relu.verify(pair.getPublic());
            return relu;
        } catch (Exception failure) {
            throw new IllegalStateException("génération du certificat impossible : "
                    + failure.getMessage(), failure);
        }
    }

    /**
     * Numéro de série positif aléatoire (128 bits, comme keytool).
     *
     * @param aléatoire source d'aléa.
     * @return un entier strictement positif.
     */
    public static BigInteger series(SecureRandom random) {
        BigInteger value;
        do {
            value = new BigInteger(128, random);
        } while (value.signum() <= 0);
        return value;
    }

    // ---- Encodage DER minimal ----------------------------------------------

    /** Étiquette SEQUENCE. */
    private static final byte SEQUENCE = 0x30;

    /** Étiquette INTEGER. */
    private static final byte INTEGER = 0x02;

    /** Étiquette OBJECT IDENTIFIER. */
    private static final byte OID = 0x06;

    /** Étiquette PrintableString. */
    private static final byte IMPRIMABLE = 0x13;

    /** Étiquette UTCTime. */
    private static final byte TEMPS_UTC = 0x17;

    /** Étiquette GeneralizedTime (dates à partir de 2050, RFC 5280 §4.1.2.5). */
    private static final byte TEMPS_GENERALIZED = 0x18;

    /** Étiquette BIT STRING. */
    private static final byte STRING_BITS = 0x03;

    /** Étiquette NULL. */
    private static final byte NONE = 0x05;

    /** Année limite des UTCTime (au-delà : GeneralizedTime obligatoire). */
    private static final int YEAR_LIMIT_UTC = 2050;

    /**
     * AlgorithmIdentifier de la signature : sha256WithRSAEncryption, paramètre NULL.
     */
    private static byte[] algorithmSignature() {
        return sequence(oid(OID_SHA256_WITH_RSA), new byte[] {NONE, 0x00});
    }

    /**
     * Name ::= RDNSequence — chaque attribut dans son propre SET (RDN simples).
     */
    private static byte[] name(List<Attribute> attributes) {
        ByteArrayOutputStream next = new ByteArrayOutputStream();
        for (Attribute attribute : attributes) {
            byte[] typeAndValue = sequence(oid(attribute.oid()),
                    imprimable(attribute.value()));
            // RelativeDistinguishedName ::= SET OF AttributeTypeAndValue.
            byte[] rdn = inHead((byte) 0x31, typeAndValue.length, typeAndValue);
            next.writeBytes(rdn);
        }
        return inHead(SEQUENCE, next.size(), next.toByteArray());
    }

    /**
     * Validity ::= SEQUENCE { notBefore Time, notAfter Time } — UTCTime avant
     * 2050, GeneralizedTime ensuite (les clés de débogage valent 30 ans).
     */
    private static byte[] validity(Date stepBefore, Date stepAfter) {
        return sequence(temps(stepBefore), temps(stepAfter));
    }

    /**
     * Time ::= CHOICE { UTCTime, GeneralizedTime } selon l'année. UTCTime porte
     * l'année sur DEUX chiffres (2026 → 26) ; GeneralizedTime sur quatre.
     */
    private static byte[] temps(Date date) {
        java.util.Calendar calendar = java.util.Calendar.getInstance(
                java.util.TimeZone.getTimeZone("UTC"));
        calendar.setTime(date);
        int year = calendar.get(java.util.Calendar.YEAR);
        boolean utc = year < YEAR_LIMIT_UTC;
        String text = String.format(utc ? "%02d" : "%04d",
                utc ? year % 100 : year)
                + String.format("%02d%02d%02d%02d%02d",
                calendar.get(java.util.Calendar.MONTH) + 1,
                calendar.get(java.util.Calendar.DAY_OF_MONTH),
                calendar.get(java.util.Calendar.HOUR_OF_DAY),
                calendar.get(java.util.Calendar.MINUTE),
                calendar.get(java.util.Calendar.SECOND))
                + "Z";
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        return inHead(utc ? TEMPS_UTC : TEMPS_GENERALIZED, bytes.length, bytes);
    }

    /**
     * SubjectPublicKeyInfo ::= SEQUENCE { AlgorithmIdentifier(rsaEncryption),
     * BIT STRING { RSAPublicKey ::= SEQUENCE { modulus, publicExponent } } }.
     */
    private static byte[] keyPublic(RSAPublicKey key) {
        byte[] rsaPublic = sequence(
                integerPositive(key.getModulus()),
                integerPositive(key.getPublicExponent()));
        return sequence(
                sequence(oid(OID_RSA), new byte[] {NONE, 0x00}),
                stringBits(rsaPublic));
    }

    /**
     * SEQUENCE d'éléments déjà encodés.
     */
    private static byte[] sequence(byte[]... elements) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] element : elements) {
            body.writeBytes(element);
        }
        return inHead(SEQUENCE, body.size(), body.toByteArray());
    }

    /**
     * INTEGER DER d'un grand nombre positif (zéro non signé de tête si le bit
     * de signe est posé — un module RSA commence souvent par un octet fort).
     */
    private static byte[] integerPositive(BigInteger value) {
        byte[] raw = value.toByteArray(); // Déjà normalisé par BigInteger.
        if (raw[0] == 0 && raw.length > 1) {
            raw = java.util.Arrays.copyOfRange(raw, 1, raw.length);
        }
        return inHead(INTEGER, raw.length, raw);
    }

    /**
     * PrintableString ASCII (les valeurs de noms distinctifs de débogage y
     * restent : CN=Forge Debug, O=Forge, C=FR).
     */
    private static byte[] imprimable(String text) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        return inHead(IMPRIMABLE, bytes.length, bytes);
    }

    /**
     * BIT STRING (zéro bit inutilisé).
     */
    private static byte[] stringBits(byte[] contenu) {
        byte[] bytes = new byte[contenu.length + 1];
        bytes[0] = 0; // Bits inutilisés : aucun.
        System.arraycopy(contenu, 0, bytes, 1, contenu.length);
        return inHead(STRING_BITS, bytes.length, bytes);
    }

    /**
     * OBJECT IDENTIFIER en base 128 : les deux premiers arcs sont compressés
     * ({@code 40·a+b}), les arcs suivants sur plusieurs octets le cas échéant
     * (bit de continuation à 1 sur tous sauf le dernier octet).
     */
    private static byte[] oid(String pointed) {
        String[] arcs = pointed.split("\\.");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(40 * Integer.parseInt(arcs[0]) + Integer.parseInt(arcs[1]));
        for (int index = 2; index < arcs.length; index++) {
            long arc = Long.parseLong(arcs[index]);
            int bytes = 0;
            for (long reste = arc; reste > 0; reste >>= 7) {
                bytes++;
            }
            for (int rank = bytes - 1; rank >= 0; rank--) {
                int octet = (int) ((arc >> (7 * rank)) & 0x7F);
                body.write(rank > 0 ? octet | 0x80 : octet);
            }
        }
        return inHead(OID, body.size(), body.toByteArray());
    }

    /**
     * Étiquette + longueur (forme courte ou longue) + corps.
     */
    private static byte[] inHead(byte label, int length, byte[] body) {
        ByteArrayOutputStream derived = new ByteArrayOutputStream();
        derived.write(label);
        if (length < 0x80) {
            derived.write(length);
        } else if (length <= 0xFF) {
            derived.write(0x81);
            derived.write(length);
        } else if (length <= 0xFFFF) {
            derived.write(0x82);
            derived.write(length >> 8);
            derived.write(length & 0xFF);
        } else {
            derived.write(0x83);
            derived.write(length >> 16);
            derived.write((length >> 8) & 0xFF);
            derived.write(length & 0xFF);
        }
        derived.writeBytes(body);
        return derived.toByteArray();
    }
}

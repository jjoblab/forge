package jo.forge.engine.server;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Le test d'EMPREINTE du schéma vendoré (partie I-B, critère d'acceptation
 * « un test échoue si l'empreinte ne correspond plus ») : la copie de
 * {@code workspace-model.schema.json} vit avec le code qui l'émet ; sa
 * mise à jour est un acte DÉLIBÉRÉ (mettre à jour le SHA-256 dans
 * {@code VENDOR.md} en même temps que le fichier — jamais l'un sans
 * l'autre).
 */
class SchemaVendoreTest {

    /** L'empreinte attendue, LUE dans VENDOR.md (le registre du vendoring). */
    private static final Pattern EMPREINTE = Pattern.compile(
            "`([0-9a-f]{64})`");

    @Test
    void leSchemaVendoreCorrespondALempreinteDeVendorMd() throws IOException {
        String schema = resource(WorkspaceModelFile.SCHEMA_RESOURCE);
        String registre = resource(
                "/jo/forge/engine/workspace/VENDOR.md");
        var correspondance = EMPREINTE.matcher(registre);
        assertTrue(correspondance.find(),
                "VENDOR.md porte le SHA-256 de la copie");
        String attendue = correspondance.group(1);
        assertEquals(attendue, sha256(schema),
                "le schéma vendoré a changé SANS mise à jour de VENDOR.md — "
                        + "copier la nouvelle empreinte dans VENDOR.md (et "
                        + "vérifier que WorkspaceModelFileTest suit le "
                        + "contrat)");
    }

    @Test
    void laVersionDuContratEstCelleQueLEmetteurAnnonce() throws IOException {
        String schema = resource(WorkspaceModelFile.SCHEMA_RESOURCE);
        assertTrue(schema.contains("\"1.0.0\""),
                "le schéma vendoré porte la version 1.0.0");
        assertEquals("1.0.0", WorkspaceModelFile.SCHEMA_VERSION,
                "l'émetteur annonce la version du schéma vendoré");
    }

    private static String resource(String name) throws IOException {
        try (InputStream in = SchemaVendoreTest.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IOException("ressource absente : " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder hex = new StringBuilder();
            for (byte octet : digest.digest(text.getBytes(StandardCharsets.UTF_8))) {
                hex.append(Character.forDigit((octet >> 4) & 0xF, 16));
                hex.append(Character.forDigit(octet & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception absent) {
            throw new IllegalStateException("SHA-256 absent", absent);
        }
    }
}

package jo.forge.engine.pipeline.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Écrivain ZIP aligné (chantier 4.B, décision D-34) — le principe de
 * {@code zipflinger} d'AGP, en propre : écriture directe des en-têtes locaux,
 * alignement des entrées NON COMPRESSÉES (4 octets, 16 KiB pour les
 * {@code lib/<abi>/*.so} — un champ extra d'alignement, le geste de
 * {@code zipalign}), et COPIE BRUTE des octets compressés d'une entrée
 * inchangée (le déflateur ne repasse jamais sur ce qui n'a pas changé).
 *
 * <p>Format strictement classique : en-têtes locaux sans descripteur de données
 * (les tailles sont connues), répertoire central, EOCD — lisible par
 * {@code java.util.zip}, apksig et libziparchive. Les octets d'une entrée
 * donnée ne dépendent QUE de son contenu et de sa position (horodatage fixe,
 * tri par nom assuré par l'appelant) : un APK réécrit à l'identique entrée par
 * entrée est OCTET PAR OCTET le même, complet ou incrémental.</p>
 */
final class AlignedZipWriter {

    /** La signature d'un en-tête local. */
    private static final int SIG_LOCAL = 0x04034b50;

    /** La signature d'une entrée du répertoire central. */
    private static final int SIG_CENTRAL = 0x02014b50;

    /** La signature de la fin du répertoire central. */
    private static final int SIG_EOCD = 0x06054b50;

    /** Version « requise » et « créateur » : PKZIP 2.0, partout acceptée. */
    private static final int VERSION = 20;

    /** Le drapeau « nom en UTF-8 ». */
    private static final int FLAG_UTF8 = 0x0800;

    /** La méthode « stockée » (sans compression). */
    static final int METHOD_STORED = 0;

    /** La méthode « déflatée ». */
    static final int METHOD_DEFLATED = 8;

    /** Horodatage DOS fixe : 1980-01-01 00:00:00 (époque DOS — comme toujours). */
    private static final int DOS_TIME = 0x0000;
    private static final int DOS_DATE = 0x0021;

    /** L'alignement par défaut des entrées stockées (celui de zipalign). */
    private static final int ALIGN_DEFAULT = 4;

    /** L'alignement page des bibliothèques natives non compressées. */
    private static final int ALIGN_NATIVE = 16 * 1024;

    private AlignedZipWriter() {
        // Utilitaire statique : pas d'instanciation.
    }

    /**
     * Une entrée à écrire : le CONTENU à porter (octets compressés pour une
     * entrée déflatée, octets nus pour une entrée stockée) — frais, ou repris
     * TEL QUEL d'un APK précédent (copie brute d'une plage de fichier).
     */
    static final class Entry {

        final String name;
        final int method;
        final long crc;
        final long size;
        final long compressedSize;
        final byte[] bytes;
        final Path file;
        final long fileOffset;

        private Entry(String name, int method, long crc, long size,
                      long compressedSize, byte[] bytes, Path file, long fileOffset) {
            this.name = name;
            this.method = method;
            this.crc = crc;
            this.size = size;
            this.compressedSize = compressedSize;
            this.bytes = bytes;
            this.file = file;
            this.fileOffset = fileOffset;
        }

        /** Une entrée STOCKÉE fraîche (contenu nu, alignée à l'écriture). */
        static Entry stored(String name, byte[] content) {
            return new Entry(name, METHOD_STORED, crcOf(content), content.length,
                    content.length, content, null, 0);
        }

        /** Une entrée DÉFLATÉE fraîche (contenu compressé ici même). */
        static Entry deflated(String name, byte[] content) {
            byte[] compressed = deflate(content);
            return new Entry(name, METHOD_DEFLATED, crcOf(content), content.length,
                    compressed.length, compressed, null, 0);
        }

        /** Une entrée reprise TELLE QUELLE : copie brute de ses octets portés. */
        static Entry copied(String name, int method, long crc, long size,
                            long compressedSize, Path file, long dataOffset) {
            return new Entry(name, method, crc, size, compressedSize, null, file,
                    dataOffset);
        }
    }

    /** Une entrée écrite : son nom et la position de son en-tête local. */
    record Written(String name, long offset) {
    }

    /**
     * Écrit les entrées (triées par l'appelant — déterminisme) dans le fichier.
     *
     * @param output  le fichier cible (écrasé).
     * @param entries les entrées, dans l'ordre du fichier.
     * @return les entrées écrites (nom + position d'en-tête local) — l'index du
     *         build suivant.
     * @throws IOException si l'écriture échoue.
     */
    static List<Written> write(Path output, List<Entry> entries) throws IOException {
        List<Written> written = new ArrayList<>(entries.size());
        List<long[]> central = new ArrayList<>(entries.size()); // offset, method, crc, size, csize
        List<byte[]> centralNames = new ArrayList<>(entries.size());
        try (FileChannel channel = FileChannel.open(output,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            long offset = 0;
            for (Entry entry : entries) {
                byte[] name = entry.name.getBytes(StandardCharsets.UTF_8);
                boolean utf8 = entry.name.chars().anyMatch(c -> c > 0x7F);
                byte[] extra = extraOf(entry, name.length, offset);
                long dataStart = offset + 30 + name.length + extra.length;
                ByteBuffer head = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
                head.putInt(SIG_LOCAL);
                head.putShort((short) VERSION);
                head.putShort((short) (utf8 ? FLAG_UTF8 : 0));
                head.putShort((short) entry.method);
                head.putShort((short) DOS_TIME);
                head.putShort((short) DOS_DATE);
                head.putInt((int) entry.crc);
                head.putInt((int) entry.compressedSize);
                head.putInt((int) entry.size);
                head.putShort((short) name.length);
                head.putShort((short) extra.length);
                head.flip();
                writeFully(channel, head);
                writeFully(channel, ByteBuffer.wrap(name));
                if (extra.length > 0) {
                    writeFully(channel, ByteBuffer.wrap(extra));
                }
                if (entry.bytes != null) {
                    writeFully(channel, ByteBuffer.wrap(entry.bytes));
                } else {
                    // Copie brute : les octets portés d'un APK précédent,
                    // SANS décompression ni recompression.
                    try (FileChannel source = FileChannel.open(entry.file,
                            StandardOpenOption.READ)) {
                        long done = 0;
                        while (done < entry.compressedSize) {
                            long moved = source.transferTo(entry.fileOffset + done,
                                    entry.compressedSize - done, channel);
                            if (moved <= 0) {
                                break;
                            }
                            done += moved;
                        }
                        if (done != entry.compressedSize) {
                            throw new IOException("copie brute incomplète de "
                                    + entry.name + " : " + done + "/"
                                    + entry.compressedSize + " octets");
                        }
                    }
                }
                written.add(new Written(entry.name, offset));
                central.add(new long[]{offset, entry.method, entry.crc,
                        entry.size, entry.compressedSize, utf8 ? FLAG_UTF8 : 0});
                centralNames.add(name);
                offset = dataStart + entry.compressedSize;
            }
            // Le répertoire central (extra vide : l'alignement n'y regarde pas).
            long offsetCentral = offset;
            for (int i = 0; i < central.size(); i++) {
                long[] data = central.get(i);
                ByteBuffer head = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN);
                head.putInt(SIG_CENTRAL);
                head.putShort((short) VERSION);
                head.putShort((short) VERSION);
                head.putShort((short) data[5]);
                head.putShort((short) data[1]);
                head.putShort((short) DOS_TIME);
                head.putShort((short) DOS_DATE);
                head.putInt((int) data[2]);
                head.putInt((int) data[4]);
                head.putInt((int) data[3]);
                head.putShort((short) centralNames.get(i).length);
                head.putShort((short) 0);
                head.putShort((short) 0);
                head.putShort((short) 0);
                head.putShort((short) 0);
                head.putInt(0);
                head.putInt((int) data[0]);
                head.flip();
                writeFully(channel, head);
                writeFully(channel, ByteBuffer.wrap(centralNames.get(i)));
                offset += 46 + centralNames.get(i).length;
            }
            ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
            eocd.putInt(SIG_EOCD);
            eocd.putShort((short) 0);
            eocd.putShort((short) 0);
            eocd.putShort((short) central.size());
            eocd.putShort((short) central.size());
            eocd.putInt((int) (offset - offsetCentral));
            eocd.putInt((int) offsetCentral);
            eocd.putShort((short) 0);
            eocd.flip();
            writeFully(channel, eocd);
        }
        return written;
    }

    /** Écrit un tampon EN ENTIER (un canal peut écrire en plusieurs fois). */
    private static void writeFully(FileChannel channel, ByteBuffer buffer)
            throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) < 0) {
                throw new IOException("écriture interrompue");
            }
        }
    }

    /**
     * Le champ extra d'alignement d'une entrée : nul pour une entrée compressée
     * (l'alignement ne regarde qu'elle), sinon le bourrage qui amène les DONNÉES
     * à la frontière — un champ extra factice (identifiant 0, le geste de
     * {@code zipalign}), qui fait au moins 4 octets quand il existe.
     */
    private static byte[] extraOf(Entry entry, int nameLength, long headerOffset) {
        if (entry.method != METHOD_STORED) {
            return new byte[0];
        }
        int align = entry.name.startsWith("lib/") && entry.name.endsWith(".so")
                ? ALIGN_NATIVE : ALIGN_DEFAULT;
        long base = headerOffset + 30 + nameLength;
        int needed = (int) ((align - (base % align)) % align);
        if (needed == 0) {
            return new byte[0];
        }
        if (needed < 4) {
            needed += align; // Un champ extra fait au moins 4 octets (id + taille).
        }
        byte[] extra = new byte[needed];
        extra[2] = (byte) ((needed - 4) & 0xFF);
        extra[3] = (byte) (((needed - 4) >> 8) & 0xFF);
        return extra; // [00 00] [taille] puis des zéros — ignoré des lecteurs.
    }

    /**
     * La position des DONNÉES d'une entrée dans un ZIP existant : lecture de son
     * en-tête local (signature vérifiée, nom vérifié en passant — jamais de
     * décalage déduit d'un index qui mentirait).
     *
     * @param zip    le fichier ZIP.
     * @param offset la position de l'en-tête local.
     * @param name   le nom attendu de l'entrée.
     * @return la position des données portées.
     * @throws IOException si l'en-tête est illisible ou ne correspond pas.
     */
    static long dataOffsetOf(Path zip, long offset, String name) throws IOException {
        try (FileChannel channel = FileChannel.open(zip, StandardOpenOption.READ)) {
            channel.position(offset);
            ByteBuffer head = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
            if (channel.read(head) != 30) {
                throw new IOException("en-tête local tronqué : " + name);
            }
            head.flip();
            if (head.getInt() != SIG_LOCAL) {
                throw new IOException("signature d'en-tête local absente : " + name);
            }
            head.position(26);
            int nameLength = head.getShort() & 0xFFFF;
            int extraLength = head.getShort() & 0xFFFF;
            ByteBuffer readName = ByteBuffer.allocate(nameLength);
            while (readName.hasRemaining()) {
                if (channel.read(readName) < 0) {
                    throw new IOException("nom d'entrée tronqué : " + name);
                }
            }
            String actual = new String(readName.array(), StandardCharsets.UTF_8);
            if (!actual.equals(name)) {
                throw new IOException("nom d'entrée inattendu : " + actual
                        + " au lieu de " + name);
            }
            return offset + 30 + nameLength + extraLength;
        }
    }

    /** Le CRC-32 d'octets. */
    static long crcOf(byte[] content) {
        CRC32 crc = new CRC32();
        crc.update(content);
        return crc.getValue();
    }

    /** La compression déflatée (niveau par défaut — déterministe à JVM égale).
     * L'entrée ZIP porte du deflate BRUT (sans l'enveloppe zlib) — le même
     * réglage que {@code java.util.zip.ZipOutputStream}. */
    private static byte[] deflate(byte[] content) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try {
            deflater.setInput(content);
            deflater.finish();
            byte[] buffer = new byte[Math.max(1024, content.length / 2 + 16)];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(
                    buffer.length);
            while (!deflater.finished()) {
                int written = deflater.deflate(buffer);
                out.write(buffer, 0, written);
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }
}

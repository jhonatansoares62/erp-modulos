package br.com.erpkit.backup.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Properties;

/**
 * Cifra de arquivos de backup em repouso (AES-256-GCM). A chave (256 bits, Base64) mora FORA
 * do banco, num arquivo .properties em {@code C:\erpkit\config\<erp>\backup.properties}
 * (propriedade {@code backup.enc-key}, auto-gera no 1o uso).
 *
 * <p>Sem esse arquivo o backup cifrado e irrecuperavel — e ele nasce no computador do cliente,
 * que e justamente o que se perde num desastre. Quem resolve isso e o {@link ChaveLacrada}:
 * uma copia da chave vai pra nuvem de um jeito que so a chave de recuperacao abre.
 *
 * <p>Dois formatos em disco:
 * <ul>
 *   <li>{@code ODBK1}: [MAGIC(5) | IV(12) | ciphertext+tag], o arquivo inteiro num GCM so. E o
 *       do backup in-JVM dos ERPs, e continua sendo usado em arquivo pequeno pra eles seguirem
 *       lendo o que este modulo grava;
 *   <li>{@code ODBK2}: [MAGIC(5) | prefixo(8)] e uma sequencia de blocos [tamanho(4) |
 *       ciphertext+tag], de 1 MB. Existe porque o ODBK1 precisa do arquivo inteiro em memoria,
 *       tres vezes: o zip das fotos de um cliente nao cabe num servico com memoria limitada.
 *       O contador entra no IV e o ultimo bloco e marcado, entao bloco trocado de lugar ou
 *       arquivo cortado no meio nao passam por backup bom.
 * </ul>
 */
@Component
public class BackupCripto {

    private static final Logger log = LoggerFactory.getLogger(BackupCripto.class);

    private static final String TRANSFORMACAO = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int TAG_BYTES = TAG_BITS / 8;
    private static final byte[] MAGIC = {'O', 'D', 'B', 'K', '1'};
    private static final byte[] MAGIC_BLOCOS = {'O', 'D', 'B', 'K', '2'};
    private static final int PREFIXO_BYTES = 8;
    static final int BLOCO = 1 << 20;
    /** Ate aqui, o formato que os ERPs ja sabem ler. */
    static final long LIMITE_FORMATO_ANTIGO = 8L << 20;
    private static final String PROP_CHAVE = "backup.enc-key";

    private final String keyFilePath;
    private final SecureRandom rng = new SecureRandom();
    private volatile SecretKeySpec chave;

    public BackupCripto(
            @Value("${app.backup.enc-key-file:C:/erpkit/config/erpodonto/backup.properties}") String keyFilePath) {
        this.keyFilePath = keyFilePath;
    }

    /** Com uma chave ja conhecida, sem arquivo — e como a recuperacao abre o backup de um cliente. */
    public static BackupCripto comChave(byte[] chave) {
        BackupCripto c = new BackupCripto(null);
        c.chave = new SecretKeySpec(chave, "AES");
        return c;
    }

    public void cifrarArquivo(File entrada, File saida) throws IOException {
        try {
            if (entrada.length() <= LIMITE_FORMATO_ANTIGO) cifrarInteiro(entrada, saida);
            else cifrarEmBlocos(entrada, saida);
        } catch (GeneralSecurityException e) {
            throw new IOException("Falha ao cifrar backup: " + e.getMessage(), e);
        }
    }

    public void decifrarArquivo(File entrada, File saida) throws IOException {
        byte[] magic = new byte[MAGIC.length];
        try (InputStream in = new FileInputStream(entrada)) {
            if (in.readNBytes(magic, 0, magic.length) < magic.length) {
                throw new IOException("Arquivo nao e um backup cifrado valido (vazio ou cortado)");
            }
        }
        boolean terminou = false;
        try {
            if (Arrays.equals(magic, MAGIC)) decifrarInteiro(entrada, saida);
            else if (Arrays.equals(magic, MAGIC_BLOCOS)) decifrarEmBlocos(entrada, saida);
            else throw new IOException("Arquivo nao e um backup cifrado valido (magic ausente)");
            terminou = true;
        } catch (GeneralSecurityException e) {
            throw new IOException("Falha ao decifrar backup (chave errada ou arquivo corrompido?): " + e.getMessage(), e);
        } finally {
            // Metade de um banco com cara de banco inteiro e pior do que banco nenhum.
            if (!terminou && saida.exists()) saida.delete();
        }
    }

    // ------------------------------------------------------------------ arquivo inteiro (ODBK1)

    private void cifrarInteiro(File entrada, File saida) throws IOException, GeneralSecurityException {
        byte[] iv = new byte[IV_BYTES];
        rng.nextBytes(iv);
        Cipher cipher = Cipher.getInstance(TRANSFORMACAO);
        cipher.init(Cipher.ENCRYPT_MODE, chave(), new GCMParameterSpec(TAG_BITS, iv));
        byte[] ct = cipher.doFinal(Files.readAllBytes(entrada.toPath()));
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(saida))) {
            out.write(MAGIC);
            out.write(iv);
            out.write(ct);
        }
    }

    private void decifrarInteiro(File entrada, File saida) throws IOException, GeneralSecurityException {
        byte[] tudo = Files.readAllBytes(entrada.toPath());
        int off = MAGIC.length;
        if (tudo.length < off + IV_BYTES + TAG_BYTES) throw new IOException("Arquivo de backup cortado");
        Cipher cipher = Cipher.getInstance(TRANSFORMACAO);
        cipher.init(Cipher.DECRYPT_MODE, chave(), new GCMParameterSpec(TAG_BITS, tudo, off, IV_BYTES));
        Files.write(saida.toPath(), cipher.doFinal(tudo, off + IV_BYTES, tudo.length - off - IV_BYTES));
    }

    // ------------------------------------------------------------------ em blocos (ODBK2)

    private void cifrarEmBlocos(File entrada, File saida) throws IOException, GeneralSecurityException {
        byte[] prefixo = new byte[PREFIXO_BYTES];
        rng.nextBytes(prefixo);
        try (InputStream in = new BufferedInputStream(new FileInputStream(entrada));
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(saida)))) {
            out.write(MAGIC_BLOCOS);
            out.write(prefixo);
            byte[] atual = in.readNBytes(BLOCO);
            for (int n = 0; ; n++) {
                byte[] proximo = in.readNBytes(BLOCO);
                boolean ultimo = proximo.length == 0;
                byte[] ct = bloco(Cipher.ENCRYPT_MODE, prefixo, n, ultimo, atual);
                out.writeInt(ultimo ? -ct.length : ct.length);
                out.write(ct);
                if (ultimo) return;
                atual = proximo;
            }
        }
    }

    private void decifrarEmBlocos(File entrada, File saida) throws IOException, GeneralSecurityException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(entrada)));
             OutputStream out = new BufferedOutputStream(new FileOutputStream(saida))) {
            in.skipNBytes(MAGIC_BLOCOS.length);
            byte[] prefixo = in.readNBytes(PREFIXO_BYTES);
            for (int n = 0; ; n++) {
                int marca = in.readInt();
                boolean ultimo = marca < 0;
                int tamanho = Math.abs(marca);
                if (tamanho < TAG_BYTES || tamanho > BLOCO + TAG_BYTES) {
                    throw new IOException("Arquivo de backup corrompido (bloco " + n + ")");
                }
                byte[] ct = in.readNBytes(tamanho);
                if (ct.length < tamanho) throw new IOException("Arquivo de backup cortado (bloco " + n + ")");
                out.write(bloco(Cipher.DECRYPT_MODE, prefixo, n, ultimo, ct));
                if (ultimo) {
                    if (in.read() != -1) throw new IOException("Arquivo de backup com dados depois do fim");
                    return;
                }
            }
        } catch (EOFException e) {
            throw new IOException("Arquivo de backup cortado antes do fim", e);
        }
    }

    private byte[] bloco(int modo, byte[] prefixo, int numero, boolean ultimo, byte[] dados)
            throws IOException, GeneralSecurityException {
        byte[] iv = ByteBuffer.allocate(IV_BYTES).put(prefixo).putInt(numero).array();
        Cipher cipher = Cipher.getInstance(TRANSFORMACAO);
        cipher.init(modo, chave(), new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(new byte[]{(byte) (ultimo ? 1 : 0)});
        return cipher.doFinal(dados);
    }

    // ------------------------------------------------------------------ chave

    /** A chave crua — so pra lacrar uma copia (ver {@link ChaveLacrada}). */
    byte[] chaveCrua() throws IOException {
        return chave().getEncoded();
    }

    /** Doze letras que dizem QUAL e a chave sem dizer nada sobre ela. */
    public static String impressaoDigital(byte[] chave) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(chave);
            return HexFormat.of().formatHex(h, 0, 6);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Grava uma chave no mesmo formato que este modulo le — usado ao recuperar um cliente. */
    public static void gravarChave(File arquivo, byte[] chave) throws IOException {
        Properties props = new Properties();
        if (arquivo.exists()) {   // o arquivo pode ter outras propriedades do ERP
            try (InputStream in = new FileInputStream(arquivo)) {
                props.load(in);
            }
        }
        props.setProperty(PROP_CHAVE, Base64.getEncoder().encodeToString(chave));
        File pai = arquivo.getAbsoluteFile().getParentFile();
        if (pai != null) pai.mkdirs();
        try (OutputStream out = new FileOutputStream(arquivo)) {
            props.store(out, "Chave de cifra dos backups (AES-256-GCM).");
        }
    }

    /** A chave guardada num arquivo, ou null se nao houver. */
    public static byte[] lerChave(File arquivo) throws IOException {
        if (!arquivo.exists()) return null;
        Properties props = new Properties();
        try (InputStream in = new FileInputStream(arquivo)) {
            props.load(in);
        }
        String b64 = props.getProperty(PROP_CHAVE);
        return b64 == null || b64.isBlank() ? null : Base64.getDecoder().decode(b64.trim());
    }

    private SecretKeySpec chave() throws IOException {
        SecretKeySpec local = chave;
        if (local == null) {
            synchronized (this) {
                local = chave;
                if (local == null) {
                    chave = local = carregarOuGerar();
                }
            }
        }
        return local;
    }

    private SecretKeySpec carregarOuGerar() throws IOException {
        File f = new File(keyFilePath);
        byte[] existente = lerChave(f);
        if (existente != null) return new SecretKeySpec(existente, "AES");

        byte[] raw = new byte[32];
        rng.nextBytes(raw);
        gravarChave(f, raw);
        log.warn("Chave de backup gerada em {}. Sem ela os backups cifrados sao irrecuperaveis: "
                + "guarde uma copia fora da maquina, ou configure a chave de recuperacao.", keyFilePath);
        return new SecretKeySpec(raw, "AES");
    }
}

package br.com.erpkit.backup.service;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * Lacra a chave de backup de um cliente pra que so quem tem a chave de recuperacao abra.
 *
 * <p>O problema: os backups sobem cifrados pra nuvem com uma chave que so existe no computador
 * do cliente. Queimou o computador, os arquivos estao salvos e ninguem consegue abrir. Pedir
 * pro cliente guardar um arquivo {@code .properties} num lugar seguro nao e resposta: o cliente
 * e um viveirista, e o dia em que ele descobre que devia ter guardado e o dia em que perdeu.
 *
 * <p>A saida e um cadeado que qualquer um fecha e so um abre. O computador do cliente conhece a
 * metade publica: com ela fecha, mas nao abre — nem a dele, nem a de outro cliente que divide o
 * mesmo bucket. A metade privada fica fora de tudo isso, com a ERPKit.
 *
 * <p>X25519 + HKDF-SHA256 + AES-256-GCM, so com o que ja vem no Java (o runtime enxuto do
 * instalador tem {@code jdk.crypto.ec}). Formato: [EKS1 | n(1) | publica efemera(n) | IV(12) |
 * cifrado+tag].
 */
public final class ChaveLacrada {

    private static final byte[] MAGIC = "EKS1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONTEXTO = "erpkit-backup-chave-v1".getBytes(StandardCharsets.US_ASCII);
    private static final int IV_BYTES = 12;

    private ChaveLacrada() {
    }

    public static byte[] lacrar(byte[] segredo, String publicaBase64) throws IOException {
        try {
            PublicKey destino = publica(publicaBase64);
            KeyPair efemera = KeyPairGenerator.getInstance("X25519").generateKeyPair();
            byte[] efemeraPublica = efemera.getPublic().getEncoded();
            byte[] iv = new byte[IV_BYTES];
            new SecureRandom().nextBytes(iv);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,
                    chaveDerivada(efemera.getPrivate(), destino, efemeraPublica, destino.getEncoded()),
                    new GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(segredo);

            return ByteBuffer.allocate(MAGIC.length + 1 + efemeraPublica.length + iv.length + ct.length)
                    .put(MAGIC).put((byte) efemeraPublica.length).put(efemeraPublica).put(iv).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IOException("Falha ao lacrar a chave: " + e.getMessage(), e);
        }
    }

    public static byte[] abrir(byte[] lacrada, String privadaBase64, String publicaBase64) throws IOException {
        try {
            ByteBuffer b = ByteBuffer.wrap(lacrada);
            byte[] magic = new byte[MAGIC.length];
            b.get(magic);
            if (!Arrays.equals(magic, MAGIC)) throw new IOException("Nao e uma chave lacrada");
            byte[] efemeraPublica = new byte[b.get()];
            b.get(efemeraPublica);
            byte[] iv = new byte[IV_BYTES];
            b.get(iv);
            byte[] ct = new byte[b.remaining()];
            b.get(ct);

            KeyFactory kf = KeyFactory.getInstance("X25519");
            PrivateKey privada = kf.generatePrivate(new PKCS8EncodedKeySpec(decodificar(privadaBase64)));
            PublicKey efemera = kf.generatePublic(new X509EncodedKeySpec(efemeraPublica));
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,
                    chaveDerivada(privada, efemera, efemeraPublica, publica(publicaBase64).getEncoded()),
                    new GCMParameterSpec(128, iv));
            return cipher.doFinal(ct);
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("Nao abriu a chave lacrada (a chave de recuperacao e a certa?): " + e.getMessage(), e);
        }
    }

    /** Par novo: [0] privada (vai pro cofre), [1] publica (vai no instalador). */
    public static String[] novoPar() {
        try {
            KeyPair par = KeyPairGenerator.getInstance("X25519").generateKeyPair();
            Base64.Encoder b64 = Base64.getEncoder();
            return new String[]{b64.encodeToString(par.getPrivate().getEncoded()),
                    b64.encodeToString(par.getPublic().getEncoded())};
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static PublicKey publica(String base64) throws GeneralSecurityException {
        return KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(decodificar(base64)));
    }

    private static byte[] decodificar(String base64) {
        return Base64.getDecoder().decode(base64.trim());
    }

    /** HKDF-SHA256 (RFC 5869), uma rodada: 32 bytes bastam. */
    private static SecretKeySpec chaveDerivada(PrivateKey minha, PublicKey dele, byte[] efemera, byte[] destino)
            throws GeneralSecurityException {
        KeyAgreement acordo = KeyAgreement.getInstance("X25519");
        acordo.init(minha);
        acordo.doPhase(dele, true);
        byte[] compartilhado = acordo.generateSecret();

        byte[] prk = hmac(new byte[32], compartilhado);
        byte[] info = ByteBuffer.allocate(CONTEXTO.length + efemera.length + destino.length + 1)
                .put(CONTEXTO).put(efemera).put(destino).put((byte) 1).array();
        return new SecretKeySpec(hmac(prk, info), "AES");
    }

    private static byte[] hmac(byte[] chave, byte[] dados) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(chave, "HmacSHA256"));
        return mac.doFinal(dados);
    }
}

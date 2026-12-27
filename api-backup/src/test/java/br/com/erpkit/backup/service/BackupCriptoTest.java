package br.com.erpkit.backup.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cifra AES-256-GCM: round-trip, deteccao de adulteracao (tag GCM) e chave errada.
 * Portado do backup in-JVM do ERP — garante que a extracao preservou a seguranca em repouso.
 */
class BackupCriptoTest {

    @Test
    void cifraEDecifraRoundTrip(@TempDir Path tmp) throws IOException {
        BackupCripto cripto = new BackupCripto(tmp.resolve("backup.properties").toString());
        File plano = tmp.resolve("dump.bin").toFile();
        byte[] conteudo = "conteudo secreto do backup cao 12345".getBytes();
        Files.write(plano.toPath(), conteudo);

        File cifrado = tmp.resolve("dump.bin.enc").toFile();
        cripto.cifrarArquivo(plano, cifrado);
        assertTrue(cifrado.length() > 0);
        assertFalse(Arrays.equals(conteudo, Files.readAllBytes(cifrado.toPath())), "o .enc nao pode ser o texto em claro");

        File saida = tmp.resolve("dump.out").toFile();
        cripto.decifrarArquivo(cifrado, saida);
        assertArrayEquals(conteudo, Files.readAllBytes(saida.toPath()));
    }

    @Test
    void decifrarDetectaAdulteracao(@TempDir Path tmp) throws IOException {
        BackupCripto cripto = new BackupCripto(tmp.resolve("backup.properties").toString());
        File plano = tmp.resolve("d.bin").toFile();
        Files.write(plano.toPath(), "abcdefghijklmnop".getBytes());
        File cifrado = tmp.resolve("d.enc").toFile();
        cripto.cifrarArquivo(plano, cifrado);

        // Vira 1 bit do ultimo byte (tag GCM) — a verificacao no doFinal deve falhar.
        byte[] bytes = Files.readAllBytes(cifrado.toPath());
        bytes[bytes.length - 1] ^= 0x01;
        Files.write(cifrado.toPath(), bytes);

        File saida = tmp.resolve("d.out").toFile();
        assertThrows(IOException.class, () -> cripto.decifrarArquivo(cifrado, saida));
    }

    @Test
    void decifrarComChaveErradaFalha(@TempDir Path tmp) throws IOException {
        BackupCripto c1 = new BackupCripto(tmp.resolve("k1.properties").toString());
        File plano = tmp.resolve("p.bin").toFile();
        Files.write(plano.toPath(), "segredo".getBytes());
        File cifrado = tmp.resolve("p.enc").toFile();
        c1.cifrarArquivo(plano, cifrado);

        // Outra instancia com outro arquivo de chave = chave diferente (auto-gerada).
        BackupCripto c2 = new BackupCripto(tmp.resolve("k2.properties").toString());
        File saida = tmp.resolve("p.out").toFile();
        assertThrows(IOException.class, () -> c2.decifrarArquivo(cifrado, saida));
    }

    /** O pacote de fotos: grande demais pra caber na memoria de um servico enxuto. */
    @Test
    void arquivoGrandeVaiEmBlocosEVoltaIgual(@TempDir Path tmp) throws IOException {
        BackupCripto cripto = new BackupCripto(tmp.resolve("k.properties").toString());
        int limite = (int) BackupCripto.LIMITE_FORMATO_ANTIGO;
        // Em volta das bordas de bloco e onde um erro de contagem se esconde.
        for (int tamanho : new int[]{limite + 1, limite + BackupCripto.BLOCO - 1, limite + BackupCripto.BLOCO,
                limite + BackupCripto.BLOCO + 1}) {
            File plano = gravar(tmp, tamanho);
            File cifrado = tmp.resolve("g.enc").toFile();
            cripto.cifrarArquivo(plano, cifrado);
            assertEquals("ODBK2", inicio(cifrado));

            File saida = tmp.resolve("g.out").toFile();
            cripto.decifrarArquivo(cifrado, saida);
            assertEquals(-1, Files.mismatch(plano.toPath(), saida.toPath()), "tamanho " + tamanho);
        }
    }

    @Test
    void arquivoPequenoContinuaNoFormatoQueOsErpsLeem(@TempDir Path tmp) throws IOException {
        BackupCripto cripto = new BackupCripto(tmp.resolve("k.properties").toString());
        File cifrado = tmp.resolve("p.enc").toFile();
        cripto.cifrarArquivo(gravar(tmp, 1000), cifrado);
        assertEquals("ODBK1", inicio(cifrado));
    }

    @Test
    void blocosCortadosOuTrocadosNaoPassamPorBackupBom(@TempDir Path tmp) throws IOException {
        BackupCripto cripto = new BackupCripto(tmp.resolve("k.properties").toString());
        int bloco = BackupCripto.BLOCO;
        File cifrado = tmp.resolve("g.enc").toFile();
        cripto.cifrarArquivo(gravar(tmp, 10 * bloco), cifrado);
        byte[] bom = Files.readAllBytes(cifrado.toPath());
        int cabecalho = 5 + 8, quadro = 4 + bloco + 16;

        // Parou no meio do envio, bem no fim de um bloco: cada pedaco e valido, falta o resto.
        byte[] cortado = Arrays.copyOf(bom, cabecalho + 3 * quadro);
        // Dois blocos trocados de lugar.
        byte[] trocado = bom.clone();
        System.arraycopy(bom, cabecalho, trocado, cabecalho + quadro, quadro);
        System.arraycopy(bom, cabecalho + quadro, trocado, cabecalho, quadro);
        // Sobra depois do ultimo.
        byte[] sobrando = Arrays.copyOf(bom, bom.length + 1);

        File saida = tmp.resolve("g.out").toFile();
        for (byte[] ruim : new byte[][]{cortado, trocado, sobrando}) {
            Files.write(cifrado.toPath(), ruim);
            assertThrows(IOException.class, () -> cripto.decifrarArquivo(cifrado, saida));
            assertFalse(saida.exists(), "metade de um banco com cara de banco inteiro");
        }
    }

    private static File gravar(Path tmp, int tamanho) throws IOException {
        byte[] b = new byte[tamanho];
        new java.util.Random(tamanho).nextBytes(b);
        Path p = tmp.resolve("plano.bin");
        Files.write(p, b);
        return p.toFile();
    }

    private static String inicio(File f) throws IOException {
        try (var in = Files.newInputStream(f.toPath())) {
            return new String(in.readNBytes(5));
        }
    }
}

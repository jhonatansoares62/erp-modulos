package br.com.erpkit.backup.recuperacao;

import br.com.erpkit.backup.service.BackupCripto;
import br.com.erpkit.backup.service.BackupOffsiteConfig;
import br.com.erpkit.backup.service.ChaveLacrada;
import br.com.erpkit.backup.service.R2Client;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * O dia em que o computador do cliente se perde, ensaiado.
 *
 * <p>O teste so usa o que sobra nesse dia: o que esta na nuvem e a chave de recuperacao. O
 * arquivo de chave do cliente existe pra gravar os backups e some antes de recuperar — se um
 * dia algo voltar a depender dele, e aqui que aparece, e nao na frente do cliente.
 */
class RecuperarClienteTest {

    private static final String LICENCA = "11111111-2222-3333-4444-555555555555";

    @TempDir Path tmp;
    private final Map<String, byte[]> nuvem = new ConcurrentSkipListMap<>();
    private HttpServer servidor;
    private R2Client r2;
    private String[] par;

    @BeforeEach
    void subirNuvemDeMentira() throws IOException {
        servidor = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        servidor.createContext("/", this::responder);
        servidor.start();
        Path cred = tmp.resolve("offsite.properties");
        Files.writeString(cred, """
                r2.endpoint=http://127.0.0.1:%d
                r2.bucket=balde
                r2.access-key-id=teste
                r2.secret-access-key=teste
                """.formatted(servidor.getAddress().getPort()));
        r2 = new R2Client(new BackupOffsiteConfig(true, cred.toString()));
        par = ChaveLacrada.novoPar();
    }

    @AfterEach
    void derrubar() {
        servidor.stop(0);
    }

    @Test
    void recupera_banco_e_fotos_so_com_a_nuvem_e_a_chave_de_recuperacao() throws Exception {
        byte[] banco = aleatorio(200_000);
        byte[] foto = aleatorio(50_000);
        clienteFazBackup("computador-1", "20261201_020000", aleatorio(10), Map.of("storage/2026/velha.jpg", aleatorio(5)));
        clienteFazBackup("computador-1", "20261226_020000", banco, Map.of("storage/2026/ipe.jpg", foto));

        Path saida = tmp.resolve("recuperado");
        String log = recuperar(saida, par[0] + "." + par[1], "99999999");

        assertArrayEquals(banco, Files.readAllBytes(saida.resolve("bancos/db_erp.dump")), log);
        assertArrayEquals(foto, Files.readAllBytes(saida.resolve("arquivos/storage/2026/ipe.jpg")));
        assertTrue(Files.exists(saida.resolve("chave/backup.properties")),
                "a instalacao nova precisa da mesma chave pra continuar lendo os backups antigos");
    }

    @Test
    void da_pra_voltar_a_um_dia_anterior() throws Exception {
        // Nem todo desastre e fogo: apagaram o cadastro inteiro na quarta e perceberam na sexta.
        byte[] deTerca = aleatorio(100);
        clienteFazBackup("computador-1", "20261222_020000", deTerca, Map.of("storage/a.jpg", aleatorio(5)));
        clienteFazBackup("computador-1", "20261225_020000", aleatorio(100), Map.of("storage/a.jpg", aleatorio(5)));

        Path saida = tmp.resolve("recuperado");
        recuperar(saida, par[0] + "." + par[1], "20261222");

        assertArrayEquals(deTerca, Files.readAllBytes(saida.resolve("bancos/db_erp.dump")));
    }

    @Test
    void cliente_que_ja_trocou_de_computador_tem_mais_de_uma_chave() throws Exception {
        clienteFazBackup("computador-velho", "20260101_020000", aleatorio(10), Map.of("storage/a.jpg", aleatorio(5)));
        byte[] atual = aleatorio(300);
        clienteFazBackup("computador-novo", "20261226_020000", atual, Map.of("storage/a.jpg", aleatorio(5)));

        Path saida = tmp.resolve("recuperado");
        recuperar(saida, par[0] + "." + par[1], "99999999");

        assertArrayEquals(atual, Files.readAllBytes(saida.resolve("bancos/db_erp.dump")));
    }

    @Test
    void chave_de_recuperacao_errada_diz_isso() throws Exception {
        clienteFazBackup("computador-1", "20261226_020000", aleatorio(10), Map.of("storage/a.jpg", aleatorio(5)));
        String[] outra = ChaveLacrada.novoPar();

        IOException e = assertThrows(IOException.class,
                () -> recuperar(tmp.resolve("r"), outra[0] + "." + outra[1], "99999999"));
        assertTrue(e.getMessage().contains("chave de recuperacao"), e.getMessage());
    }

    @Test
    void licenca_sem_nada_na_nuvem_diz_isso() {
        IOException e = assertThrows(IOException.class,
                () -> recuperar(tmp.resolve("r"), par[0] + "." + par[1], "99999999"));
        assertTrue(e.getMessage().contains("nao ha nada na nuvem"), e.getMessage());
    }

    @Test
    void pacote_com_nome_malicioso_nao_escreve_fora_da_pasta() throws Exception {
        Path zip = tmp.resolve("ruim.zip");
        zipar(zip, Map.of("../fora.txt", new byte[]{1}));
        assertThrows(IOException.class, () -> RecuperarCliente.extrair(zip, tmp.resolve("dentro")));
    }

    @Test
    void le_os_enderecos_do_xml_do_servico() throws Exception {
        Path xml = tmp.resolve("erp-backup.xml");
        Files.writeString(xml, """
                <service>
                  <!-- <env name="BACKUP_TARGET_PORT" value="1"/> comentado nao vale -->
                  <env name="BACKUP_TARGET_PORT" value="5434"/>
                  <env name="BACKUP_FILE_DIRS" value="%BASE%\\..\\storage"/>
                </service>
                """);
        Map<String, String> env = RecuperarCliente.lerServico(xml);
        assertEquals("5434", env.get("BACKUP_TARGET_PORT"));
        assertEquals(tmp.toAbsolutePath() + "\\..\\storage", env.get("BACKUP_FILE_DIRS"));
    }

    // ------------------------------------------------------------------ o cliente, antes

    private void clienteFazBackup(String computador, String quando, byte[] banco, Map<String, byte[]> fotos) throws Exception {
        Path arquivoDaChave = tmp.resolve(computador + ".properties");
        BackupCripto cripto = new BackupCripto(arquivoDaChave.toString());
        Path plano = tmp.resolve("plano");

        Files.write(plano, banco);
        enviar(cripto, plano, "db_erp_" + quando + ".dump.enc");
        zipar(plano, fotos);
        enviar(cripto, plano, "arquivos_" + quando + ".zip.enc");

        byte[] chave = BackupCripto.lerChave(arquivoDaChave.toFile());
        r2.putBytes(LICENCA + "/chave-" + BackupCripto.impressaoDigital(chave) + ".lacrada",
                ChaveLacrada.lacrar(chave, par[1]), "application/octet-stream");
    }

    private void enviar(BackupCripto cripto, Path plano, String nome) throws Exception {
        Path cifrado = tmp.resolve(nome);
        cripto.cifrarArquivo(plano.toFile(), cifrado.toFile());
        assertEquals(200, r2.putObject(LICENCA + "/" + nome, cifrado.toFile(), "application/octet-stream"));
        Files.delete(cifrado);
    }

    private String recuperar(Path saida, String chave, String ate) throws Exception {
        // O computador se foi, e a chave dele junto.
        try (var s = Files.list(tmp)) {
            for (Path p : s.filter(f -> f.getFileName().toString().startsWith("computador")).toList()) Files.delete(p);
        }
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        new RecuperarCliente(r2, LICENCA, saida, new PrintStream(log, true, StandardCharsets.UTF_8)).baixar(chave, ate);
        return log.toString(StandardCharsets.UTF_8);
    }

    private static void zipar(Path zip, Map<String, byte[]> arquivos) throws IOException {
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var e : new TreeMap<>(arquivos).entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
    }

    private static byte[] aleatorio(int n) {
        byte[] b = new byte[n];
        new Random().nextBytes(b);
        return b;
    }

    // ------------------------------------------------------------------ S3 minimo, com paginacao

    private void responder(HttpExchange t) throws IOException {
        String caminho = t.getRequestURI().getPath();
        String chave = caminho.replaceFirst("^/balde/?", "");
        byte[] corpo = new byte[0];
        int status = 200;
        if (t.getRequestHeaders().getFirst("Authorization") == null) {
            status = 403;
        } else if (t.getRequestMethod().equals("PUT")) {
            nuvem.put(chave, t.getRequestBody().readAllBytes());
        } else if (chave.isEmpty()) {
            corpo = listar(t.getRequestURI().getRawQuery()).getBytes(StandardCharsets.UTF_8);
        } else if (nuvem.containsKey(chave)) {
            corpo = nuvem.get(chave);
        } else {
            status = 404;
        }
        t.sendResponseHeaders(status, corpo.length == 0 ? -1 : corpo.length);
        if (corpo.length > 0) t.getResponseBody().write(corpo);
        t.close();
    }

    private String listar(String query) {
        Map<String, String> q = new TreeMap<>();
        for (String par : query.split("&")) {
            String[] kv = par.split("=", 2);
            q.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
        }
        List<String> todas = nuvem.keySet().stream().filter(k -> k.startsWith(q.get("prefix"))).toList();
        int de = Integer.parseInt(q.getOrDefault("continuation-token", "0"));
        int ate = Math.min(de + 2, todas.size());   // paginas de 2, pra paginacao ser exercitada
        StringBuilder xml = new StringBuilder("<ListBucketResult>");
        for (String k : todas.subList(de, ate)) {
            xml.append("<Contents><Key>").append(k).append("</Key><Size>").append(nuvem.get(k).length).append("</Size></Contents>");
        }
        xml.append("<IsTruncated>").append(ate < todas.size()).append("</IsTruncated>");
        if (ate < todas.size()) xml.append("<NextContinuationToken>").append(ate).append("</NextContinuationToken>");
        return xml.append("</ListBucketResult>").toString();
    }
}

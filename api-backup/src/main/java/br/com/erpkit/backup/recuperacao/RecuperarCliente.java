package br.com.erpkit.backup.recuperacao;

import br.com.erpkit.backup.service.BackupCripto;
import br.com.erpkit.backup.service.BackupOffsiteConfig;
import br.com.erpkit.backup.service.ChaveLacrada;
import br.com.erpkit.backup.service.R2Client;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Traz da nuvem os dados de um cliente que perdeu o computador.
 *
 * <p>Roda sem subir o servico, na maquina de quem da suporte ou direto no computador novo:
 *
 * <pre>
 *   java -jar api-backup.jar recuperar --licenca CHAVE --credenciais backup-offsite.properties --para C:\recuperado
 *   java -jar api-backup.jar recuperar --licenca CHAVE --para C:\recuperado --restaurar "C:\...\service\erp-backup.xml"
 *   java -jar api-backup.jar gerar-par par.json
 * </pre>
 *
 * <p>A primeira forma so baixa e abre: sai um {@code .dump} por banco, a pasta de fotos e a
 * chave de cifra do cliente. A segunda tambem poe tudo no lugar, numa instalacao nova — os
 * enderecos e a senha do banco saem do XML do servico de backup que o instalador gravou.
 *
 * <p>A chave de recuperacao vem de {@code ERPKIT_CHAVE_RECUPERACAO}, e nao de um argumento:
 * argumento fica no historico do terminal e na lista de processos.
 */
public final class RecuperarCliente {

    static final String VARIAVEL_DA_CHAVE = "ERPKIT_CHAVE_RECUPERACAO";
    /** db_erp_mudas_20261226_020000.dump.enc, arquivos_20261226_020003.zip.enc */
    private static final Pattern NOME = Pattern.compile("^(.+)_(\\d{8}_\\d{6})\\.(dump|zip)(\\.enc)?$");

    private final R2Client nuvem;
    private final String licenca;
    private final Path destino;
    private final PrintStream out;

    RecuperarCliente(R2Client nuvem, String licenca, Path destino, PrintStream out) {
        this.nuvem = nuvem;
        this.licenca = licenca;
        this.destino = destino;
        this.out = out;
    }

    /** @return codigo de saida do processo */
    public static int executar(String[] args, PrintStream out) {
        try {
            if (args[0].equals("gerar-par")) return gerarPar(Path.of(args[1]), out);

            Map<String, String> op = new HashMap<>();
            for (int i = 1; i + 1 < args.length; i += 2) op.put(args[i].replaceFirst("^--", ""), args[i + 1]);
            Path xml = op.containsKey("restaurar") ? Path.of(op.get("restaurar")) : null;
            Map<String, String> servico = xml == null ? Map.of() : lerServico(xml);
            String credenciais = op.getOrDefault("credenciais", servico.get("BACKUP_OFFSITE_CONFIG_FILE"));
            if (!op.containsKey("licenca") || !op.containsKey("para") || credenciais == null) {
                out.println("Uso: recuperar --licenca CHAVE --para PASTA [--credenciais ARQUIVO] [--ate AAAAMMDD] "
                        + "[--restaurar XML-DO-SERVICO-DE-BACKUP]");
                return 2;
            }

            R2Client nuvem = new R2Client(new BackupOffsiteConfig(true, credenciais));
            RecuperarCliente r = new RecuperarCliente(nuvem, op.get("licenca"), Path.of(op.get("para")), out);
            r.baixar(System.getenv(VARIAVEL_DA_CHAVE), op.getOrDefault("ate", "99999999"));
            if (xml != null) r.restaurar(servico);
            return 0;
        } catch (Exception e) {
            out.println("NAO DEU CERTO: " + e.getMessage());
            return 1;
        }
    }

    private static int gerarPar(Path arquivo, PrintStream out) throws IOException {
        String[] par = ChaveLacrada.novoPar();
        Files.writeString(arquivo, "{\"recuperacao\":\"" + par[0] + "." + par[1] + "\"}");
        out.println("chave publica (vai no instalador): " + par[1]);
        out.println("o par completo esta em " + arquivo + " — leve pro cofre e apague o arquivo");
        return 0;
    }

    // ------------------------------------------------------------------ baixar e abrir

    void baixar(String chaveDeRecuperacao, String ate) throws IOException, InterruptedException {
        List<R2Client.Objeto> tudo = nuvem.listar(licenca + "/");
        if (tudo.isEmpty()) throw new IOException("nao ha nada na nuvem para a licenca " + licenca);
        Files.createDirectories(destino);

        // De cada banco, o mais novo (o nome termina na data, entao a ordem alfabetica serve).
        Map<String, R2Client.Objeto> maisNovos = new TreeMap<>();
        for (R2Client.Objeto o : tudo) {
            Matcher m = NOME.matcher(o.nome());
            if (!m.matches() || m.group(2).substring(0, 8).compareTo(ate) > 0) continue;
            maisNovos.merge(m.group(1), o, (a, b) -> a.nome().compareTo(b.nome()) >= 0 ? a : b);
        }
        if (maisNovos.isEmpty()) throw new IOException("ha arquivos na nuvem, mas nenhum backup");

        List<byte[]> chaves = abrirChaves(tudo, chaveDeRecuperacao);
        for (var e : maisNovos.entrySet()) {
            R2Client.Objeto o = e.getValue();
            Path cru = destino.resolve("baixado").resolve(o.nome());
            Files.createDirectories(cru.getParent());
            nuvem.baixar(o.chave(), cru.toFile());
            boolean fotos = o.nome().contains(".zip");
            Path aberto = destino.resolve(fotos ? "arquivos.zip" : "bancos/" + e.getKey() + ".dump");
            Files.createDirectories(aberto.getParent());
            if (o.nome().endsWith(".enc")) abrir(cru, aberto, chaves);
            else Files.copy(cru, aberto, StandardCopyOption.REPLACE_EXISTING);
            if (fotos) {
                int n = extrair(aberto, destino.resolve("arquivos"));
                Files.delete(aberto);
                out.println("  " + o.nome() + " -> " + n + " arquivo(s)");
            } else {
                out.println("  " + o.nome() + " -> " + destino.relativize(aberto));
            }
        }
        out.println("recuperado em " + destino.toAbsolutePath());
    }

    private List<byte[]> abrirChaves(List<R2Client.Objeto> tudo, String par) throws IOException, InterruptedException {
        List<R2Client.Objeto> lacradas = tudo.stream().filter(o -> o.nome().endsWith(".lacrada")).toList();
        if (lacradas.isEmpty()) {
            out.println("aviso: a chave deste cliente nao esta na nuvem; so abre com o backup.properties dele");
            return List.of();
        }
        if (par == null || !par.contains(".")) {
            throw new IOException("falta a chave de recuperacao em " + VARIAVEL_DA_CHAVE);
        }
        String[] p = par.trim().split("\\.");
        List<byte[]> chaves = new ArrayList<>();
        for (R2Client.Objeto o : lacradas) {
            Path t = Files.createTempFile("lacrada", null);
            try {
                nuvem.baixar(o.chave(), t.toFile());
                chaves.add(ChaveLacrada.abrir(Files.readAllBytes(t), p[0], p[1]));
            } finally {
                Files.deleteIfExists(t);
            }
        }
        return chaves;
    }

    /** O cliente pode ter trocado de computador antes: ha uma chave por maquina, e so uma serve. */
    private void abrir(Path cifrado, Path aberto, List<byte[]> chaves) throws IOException {
        IOException ultima = new IOException("nenhuma chave disponivel");
        for (byte[] chave : chaves) {
            try {
                BackupCripto.comChave(chave).decifrarArquivo(cifrado.toFile(), aberto.toFile());
                BackupCripto.gravarChave(destino.resolve("chave/backup.properties").toFile(), chave);
                return;
            } catch (IOException e) {
                ultima = e;
            }
        }
        throw new IOException(cifrado.getFileName() + ": " + ultima.getMessage(), ultima);
    }

    static int extrair(Path zip, Path pasta) throws IOException {
        int n = 0;
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                Path alvo = pasta.resolve(e.getName()).normalize();
                if (!alvo.startsWith(pasta)) throw new IOException("nome suspeito no pacote: " + e.getName());
                if (e.isDirectory()) continue;
                Files.createDirectories(alvo.getParent());
                Files.copy(in, alvo, StandardCopyOption.REPLACE_EXISTING);
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------------ por no lugar

    void restaurar(Map<String, String> servico) throws IOException, InterruptedException, SQLException {
        String host = servico.getOrDefault("BACKUP_TARGET_HOST", "localhost");
        String porta = servico.get("BACKUP_TARGET_PORT");
        String usuario = servico.get("BACKUP_TARGET_USER");
        String senha = servico.get("BACKUP_TARGET_PASSWORD");
        String principal = servico.get("BACKUP_PRINCIPAL");

        List<Path> dumps;
        try (Stream<Path> s = Files.list(destino.resolve("bancos"))) {
            dumps = s.sorted().toList();
        }
        try (Connection c = DriverManager.getConnection(
                "jdbc:postgresql://" + host + ":" + porta + "/" + principal, usuario, senha)) {
            for (Path dump : dumps) {
                String banco = dump.getFileName().toString().replace(".dump", "");
                if (contar(c, "SELECT count(*) FROM pg_database WHERE datname = ?", banco) == 0) {
                    out.println("  pulado " + banco + ": nao existe nesta instalacao");
                    continue;
                }
                int abertas = contar(c, "SELECT count(*) FROM pg_stat_activity WHERE datname = ? AND pid <> pg_backend_pid()", banco);
                if (abertas > 0) {
                    throw new IOException("o sistema esta usando o banco " + banco
                            + ". Pare os servicos do ERP (menos o PostgreSQL) e rode de novo");
                }
                pgRestore(servico.get("BACKUP_PG_RESTORE_PATH"), host, porta, usuario, senha, banco, dump);
                out.println("  restaurado " + banco);
            }
        }
        devolverArquivos(servico.getOrDefault("BACKUP_FILE_DIRS", ""));
        devolverChave(servico.get("BACKUP_ENC_KEY_FILE"));
        out.println("restaurado. Inicie os servicos do ERP e ative a licenca em Configuracoes > Sistema.");
    }

    private static int contar(Connection c, String sql, String banco) throws SQLException {
        try (PreparedStatement st = c.prepareStatement(sql)) {
            st.setString(1, banco);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    private void pgRestore(String exe, String host, String porta, String usuario, String senha, String banco, Path dump)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(exe, "-h", host, "-p", porta, "-U", usuario, "-d", banco,
                "--clean", "--if-exists", "--no-owner", "--no-privileges", dump.toAbsolutePath().toString());
        pb.environment().put("PGPASSWORD", senha);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String saida = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))
                .lines().collect(Collectors.joining("\n"));
        if (p.waitFor() != 0) throw new IOException("pg_restore de " + banco + " falhou:\n" + saida);
    }

    /** O pacote guarda "storage/2026/..."; volta pra pasta configurada que tem esse nome. */
    private void devolverArquivos(String pastas) throws IOException {
        Path raiz = destino.resolve("arquivos");
        if (!Files.isDirectory(raiz)) return;
        for (String p : pastas.split(",")) {
            if (p.isBlank()) continue;
            Path pasta = Path.of(p.trim()).normalize();
            Path origem = raiz.resolve(pasta.getFileName().toString());
            if (!Files.isDirectory(origem)) continue;
            int n = 0;
            List<Path> arquivos;
            try (Stream<Path> s = Files.walk(origem)) {
                arquivos = s.filter(Files::isRegularFile).toList();
            }
            for (Path f : arquivos) {
                Path alvo = pasta.resolve(origem.relativize(f).toString());
                Files.createDirectories(alvo.getParent());
                Files.copy(f, alvo, StandardCopyOption.REPLACE_EXISTING);
                n++;
            }
            out.println("  " + n + " arquivo(s) devolvidos a " + pasta);
        }
    }

    /** Com a chave antiga no lugar, esta instalacao continua lendo os backups ja feitos. */
    private void devolverChave(String arquivo) throws IOException {
        File recuperada = destino.resolve("chave/backup.properties").toFile();
        byte[] chave = BackupCripto.lerChave(recuperada);
        if (chave == null || arquivo == null) return;
        File alvo = new File(arquivo);
        byte[] atual = BackupCripto.lerChave(alvo);
        if (atual != null && !Arrays.equals(atual, chave)) {
            Files.copy(alvo.toPath(), Path.of(arquivo + ".anterior"), StandardCopyOption.REPLACE_EXISTING);
        }
        BackupCripto.gravarChave(alvo, chave);
        out.println("  chave de cifra do cliente devolvida");
    }

    /** As variaveis do XML do WinSW, com %BASE% resolvido (a pasta do proprio XML). */
    static Map<String, String> lerServico(Path xml) throws IOException {
        String texto = Files.readString(xml).replaceAll("(?s)<!--.*?-->", "");
        String base = xml.toAbsolutePath().getParent().toString();
        Map<String, String> env = new HashMap<>();
        Matcher m = Pattern.compile("<env\\s+name=\"([^\"]+)\"\\s+value=\"([^\"]*)\"").matcher(texto);
        while (m.find()) {
            env.put(m.group(1), m.group(2).replace("%BASE%", base).replace("&quot;", "\"")
                    .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&"));
        }
        return env;
    }
}

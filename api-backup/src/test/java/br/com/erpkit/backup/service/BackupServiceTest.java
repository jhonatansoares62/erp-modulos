package br.com.erpkit.backup.service;

import br.com.erpkit.backup.config.BackupProperties;
import br.com.erpkit.backup.repository.BackupHistoricoRepository;
import br.com.erpkit.shared.exception.ModuloException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Logica pura do backup (sem Spring/DB): catch-up no boot e retencao GFS.
 * Portado do backup in-JVM do ERP.
 */
class BackupServiceTest {

    private static final String AS_DUAS_DA_MANHA = "0 0 2 * * *";

    @Test
    void semCopiaNenhumaFazLogo() {
        assertTrue(BackupService.estaAtrasada(AS_DUAS_DA_MANHA, null, null, LocalDateTime.now()));
    }

    @Test
    void computadorQueSoLigaDeDiaTemCopiaTodoDia() {
        LocalDateTime ontem = LocalDateTime.of(2026, 7, 15, 7, 33);
        assertTrue(BackupService.estaAtrasada(AS_DUAS_DA_MANHA, ontem, ontem, ontem.plusHours(24)),
                "24 h depois, e a das 2h nao saiu porque ele estava desligado");
        assertFalse(BackupService.estaAtrasada(AS_DUAS_DA_MANHA, ontem, ontem, ontem.plusHours(10)),
                "no mesmo dia nao precisa de outra");
    }

    @Test
    void computadorQueFicaLigadoNaoFazDuas() {
        LocalDateTime daMadrugada = LocalDateTime.of(2026, 7, 15, 2, 4);
        assertFalse(BackupService.estaAtrasada(AS_DUAS_DA_MANHA, daMadrugada, daMadrugada, daMadrugada.plusHours(20)));
    }

    @Test
    void copiaQueFalhouEsperaTresHoras() {
        LocalDateTime boa = LocalDateTime.of(2026, 7, 10, 8, 0);
        LocalDateTime tentou = LocalDateTime.of(2026, 7, 15, 8, 0);
        assertFalse(BackupService.estaAtrasada(AS_DUAS_DA_MANHA, boa, tentou, tentou.plusMinutes(30)));
        assertTrue(BackupService.estaAtrasada(AS_DUAS_DA_MANHA, boa, tentou, tentou.plusHours(4)));
    }

    @Test
    void gfsMantemDiariosRecentesEDescartaAntigo() {
        LocalDate hoje = LocalDate.of(2026, 7, 15);
        List<LocalDate> diasDesc = new ArrayList<>(List.of(
                hoje, hoje.minusDays(1), hoje.minusDays(2), hoje.minusDays(400)));

        Set<LocalDate> manter = BackupService.diasParaManter(diasDesc, 2, 1, 1);

        assertTrue(manter.contains(hoje));
        assertTrue(manter.contains(hoje.minusDays(1)));
        assertFalse(manter.contains(hoje.minusDays(2)), "fora do daily(2) e nao e o topo da semana/mes");
        assertFalse(manter.contains(hoje.minusDays(400)), "mes antigo, fora do monthly(1)");
    }

    @Test
    void gfsMantemTudoQuandoDailyCobre() {
        LocalDate hoje = LocalDate.of(2026, 7, 15);
        List<LocalDate> diasDesc = new ArrayList<>(List.of(hoje, hoje.minusDays(1), hoje.minusDays(2)));

        Set<LocalDate> manter = BackupService.diasParaManter(diasDesc, 10, 4, 6);

        assertEquals(3, manter.size());
    }

    @Test
    void pacoteDeFotosSoERefeitoQuandoAlgoMuda(@TempDir Path tmp) throws Exception {
        Path fotos = Files.createDirectories(tmp.resolve("storage/2026"));
        Files.write(fotos.resolve("ipe.jpg"), new byte[]{1, 2, 3});
        BackupService service = servico(tmp);

        File primeiro = service.executarBackupArquivos("diario");
        assertNotNull(primeiro);
        assertNull(service.executarBackupArquivos("diario"), "nada mudou: nao repete o pacote");

        Files.write(fotos.resolve("pitanga.jpg"), new byte[]{4});
        assertNotNull(service.executarBackupArquivos("diario"), "entrou foto nova");

        Files.delete(fotos.resolve("ipe.jpg"));
        assertNotNull(service.executarBackupArquivos("diario"), "saiu uma foto");
    }

    @Test
    void pacoteVelhoOuApagadoERefeitoMesmoSemMudanca(@TempDir Path tmp) throws Exception {
        Files.write(Files.createDirectories(tmp.resolve("storage")).resolve("ipe.jpg"), new byte[]{1});
        BackupService service = servico(tmp);

        File pacote = service.executarBackupArquivos("diario");
        assertTrue(pacote.setLastModified(System.currentTimeMillis()
                - BackupService.VALIDADE_DAS_FOTOS.plusDays(1).toMillis()));
        File renovado = service.executarBackupArquivos("diario");
        assertNotNull(renovado, "a copia nao pode envelhecer pra sempre");

        assertTrue(renovado.delete());
        assertNotNull(service.executarBackupArquivos("diario"), "sumiu do disco");
    }

    @Test
    void aLimpezaNuncaApagaOUnicoPacoteDeFotos(@TempDir Path tmp) throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("backups"));
        long dia = 86_400_000L, agora = System.currentTimeMillis();
        // 60 dias de banco; as fotos so mudaram duas vezes, ha 40 e ha 50 dias.
        for (int d = 0; d < 60; d++) criar(dir, "db_erp_x_%03d.dump.enc".formatted(d), agora - d * dia);
        criar(dir, "arquivos_20260101_020000.zip.enc", agora - 50 * dia);
        File atual = criar(dir, "arquivos_20260111_020000.zip.enc", agora - 40 * dia);

        servico(tmp).limparBackupsAntigos(dir.toFile());

        assertTrue(atual.exists(), "e a unica copia das fotos de hoje");
        assertTrue(dir.toFile().list().length < 40, "e o resto continua sendo limpo");
    }

    @Test
    void duasOperacoesAoMesmoTempoNao(@TempDir Path tmp) throws Exception {
        BackupService service = servico(tmp);
        ReentrantLock emUso = (ReentrantLock) ReflectionTestUtils.getField(service, "emUso");
        Thread outra = new Thread(emUso::lock);  // uma restauracao em andamento noutra thread
        outra.start();
        outra.join();

        ModuloException e = assertThrows(ModuloException.class,
                () -> service.restaurarBackup(tmp.resolve("x.dump").toFile(), "db_erp"));
        assertEquals(HttpStatus.CONFLICT, e.getStatus());
        assertThrows(ModuloException.class, service::executarBackupDiario);
    }

    private static BackupService servico(Path tmp) {
        BackupProperties props = new BackupProperties();
        props.setDir(tmp.resolve("backups").toString());
        props.setFileDirs(tmp.resolve("storage").toString());
        props.setPrincipal("db_erp");
        BackupHistoricoRepository repo = mock(BackupHistoricoRepository.class);
        BackupCripto cripto = new BackupCripto(tmp.resolve("k.properties").toString());
        return new BackupService(props, repo, cripto, mock(BackupOffsiteService.class), new AlertaService(props));
    }

    private static File criar(Path dir, String nome, long quando) throws Exception {
        File f = Files.write(dir.resolve(nome), new byte[]{1}).toFile();
        assertTrue(f.setLastModified(quando));
        return f;
    }
}

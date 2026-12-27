package br.com.erpkit.backup.service;

import br.com.erpkit.backup.config.BackupProperties;
import br.com.erpkit.backup.model.BackupHistorico;
import br.com.erpkit.backup.repository.BackupHistoricoRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * O que sobe pra nuvem e o que a tela diz sobre isso.
 *
 * <p>O envio desistia em segundos, de madrugada, e nunca mais tentava. Em viveiro a internet
 * cai; e quem perde o computador descobre a falha no pior dia.
 */
class BackupOffsiteServiceTest {

    @TempDir Path tmp;
    private final R2Client r2 = mock(R2Client.class);
    private final BackupHistoricoRepository repo = mock(BackupHistoricoRepository.class);
    private final BackupProperties props = new BackupProperties();
    private BackupCripto cripto;

    @BeforeEach
    void preparar() throws Exception {
        props.setEnabled(true);
        props.setDir(tmp.toString());
        props.setPrincipal("db_erp");
        props.setDatabases("db_erp,db_email");
        props.setLicenseConfigFile(tmp.resolve("license-config.json").toString());
        cripto = new BackupCripto(tmp.resolve("k.properties").toString());
        when(r2.putObject(anyString(), any(), anyString())).thenReturn(200);
        when(r2.putBytes(anyString(), any(), anyString())).thenReturn(200);
        when(repo.findFirstByBancoAndStatusOrderByCreatedAtDesc(anyString(), anyString())).thenReturn(Optional.empty());
        when(repo.findFirstByBancoAndOffsiteStatusOrderByCreatedAtDesc(any(), anyString())).thenReturn(Optional.empty());
    }

    @Test
    void o_que_nao_subiu_tenta_de_novo() throws Exception {
        licenca("cliente-1");
        ultimo("db_erp", "db_erp_1.dump.enc", "enviado");
        ultimo("db_email", "db_email_1.dump.enc", "falha");
        ultimo("arquivos", "arquivos_1.zip.enc", "pendente");  // o servico reiniciou no meio do envio

        servico(true).reenviarPendentes();

        verify(r2, timeout(3000)).putObject(eq("cliente-1/db_email_1.dump.enc"), any(), anyString());
        verify(r2, timeout(3000)).putObject(eq("cliente-1/arquivos_1.zip.enc"), any(), anyString());
        verify(r2, never()).putObject(contains("db_erp_1"), any(), anyString());
    }

    @Test
    void licenca_ativada_depois_leva_os_backups_que_ja_existiam() throws Exception {
        ultimo("db_erp", "db_erp_1.dump.enc", "nao");  // feito antes de ativar
        BackupOffsiteService s = servico(true);
        s.reenviarPendentes();
        verify(r2, after(300).never()).putObject(anyString(), any(), anyString());

        licenca("cliente-1");
        s.reenviarPendentes();
        verify(r2, timeout(3000)).putObject(eq("cliente-1/db_erp_1.dump.enc"), any(), anyString());
    }

    @Test
    void a_chave_sobe_lacrada_e_so_a_recuperacao_abre() throws Exception {
        licenca("cliente-1");
        String[] par = ChaveLacrada.novoPar();
        props.getRecuperacao().setChavePublica(par[1]);
        BackupOffsiteService s = servico(true);

        s.protegerChave();

        ArgumentCaptor<byte[]> corpo = ArgumentCaptor.forClass(byte[].class);
        verify(r2).putBytes(startsWith("cliente-1/chave-"), corpo.capture(), anyString());
        verify(r2).putBytes(endsWith(".lacrada"), any(), anyString());
        assertArrayEquals(cripto.chaveCrua(), ChaveLacrada.abrir(corpo.getValue(), par[0], par[1]));
        assertEquals(true, s.situacao().get("chaveProtegida"));
    }

    @Test
    void sem_chave_de_recuperacao_configurada_nada_muda_pros_outros_erps() throws Exception {
        licenca("cliente-1");
        BackupOffsiteService s = servico(true);
        s.protegerChave();
        verify(r2, never()).putBytes(anyString(), any(), anyString());
        assertEquals(false, s.situacao().get("chaveProtegida"));
    }

    @Test
    void a_tela_sabe_por_que_a_nuvem_esta_desligada() throws Exception {
        assertEquals("DESLIGADA", servico(false).situacao().get("situacao"));
        assertEquals("SEM_LICENCA", servico(true).situacao().get("situacao"));
        licenca("cliente-1");
        assertEquals("LIGADA", servico(true).situacao().get("situacao"));
    }

    private BackupOffsiteService servico(boolean comCredenciais) throws Exception {
        Path cred = tmp.resolve("cred.properties");
        Files.writeString(cred, comCredenciais
                ? "r2.endpoint=http://x\nr2.bucket=b\nr2.access-key-id=a\nr2.secret-access-key=s\n" : "");
        return new BackupOffsiteService(r2, new BackupOffsiteConfig(true, cred.toString()), props, repo, cripto);
    }

    private void licenca(String chave) throws Exception {
        Files.writeString(tmp.resolve("license-config.json"), "{\"licenseKey\":\"" + chave + "\"}");
    }

    private void ultimo(String banco, String arquivo, String offsite) throws Exception {
        Files.write(tmp.resolve(arquivo), new byte[]{1});
        BackupHistorico h = new BackupHistorico();
        h.setBanco(banco);
        h.setArquivo(arquivo);
        h.setStatus("ok");
        h.setOffsiteStatus(offsite);
        when(repo.findFirstByBancoAndStatusOrderByCreatedAtDesc(banco, "ok")).thenReturn(Optional.of(h));
        assertTrue(Files.exists(tmp.resolve(arquivo)));
    }
}

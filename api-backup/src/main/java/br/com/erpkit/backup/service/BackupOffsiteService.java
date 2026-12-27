package br.com.erpkit.backup.service;

import br.com.erpkit.backup.config.BackupProperties;
import br.com.erpkit.backup.model.BackupHistorico;
import br.com.erpkit.backup.repository.BackupHistoricoRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Orquestra o envio dos backups para o destino off-site (R2), isolando por cliente via
 * prefixo = chave de licenca. No modulo standalone a chave vem de {@code app.backup.license-key}
 * (config), no lugar do {@code LicenseService} do ERP.
 */
@Service
public class BackupOffsiteService {

    private static final Logger log = LoggerFactory.getLogger(BackupOffsiteService.class);
    private static final int TENTATIVAS = 3;
    /** Nome, no historico, do pacote de fotos e anexos (os outros sao nome de banco). */
    static final String ARQUIVOS = "arquivos";

    private final R2Client r2;
    private final BackupOffsiteConfig cfg;
    private final BackupProperties props;
    private final BackupHistoricoRepository historicoRepo;
    private final BackupCripto cripto;
    private final Set<Long> emEnvio = ConcurrentHashMap.newKeySet();
    private volatile boolean chaveProtegida;
    private final ExecutorService uploadExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "backup-offsite-upload");
        t.setDaemon(true);
        return t;
    });

    public BackupOffsiteService(R2Client r2, BackupOffsiteConfig cfg, BackupProperties props,
                                BackupHistoricoRepository historicoRepo, BackupCripto cripto) {
        this.r2 = r2;
        this.cfg = cfg;
        this.props = props;
        this.historicoRepo = historicoRepo;
        this.cripto = cripto;
    }

    public boolean isEnabled() {
        // Exige licenca: o prefixo do bucket E a chave de licenca (isolamento por cliente).
        // Sem ela (instalacao ainda nao ativada) nao ha id unico -> nao sobe, pra nao
        // colidir com outra instalacao num prefixo generico.
        return cfg.isEnabled() && !licenseKey().isBlank();
    }

    /**
     * O que a tela precisa contar sobre a nuvem. "Desligada" sozinho nao ajuda ninguem: sem
     * licenca se resolve ativando a licenca, e sem credencial so quem instalou resolve.
     */
    public Map<String, Object> situacao() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("situacao", isEnabled() ? "LIGADA" : cfg.isEnabled() ? "SEM_LICENCA" : "DESLIGADA");
        // Do banco principal: um auxiliar pequeno que sobe todo dia escondia que os dados nao subiam.
        m.put("ultimoEnvio", historicoRepo.findFirstByBancoAndOffsiteStatusOrderByCreatedAtDesc(props.getPrincipal(), "enviado")
                .map(BackupHistorico::getCreatedAt).orElse(null));
        m.put("chaveProtegida", chaveProtegida);
        return m;
    }

    /**
     * Chave de licenca = prefixo do cliente no bucket off-site. Le primeiro do
     * {@code license-config.json} (mesmo arquivo do ERP, no working dir) pra o prefixo do modulo
     * BATER com o do backup in-JVM; fallback = app.backup.license-key. Assim, no instalado, o
     * off-site do modulo isola por cliente com a mesma chave que o ERP usa.
     */
    private String licenseKey() {
        String fromFile = lerLicenseConfig();
        if (fromFile != null && !fromFile.isBlank()) return fromFile.trim();
        String lk = props.getLicenseKey();
        return lk == null ? "" : lk.trim();
    }

    private String lerLicenseConfig() {
        try {
            java.io.File f = new java.io.File(props.getLicenseConfigFile());
            if (!f.exists()) return null;
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> cfg = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(f, java.util.Map.class);
            Object k = cfg.get("licenseKey");
            return k == null ? null : k.toString();
        } catch (Exception e) {
            log.warn("Off-site: falha ao ler {} p/ chave de licenca: {}", props.getLicenseConfigFile(), e.getMessage());
            return null;
        }
    }

    /** Prefixo por cliente no bucket (isola os dados entre instalacoes). */
    public String prefixo() {
        String lk = licenseKey();
        return lk.isBlank() ? "sem-licenca" : lk;
    }

    public boolean testarConexao() {
        if (!cfg.isEnabled()) {
            log.warn("Off-site inativo (flag {}, credenciais {}) — teste ignorado",
                    cfg.isFlagLigada() ? "ligada" : "desligada",
                    cfg.accessKeyId().isBlank() ? "ausentes" : "presentes");
            return false;
        }
        return r2.testarConexao(prefixo());
    }

    /** Enfileira o envio do arquivo pro R2 (assincrono; nao bloqueia nem derruba o backup local). */
    public void enviarAsync(File arquivo, Long histId) {
        if (!cfg.isEnabled()) return;
        if (histId != null && !emEnvio.add(histId)) return;  // ja esta na fila
        uploadExec.submit(() -> {
            try {
                enviarComRetry(arquivo, histId);
            } finally {
                if (histId != null) emEnvio.remove(histId);
            }
        });
    }

    /**
     * De hora em hora, tenta de novo o que nao subiu — so o mais novo de cada banco.
     *
     * <p>O envio desistia em tres tentativas de poucos segundos, as duas da manha, e nunca
     * mais voltava: bastava a internet estar fora naquele minuto. Pro banco, o backup do dia
     * seguinte substitui; pras fotos, que so viram pacote novo quando mudam, a copia na nuvem
     * simplesmente nao existia. Tambem cobre a licenca ativada depois da instalacao: os
     * backups que ja estavam no disco sobem na hora seguinte.
     */
    @Scheduled(fixedDelay = 60, initialDelay = 10, timeUnit = TimeUnit.MINUTES)
    public void reenviarPendentes() {
        if (!props.isEnabled() || !isEnabled()) return;
        protegerChaveAsync();
        Set<String> bancos = new LinkedHashSet<>();
        bancos.add(props.getPrincipal());
        for (String b : props.getDatabases().split(",")) if (!b.isBlank()) bancos.add(b.trim());
        bancos.add(ARQUIVOS);
        for (String banco : bancos) {
            historicoRepo.findFirstByBancoAndStatusOrderByCreatedAtDesc(banco, "ok")
                    .filter(h -> h.getArquivo() != null && !"enviado".equals(h.getOffsiteStatus()))
                    .ifPresent(h -> {
                        File f = new File(props.getDir(), h.getArquivo());
                        if (f.exists()) enviarAsync(f, h.getId());
                    });
        }
    }

    /** Manda (ou renova) a copia lacrada da chave de cifra. Ver {@link ChaveLacrada}. */
    public void protegerChaveAsync() {
        if (isEnabled()) uploadExec.submit(this::protegerChave);
    }

    void protegerChave() {
        String publica = props.getRecuperacao().getChavePublica();
        if (publica == null || publica.isBlank()) {
            if (props.isEncrypt()) {
                log.warn("Backup na nuvem SEM chave de recuperacao (app.backup.recuperacao.chave-publica): "
                        + "se esta maquina se perder, os arquivos enviados nao abrem.");
            }
            return;
        }
        try {
            byte[] chave = cripto.chaveCrua();
            String key = prefixo() + "/chave-" + BackupCripto.impressaoDigital(chave) + ".lacrada";
            int st = r2.putBytes(key, ChaveLacrada.lacrar(chave, publica), "application/octet-stream");
            chaveProtegida = st >= 200 && st < 300;
        } catch (Exception e) {
            log.warn("Nao enviou a copia lacrada da chave de backup: {}", e.getMessage());
        }
    }

    private void enviarComRetry(File arquivo, Long histId) {
        String key = prefixo() + "/" + arquivo.getName();
        for (int i = 1; i <= TENTATIVAS; i++) {
            try {
                int st = r2.putObject(key, arquivo, "application/octet-stream");
                if (st >= 200 && st < 300) {
                    atualizarStatus(histId, "enviado");
                    log.info("Backup off-site enviado: {} ({} KB)", key, arquivo.length() / 1024);
                    return;
                }
                log.warn("Off-site {} tentativa {}/{}: HTTP {}", key, i, TENTATIVAS, st);
            } catch (Exception e) {
                log.warn("Off-site {} tentativa {}/{} falhou: {}", key, i, TENTATIVAS, e.getMessage());
            }
            dormir(i);
        }
        atualizarStatus(histId, "falha");
        log.error("Backup off-site FALHOU apos {} tentativas (tenta de novo em 1 hora): {}", TENTATIVAS, key);
    }

    private void atualizarStatus(Long histId, String status) {
        if (histId == null) return;
        try {
            historicoRepo.findById(histId).ifPresent(h -> {
                h.setOffsiteStatus(status);
                historicoRepo.save(h);
            });
        } catch (Exception e) {
            log.warn("Falha ao atualizar offsite_status do backup {}: {}", histId, e.getMessage());
        }
    }

    private void dormir(int tentativa) {
        try {
            Thread.sleep(1000L * tentativa);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

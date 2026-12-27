package br.com.erpkit.backup;

import br.com.erpkit.backup.recuperacao.RecuperarCliente;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Modulo de backup plugavel. Roda como servico independente (nao dentro da JVM do ERP):
 * pg_dump -Fc + verificacao + cifra AES-256-GCM + off-site R2 (prefixo por licenca) +
 * retencao GFS + restore-test + catch-up no boot. O ALVO a dumpar (PostgreSQL do ERP +
 * lista de bancos) vem 100% por config (app.backup.*), o que torna o modulo reutilizavel
 * entre Odonto/Calhas/Mudas.
 *
 * <p>O mesmo jar tambem e a ferramenta de quem recupera um cliente: com {@code recuperar} ou
 * {@code gerar-par} no primeiro argumento, faz isso e termina, sem subir o servico. Fica aqui,
 * e nao num utilitario a parte, pra quem abre o backup ser sempre da mesma versao de quem
 * fechou. Ver {@link RecuperarCliente}.
 *
 * <p>scanBasePackages = "br.com.erpkit" para captar os beans transversais do lib-shared
 * (GlobalExceptionHandler, CorsFilter), como os demais modulos.
 */
@SpringBootApplication(scanBasePackages = "br.com.erpkit")
@EnableScheduling
public class BackupApplication {

    public static void main(String[] args) {
        if (args.length > 1 && (args[0].equals("recuperar") || args[0].equals("gerar-par"))) {
            System.exit(RecuperarCliente.executar(args, System.out));
        }
        SpringApplication.run(BackupApplication.class, args);
    }
}

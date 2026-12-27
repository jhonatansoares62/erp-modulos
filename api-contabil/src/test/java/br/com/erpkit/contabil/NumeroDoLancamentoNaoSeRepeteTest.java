package br.com.erpkit.contabil;

import br.com.erpkit.contabil.dto.DiarioResponse;
import br.com.erpkit.contabil.dto.EventoContabilRequest;
import br.com.erpkit.contabil.service.EventoService;
import br.com.erpkit.contabil.service.RelatorioService;
import br.com.erpkit.contabil.support.AbstractPostgresIT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * O Livro Diário junta as partidas pelo número do lançamento: dois com o mesmo número viram um só. Sem
 * {@code @Transactional}, porque o defeito só existe entre transações.
 */
class NumeroDoLancamentoNaoSeRepeteTest extends AbstractPostgresIT {

    private static final LocalDate DIA = LocalDate.of(2031, 5, 5);

    @Autowired EventoService eventoService;
    @Autowired RelatorioService relatorioService;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void limpar() {
        jdbc.update("DELETE FROM contabil.partida WHERE lancamento_id IN (SELECT id FROM contabil.lancamento WHERE data_competencia = ?)", DIA);
        jdbc.update("DELETE FROM contabil.lancamento WHERE data_competencia = ?", DIA);
        jdbc.update("DELETE FROM contabil.evento_recebido WHERE data_evento = ?", DIA);
    }

    @Test
    void quarentaVendasAoMesmoTempoSaoQuarentaLancamentosNoDiario() throws Exception {
        try (ExecutorService juntos = Executors.newFixedThreadPool(8)) {
            List<Future<?>> envios = IntStream.range(0, 40)
                    .<Future<?>>mapToObj(i -> juntos.submit(() -> eventoService.receber(venda()))).toList();
            for (Future<?> envio : envios) envio.get(60, TimeUnit.SECONDS);
        }

        List<DiarioResponse.Lancamento> diario = relatorioService.diario(DIA, DIA).getLancamentos();

        assertThat(diario).hasSize(40).extracting(DiarioResponse.Lancamento::getNumero).doesNotHaveDuplicates();
        assertThat(diario).allSatisfy(l -> assertThat(l.getPartidas()).hasSize(2));
    }

    private static EventoContabilRequest venda() {
        EventoContabilRequest req = new EventoContabilRequest();
        req.setEventoId(UUID.randomUUID().toString());
        req.setTipo("venda.finalizada");
        req.setOrigem("erp-teste");
        req.setDataEvento(DIA);
        req.setValorCentavos(1000L);
        req.setContexto(Map.of("condicao", "avista", "meioPagamento", "pix"));
        return req;
    }
}

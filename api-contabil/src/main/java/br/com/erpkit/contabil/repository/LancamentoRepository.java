package br.com.erpkit.contabil.repository;

import br.com.erpkit.contabil.model.Lancamento;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDate;
import java.util.List;

public interface LancamentoRepository extends JpaRepository<Lancamento, Long> {

    /** Segura a numeração até o fim da transação: quem chegar junto espera a vez. */
    @Query(value = "SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtext('contabil.lancamento.numero'))) trava", nativeQuery = true)
    Integer travarNumeracao();

    @Query("SELECT COALESCE(MAX(l.numero), 0) FROM Lancamento l")
    long ultimoNumero();

    List<Lancamento> findByOrigemDocumentoAndStatus(String origemDocumento, String status);

    /** Lançamentos de um tipo/status no intervalo de competência (ex.: encerramentos de um ano, para reabrir). */
    List<Lancamento> findByTipoAndStatusAndDataCompetenciaBetween(String tipo, String status,
                                                                  LocalDate de, LocalDate ate);
}

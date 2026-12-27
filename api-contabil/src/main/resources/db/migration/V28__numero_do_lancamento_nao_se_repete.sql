-- V28: cada lançamento com o seu número.
--
-- O número era contado (quantos existem + 1) na hora de gravar. Dois eventos ao mesmo tempo contavam a mesma coisa e
-- ficavam com o mesmo número, e o Livro Diário, que junta as partidas pelo número, mostrava os dois como um só.
-- Medido com um ano de vendas do Mudas: 6.420 lançamentos com 1.547 números, até oito com o mesmo.
--
-- Só os repetidos mudam: como a contagem seguinte já os incluía, quem veio depois está com o número certo.
UPDATE contabil.lancamento l
   SET numero = n.ordem
  FROM (SELECT id, ROW_NUMBER() OVER (ORDER BY id) AS ordem FROM contabil.lancamento) n
 WHERE n.id = l.id AND l.numero IS DISTINCT FROM n.ordem;

-- O histórico do estorno cita o número do original.
UPDATE contabil.lancamento e
   SET historico = regexp_replace(e.historico, '^Estorno do lançamento \d+', 'Estorno do lançamento ' || o.numero)
  FROM contabil.lancamento o
 WHERE o.id = e.estorna_id AND e.historico ~ '^Estorno do lançamento \d+';

CREATE UNIQUE INDEX ux_lancamento_numero ON contabil.lancamento (numero);

-- V27: devolução de venda que já tinha sido recebida, pela conta certa.
--
-- A venda no cartão entra como recebível — o dinheiro fica com a adquirente até o
-- repasse — e o par de eventos deixa o saldo assim:
--
--   venda.finalizada (condicao=prazo)  D 1.1.2.01 Clientes a Receber · C Receita
--   recebimento.baixado (1.1.2.02)     D 1.1.2.02 Cartões a Receber  · C 1.1.2.01
--
-- Clientes a Receber zera e o saldo fica em Cartões a Receber. Só que o estorno
-- emitia venda.devolvida com condicao=prazo e caía na regra genérica (prioridade
-- 10), que credita 1.1.2.01 — uma conta que já está zerada. Medido no ciclo real,
-- venda de R$ 200 no cartão + estorno:
--
--   1.1.2.01 Clientes a Receber   R$ 200,00 CREDOR    (não existe)
--   1.1.2.02 Cartões a Receber    R$ 194,00 DEVEDOR   (de venda que não existe mais)
--
-- Partida dobrada continua fechando nos dois casos, então nada acusa: aparece na
-- conciliação da maquininha.
--
-- Agora o ERP manda ctx.contaLiquidacao quando a venda toda ficou numa conta só, e
-- estas regras devolvem por ela. Mesmo padrão da V10 (encargo.recebido), que já
-- roteia por contaLiquidacao.
--
-- Fora de escopo, de propósito: venda repartida entre contas (duas formas de
-- pagamento, ou a prazo com entrada). O ERP não manda contaLiquidacao nesses casos
-- e eles seguem na regra genérica — um evento só não expressa a divisão, e forçar
-- tudo por uma conta trocaria um erro por outro maior.
--
-- Compatibilidade com o Odonto: puramente aditiva. O Odonto emite venda.devolvida
-- com contexto vazio, então nunca casa com uma regra que exige contaLiquidacao, e
-- continua na genérica de prioridade 10, inalterada. As regras da V24 (avista +
-- meioPagamento, prioridade 20) também seguem intactas: só valem quando
-- condicao=avista, e aqui a condição é prazo.

INSERT INTO contabil.regra_lancamento (evento_tipo, prioridade, condicoes, historico_template, versao, ativo) VALUES
 ('venda.devolvida', 30, '{"condicao":"prazo","contaLiquidacao":"1.1.2.02"}',
  'Devolucao da venda {numero} no cartao', 1, TRUE),
 ('venda.devolvida', 30, '{"condicao":"prazo","contaLiquidacao":"1.1.1.01"}',
  'Devolucao da venda {numero} em dinheiro', 1, TRUE),
 ('venda.devolvida', 30, '{"condicao":"prazo","contaLiquidacao":"1.1.1.02"}',
  'Devolucao da venda {numero} em banco', 1, TRUE);

-- Cartão: D (-) Devoluções · C Cartões a Receber
INSERT INTO contabil.regra_partida (regra_id, tipo, ordem, conta_modo, conta_id, base)
SELECT r.id, 'D', 0, 'constante', c.id, 'valor_total'
  FROM contabil.regra_lancamento r, contabil.conta_contabil c
 WHERE r.evento_tipo = 'venda.devolvida' AND r.prioridade = 30
   AND r.condicoes = '{"condicao":"prazo","contaLiquidacao":"1.1.2.02"}' AND c.codigo = '3.1.1.05';
INSERT INTO contabil.regra_partida (regra_id, tipo, ordem, conta_modo, conta_id, base)
SELECT r.id, 'C', 1, 'constante', c.id, 'valor_total'
  FROM contabil.regra_lancamento r, contabil.conta_contabil c
 WHERE r.evento_tipo = 'venda.devolvida' AND r.prioridade = 30
   AND r.condicoes = '{"condicao":"prazo","contaLiquidacao":"1.1.2.02"}' AND c.codigo = '1.1.2.02';

-- Caixa: D (-) Devoluções · C Caixa
INSERT INTO contabil.regra_partida (regra_id, tipo, ordem, conta_modo, conta_id, base)
SELECT r.id, 'D', 0, 'constante', c.id, 'valor_total'
  FROM contabil.regra_lancamento r, contabil.conta_contabil c
 WHERE r.evento_tipo = 'venda.devolvida' AND r.prioridade = 30
   AND r.condicoes = '{"condicao":"prazo","contaLiquidacao":"1.1.1.01"}' AND c.codigo = '3.1.1.05';
INSERT INTO contabil.regra_partida (regra_id, tipo, ordem, conta_modo, conta_id, base)
SELECT r.id, 'C', 1, 'constante', c.id, 'valor_total'
  FROM contabil.regra_lancamento r, contabil.conta_contabil c
 WHERE r.evento_tipo = 'venda.devolvida' AND r.prioridade = 30
   AND r.condicoes = '{"condicao":"prazo","contaLiquidacao":"1.1.1.01"}' AND c.codigo = '1.1.1.01';

-- Bancos: D (-) Devoluções · C Bancos
INSERT INTO contabil.regra_partida (regra_id, tipo, ordem, conta_modo, conta_id, base)
SELECT r.id, 'D', 0, 'constante', c.id, 'valor_total'
  FROM contabil.regra_lancamento r, contabil.conta_contabil c
 WHERE r.evento_tipo = 'venda.devolvida' AND r.prioridade = 30
   AND r.condicoes = '{"condicao":"prazo","contaLiquidacao":"1.1.1.02"}' AND c.codigo = '3.1.1.05';
INSERT INTO contabil.regra_partida (regra_id, tipo, ordem, conta_modo, conta_id, base)
SELECT r.id, 'C', 1, 'constante', c.id, 'valor_total'
  FROM contabil.regra_lancamento r, contabil.conta_contabil c
 WHERE r.evento_tipo = 'venda.devolvida' AND r.prioridade = 30
   AND r.condicoes = '{"condicao":"prazo","contaLiquidacao":"1.1.1.02"}' AND c.codigo = '1.1.1.02';

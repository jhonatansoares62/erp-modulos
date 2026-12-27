package br.com.erpkit.email.service;

import br.com.erpkit.email.controller.ContaEmailController;
import br.com.erpkit.email.dto.ContaEmailCreateDTO;
import br.com.erpkit.email.dto.EmailCreateDTO;
import br.com.erpkit.email.model.ContaEmail;
import br.com.erpkit.email.model.Email;
import br.com.erpkit.email.repository.ContaEmailRepository;
import br.com.erpkit.email.repository.EmailRepository;
import br.com.erpkit.shared.exception.ModuloException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** O que so aparece falando com um servidor de verdade: senha recusada, senha corrigida, anexo que saiu. */
@SpringBootTest
@ActiveProfiles("test")
class ContaQueMandaTest {

    private static final String CERTA = "letras-do-google";

    @Autowired private ContaEmailController contas;
    @Autowired private EmailService emails;
    @Autowired private ContaEmailRepository contaRepo;
    @Autowired private EmailRepository emailRepo;

    private ServidorDeMentira servidor;

    @BeforeEach
    void subir() throws IOException {
        emailRepo.deleteAll();
        contaRepo.deleteAll();
        servidor = new ServidorDeMentira(CERTA);
    }

    @AfterEach
    void descer() throws IOException {
        servidor.close();
    }

    @Test
    void senhaErradaNaoGuardaAContaEDizOMotivo() {
        ModuloException e = assertThrows(ModuloException.class, () -> contas.ligar(conta("errada")));

        assertTrue(e.getMessage().contains("senha de aplicativo"), e.getMessage());
        assertEquals(0, contaRepo.count(), "conta que nao manda nao se guarda");
    }

    @Test
    void semServidorDoOutroLadoFalaDaInternet() throws IOException {
        ContaEmailCreateDTO dto = conta(CERTA);
        servidor.close();

        ModuloException e = assertThrows(ModuloException.class, () -> contas.ligar(dto));

        assertTrue(e.getMessage().contains("internet"), e.getMessage());
    }

    @Test
    void ligarTrocaAContaAntigaEApagaASenhaDela() {
        contas.ligar(conta(CERTA));
        contas.ligar(conta(CERTA));

        assertEquals(1, contaRepo.findByAtivoTrue().size());
        assertTrue(contaRepo.findAll().stream().filter(c -> !c.isAtivo()).allMatch(c -> c.getPassword().isEmpty()));
        assertEquals(2, servidor.recebidas());
    }

    @Test
    void senhaCorrigidaValeNaHora() {
        contas.ligar(conta(CERTA));
        ContaEmail emUso = contaRepo.findByPadraoTrueAndAtivoTrue().orElseThrow();
        servidor.exigir("trocada");
        assertThrows(ModuloException.class, () -> contas.testarAPadrao());

        emUso.setPassword("trocada");
        contaRepo.save(emUso);
        contas.testarAPadrao();

        assertEquals(2, servidor.recebidas());
    }

    @Test
    void anexoSaiEDepoisNaoOcupaOBanco() {
        contas.ligar(conta(CERTA));
        EmailCreateDTO dto = new EmailCreateDTO();
        dto.setDestinatario("maria@exemplo.com");
        dto.setAssunto("Catálogo");
        dto.setCorpo("Segue o catálogo.");
        dto.setAnexoNome("catalogo.pdf");
        dto.setAnexoTipo("application/pdf");
        dto.setAnexoBase64(Base64.getEncoder().encodeToString("PDF de mentira".getBytes(StandardCharsets.UTF_8)));
        Long id = emails.criar(dto).getId();

        emails.processarFila();

        Email enviado = emailRepo.findById(id).orElseThrow();
        assertEquals("enviado", enviado.getStatus());
        assertEquals("catalogo.pdf", enviado.getAnexoNome());
        assertNull(enviado.getAnexoBase64());
        assertTrue(servidor.ultima().contains("catalogo.pdf"));
    }

    private ContaEmailCreateDTO conta(String senha) {
        ContaEmailCreateDTO dto = new ContaEmailCreateDTO();
        dto.setHost("localhost");
        dto.setPorta(servidor.porta());
        dto.setTls(false);
        dto.setUsername("viveiro@exemplo.com");
        dto.setPassword(senha);
        dto.setRemetente("viveiro@exemplo.com");
        return dto;
    }
}

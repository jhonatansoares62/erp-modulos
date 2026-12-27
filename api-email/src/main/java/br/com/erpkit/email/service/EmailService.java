package br.com.erpkit.email.service;

import br.com.erpkit.email.dto.EmailCreateDTO;
import br.com.erpkit.email.dto.EmailResponse;
import br.com.erpkit.email.model.ContaEmail;
import br.com.erpkit.email.model.Email;
import br.com.erpkit.email.repository.EmailRepository;
import br.com.erpkit.shared.exception.ModuloException;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

@Service
public class EmailService {

    private static final Logger log = LoggerFactory.getLogger(EmailService.class);

    private final EmailRepository emailRepository;
    private final ContaEmailService contaEmailService;
    private final TemplateEngine templateEngine;

    @Value("${modulo.email.max-tentativas:3}")
    private int maxTentativas;

    public EmailService(EmailRepository emailRepository, ContaEmailService contaEmailService, TemplateEngine templateEngine) {
        this.emailRepository = emailRepository;
        this.contaEmailService = contaEmailService;
        this.templateEngine = templateEngine;
    }

    public EmailResponse criar(EmailCreateDTO dto) {
        // Valida conta antes de enfileirar
        ContaEmail conta = contaEmailService.buscarContaParaEnvio(dto.getContaId());

        Email email = new Email();
        email.setDestinatario(dto.getDestinatario());
        email.setCc(dto.getCc());
        email.setAssunto(dto.getAssunto());
        email.setHtml(dto.isHtml());
        email.setTemplate(dto.getTemplate());
        email.setContaId(conta.getId());
        email.setOrigem(dto.getOrigem());
        email.setReferenciaId(dto.getReferenciaId());
        email.setAgendadoPara(dto.getAgendadoPara());
        email.setAnexoNome(dto.getAnexoNome());
        email.setAnexoTipo(dto.getAnexoTipo());
        email.setAnexoBase64(dto.getAnexoBase64());

        if (dto.getTemplate() != null && !dto.getTemplate().isBlank()) {
            String corpoRenderizado = renderizarTemplate(dto.getTemplate(), dto.getTemplateVariaveis());
            email.setCorpo(corpoRenderizado);
            email.setHtml(true);
        } else {
            email.setCorpo(dto.getCorpo());
        }

        email = emailRepository.save(email);
        log.info("Email enfileirado: id={}, para={}, conta={}", email.getId(), email.getDestinatario(), conta.getNome());
        return toResponse(email);
    }

    public EmailResponse buscar(Long id) {
        Email email = emailRepository.findById(id)
                .orElseThrow(() -> new ModuloException("Email não encontrado", HttpStatus.NOT_FOUND));
        return toResponse(email);
    }

    public Page<EmailResponse> listar(Pageable pageable) {
        return emailRepository.findAll(pageable).map(this::toResponse);
    }

    public Page<EmailResponse> listarPorStatus(String status, Pageable pageable) {
        return emailRepository.findByStatus(status, pageable).map(this::toResponse);
    }

    public EmailResponse reenviar(Long id) {
        Email email = emailRepository.findById(id)
                .orElseThrow(() -> new ModuloException("Email não encontrado", HttpStatus.NOT_FOUND));

        if ("enviado".equals(email.getStatus())) {
            throw new ModuloException("Email já foi enviado");
        }

        email.setStatus("pendente");
        email.setTentativas(0);
        email.setErroMensagem(null);
        email.setAtualizadoEm(LocalDateTime.now());
        email = emailRepository.save(email);

        log.info("Email reenfileirado: id={}", id);
        return toResponse(email);
    }

    public EmailResponse cancelar(Long id) {
        Email email = emailRepository.findById(id)
                .orElseThrow(() -> new ModuloException("Email não encontrado", HttpStatus.NOT_FOUND));

        if ("enviado".equals(email.getStatus())) {
            throw new ModuloException("Email já foi enviado, não pode ser cancelado");
        }

        email.setStatus("cancelado");
        email.setAtualizadoEm(LocalDateTime.now());
        email = emailRepository.save(email);

        log.info("Email cancelado: id={}", id);
        return toResponse(email);
    }

    public Map<String, Long> estatisticas() {
        List<Object[]> resultado = emailRepository.contarPorStatus();
        Map<String, Long> stats = new HashMap<>();
        for (Object[] row : resultado) {
            stats.put((String) row[0], (Long) row[1]);
        }
        return stats;
    }

    @Scheduled(fixedDelayString = "${modulo.email.intervalo-fila:30000}")
    public void processarFila() {
        // So os ids: cada catalogo tem alguns MB de anexo, e a fila inteira na memoria derrubava o modulo.
        List<Long> pendentes = emailRepository.buscarPendentesParaEnvio(LocalDateTime.now(), maxTentativas);

        if (pendentes.isEmpty()) {
            return;
        }

        log.info("Processando fila de emails: {} pendentes", pendentes.size());

        for (Long id : pendentes) {
            Email email = emailRepository.findById(id).orElse(null);
            if (email == null || !"pendente".equals(email.getStatus())) continue;
            try {
                ContaEmail conta = contaEmailService.buscarContaParaEnvio(email.getContaId());
                JavaMailSender sender = criarMailSender(conta);
                enviar(email, conta, sender);
                email.setStatus("enviado");
                email.setEnviadoEm(LocalDateTime.now());
                // Ja saiu, e enviado nao se reenvia: guardar o arquivo so faria o banco e o backup incharem.
                email.setAnexoBase64(null);
                log.info("Email enviado: id={}, para={}, via={}", email.getId(), email.getDestinatario(), conta.getNome());
            } catch (Exception e) {
                email.setTentativas(email.getTentativas() + 1);
                email.setErroMensagem(e.getMessage());
                if (email.getTentativas() >= maxTentativas) {
                    email.setStatus("falha");
                    log.error("Email falhou definitivamente: id={}, erro={}", email.getId(), e.getMessage());
                } else {
                    log.warn("Tentativa {}/{} falhou para email id={}: {}", email.getTentativas(), maxTentativas, email.getId(), e.getMessage());
                }
            }
            email.setAtualizadoEm(LocalDateTime.now());
            emailRepository.save(email);
        }
    }

    /**
     * Manda na hora, sem a fila, e diz o motivo quando nao sai.
     *
     * <p>Pela fila, o teste de uma senha errada respondia "enviado": a falha so aparecia meio minuto
     * depois, no log.
     */
    public void mandarAgora(ContaEmail conta, String destinatario, String assunto, String corpo) {
        Email email = new Email();
        email.setDestinatario(destinatario);
        email.setAssunto(assunto);
        email.setCorpo(corpo);
        email.setHtml(false);
        try {
            enviar(email, conta, criarMailSender(conta));
        } catch (Exception e) {
            log.warn("Teste da conta {} nao saiu: {}", conta.getUsername(), e.getMessage());
            throw new ModuloException(motivo(e));
        }
    }

    private static String motivo(Exception e) {
        if (e instanceof MailAuthenticationException) {
            return "O e-mail ou a senha não foram aceitos. Confira se é a senha de aplicativo, e não a de sempre.";
        }
        // O Spring embrulha tudo num "Mail server connection failed"; a causa e que diz se foi rede.
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof IOException) {
                return "Não deu para falar com o servidor do e-mail. Confira se o computador está com internet e tente de novo.";
            }
        }
        return "O servidor do e-mail não aceitou a mensagem. Confira o e-mail e a senha.";
    }

    private void enviar(Email email, ContaEmail conta, JavaMailSender sender) throws MessagingException {
        MimeMessage message = sender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");

        helper.setFrom(conta.getRemetente());
        helper.setTo(email.getDestinatario());
        helper.setSubject(email.getAssunto());

        if (email.getCc() != null && !email.getCc().isBlank()) {
            helper.setCc(email.getCc().split(","));
        }

        helper.setText(email.getCorpo(), email.isHtml());

        if (email.getAnexoBase64() != null && !email.getAnexoBase64().isBlank()) {
            byte[] conteudo = java.util.Base64.getDecoder().decode(email.getAnexoBase64());
            String nome = email.getAnexoNome() != null ? email.getAnexoNome() : "anexo";
            String tipo = email.getAnexoTipo() != null ? email.getAnexoTipo() : "application/octet-stream";
            helper.addAttachment(nome, new org.springframework.core.io.ByteArrayResource(conteudo), tipo);
        }

        sender.send(message);
    }

    /**
     * Um por envio, sem guardar: ele so carrega a configuracao, a conexao nasce no send. Guardado, a
     * senha corrigida na tela nunca valia ate o servico reiniciar.
     */
    private JavaMailSender criarMailSender(ContaEmail conta) {
        JavaMailSenderImpl sender = new JavaMailSenderImpl();
        sender.setHost(conta.getHost());
        sender.setPort(conta.getPorta());
        sender.setUsername(conta.getUsername());
        sender.setPassword(conta.getPassword());

        Properties props = sender.getJavaMailProperties();
        props.put("mail.transport.protocol", "smtp");
        props.put("mail.smtp.auth", "true");
        if (conta.isTls()) {
            props.put("mail.smtp.starttls.enable", "true");
        }
        // Na 465 a conexao ja nasce cifrada: ali nao existe STARTTLS.
        if (conta.getPorta() == 465) {
            props.put("mail.smtp.ssl.enable", "true");
        }
        props.put("mail.smtp.connectiontimeout", "10000");
        props.put("mail.smtp.timeout", "20000");
        // Anexo grande em internet de subida lenta: em 5 s nao saia nem um catalogo de 5 MB.
        props.put("mail.smtp.writetimeout", "120000");
        return sender;
    }

    private String renderizarTemplate(String templateName, Map<String, Object> variaveis) {
        Context context = new Context();
        if (variaveis != null) {
            variaveis.forEach(context::setVariable);
        }
        return templateEngine.process(templateName, context);
    }

    private EmailResponse toResponse(Email email) {
        EmailResponse response = new EmailResponse();
        response.setId(email.getId());
        response.setDestinatario(email.getDestinatario());
        response.setCc(email.getCc());
        response.setAssunto(email.getAssunto());
        response.setHtml(email.isHtml());
        response.setTemplate(email.getTemplate());
        response.setStatus(email.getStatus());
        response.setContaId(email.getContaId());
        response.setTentativas(email.getTentativas());
        response.setErroMensagem(email.getErroMensagem());
        response.setOrigem(email.getOrigem());
        response.setReferenciaId(email.getReferenciaId());
        response.setAgendadoPara(email.getAgendadoPara());
        response.setAnexoNome(email.getAnexoNome());
        response.setEnviadoEm(email.getEnviadoEm());
        response.setCriadoEm(email.getCriadoEm());
        return response;
    }
}

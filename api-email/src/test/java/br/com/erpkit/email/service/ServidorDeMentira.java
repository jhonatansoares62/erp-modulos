package br.com.erpkit.email.service;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Servidor SMTP minimo: confere a senha e guarda o que chegou. Nada sai do computador. */
class ServidorDeMentira implements Closeable {

    private final ServerSocket socket;
    private final List<String> mensagens = new CopyOnWriteArrayList<>();
    private volatile String senha;

    ServidorDeMentira(String senha) throws IOException {
        this.senha = senha;
        this.socket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
        Thread t = new Thread(this::atender, "smtp-de-mentira");
        t.setDaemon(true);
        t.start();
    }

    int porta() {
        return socket.getLocalPort();
    }

    void exigir(String outraSenha) {
        this.senha = outraSenha;
    }

    int recebidas() {
        return mensagens.size();
    }

    String ultima() {
        return mensagens.get(mensagens.size() - 1);
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }

    private void atender() {
        while (!socket.isClosed()) {
            try (Socket cliente = socket.accept()) {
                conversar(cliente);
            } catch (IOException e) {
                // Fechado pelo teste, ou o cliente desligou no meio: nos dois casos, so espera o proximo.
            }
        }
    }

    private void conversar(Socket cliente) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(cliente.getInputStream(), StandardCharsets.UTF_8));
        OutputStream out = cliente.getOutputStream();
        dizer(out, "220 pronto");
        for (String linha = in.readLine(); linha != null; linha = in.readLine()) {
            String comando = linha.toUpperCase();
            if (comando.startsWith("EHLO") || comando.startsWith("HELO")) {
                dizer(out, "250-ola\r\n250 AUTH PLAIN");
            } else if (comando.startsWith("AUTH PLAIN")) {
                String credencial = linha.length() > 11 ? linha.substring(11) : pedir(in, out);
                String[] partes = new String(Base64.getDecoder().decode(credencial), StandardCharsets.UTF_8).split("\0");
                dizer(out, partes[partes.length - 1].equals(senha) ? "235 ok" : "535 5.7.8 credencial recusada");
            } else if (comando.startsWith("DATA")) {
                dizer(out, "354 mande");
                StringBuilder corpo = new StringBuilder();
                for (String l = in.readLine(); l != null && !l.equals("."); l = in.readLine()) corpo.append(l).append('\n');
                mensagens.add(corpo.toString());
                dizer(out, "250 recebida");
            } else if (comando.startsWith("QUIT")) {
                dizer(out, "221 tchau");
                return;
            } else {
                dizer(out, "250 ok");
            }
        }
    }

    private static String pedir(BufferedReader in, OutputStream out) throws IOException {
        dizer(out, "334 ");
        return in.readLine();
    }

    private static void dizer(OutputStream out, String resposta) throws IOException {
        out.write((resposta + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}

package br.com.erpkit.backup.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** O cadeado que o computador do cliente fecha e so a chave de recuperacao abre. */
class ChaveLacradaTest {

    private final byte[] chaveDoCliente = "0123456789abcdef0123456789abcdef".getBytes();

    @Test
    void quem_tem_a_chave_de_recuperacao_abre() throws IOException {
        String[] par = ChaveLacrada.novoPar();
        byte[] lacrada = ChaveLacrada.lacrar(chaveDoCliente, par[1]);
        assertArrayEquals(chaveDoCliente, ChaveLacrada.abrir(lacrada, par[0], par[1]));
    }

    @Test
    void outro_cliente_com_acesso_ao_mesmo_bucket_nao_abre() throws IOException {
        // Todos os clientes dividem a credencial da nuvem; o que cada um conhece e a publica.
        String[] erpkit = ChaveLacrada.novoPar();
        String[] curioso = ChaveLacrada.novoPar();
        byte[] lacrada = ChaveLacrada.lacrar(chaveDoCliente, erpkit[1]);
        assertThrows(IOException.class, () -> ChaveLacrada.abrir(lacrada, curioso[0], erpkit[1]));
        assertThrows(IOException.class, () -> ChaveLacrada.abrir(lacrada, curioso[0], curioso[1]));
    }

    @Test
    void a_chave_nao_aparece_no_que_sobe_e_cada_lacre_e_diferente() throws IOException {
        String[] par = ChaveLacrada.novoPar();
        byte[] a = ChaveLacrada.lacrar(chaveDoCliente, par[1]);
        byte[] b = ChaveLacrada.lacrar(chaveDoCliente, par[1]);
        assertFalse(Arrays.equals(a, b));
        assertFalse(new String(a, java.nio.charset.StandardCharsets.ISO_8859_1).contains("0123456789abcdef"));
    }

    @Test
    void lacre_adulterado_ou_cortado_nao_abre() throws IOException {
        String[] par = ChaveLacrada.novoPar();
        byte[] lacrada = ChaveLacrada.lacrar(chaveDoCliente, par[1]);
        byte[] mexida = lacrada.clone();
        mexida[mexida.length - 1] ^= 1;
        assertThrows(IOException.class, () -> ChaveLacrada.abrir(mexida, par[0], par[1]));
        assertThrows(IOException.class, () -> ChaveLacrada.abrir(Arrays.copyOf(lacrada, 20), par[0], par[1]));
        assertThrows(IOException.class, () -> ChaveLacrada.abrir(new byte[0], par[0], par[1]));
    }

    @Test
    void o_par_cabe_no_cofre_do_windows() {
        // O Gerenciador de Credenciais aceita ate 2560 bytes por senha.
        String[] par = ChaveLacrada.novoPar();
        assertTrue((par[0] + "." + par[1]).length() < 200);
    }
}

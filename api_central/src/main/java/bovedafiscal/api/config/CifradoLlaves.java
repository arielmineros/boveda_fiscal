package bovedafiscal.api.config;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.stereotype.Component;

import bovedafiscal.api.sincronizacion.ErrorDeSolicitud;

/**
 * Cifra las llaves de API que se guardan en la base. La clave maestra vive solo en el entorno: quien tenga un respaldo
 * de la base no tiene las llaves. Si se cambia o se pierde, hay que volver a escribirlas en la web.
 */
@Component
public class CifradoLlaves {

    private static final int IV = 12;
    private final SecretKeySpec clave;
    private final SecureRandom azar = new SecureRandom();

    public CifradoLlaves(BovedaProperties props) {
        String maestra = props.admin().claveMaestra().strip();
        if (!maestra.isEmpty() && maestra.length() < 32) {
            throw new IllegalStateException("BOVEDA_CLAVE_MAESTRA debe tener al menos 32 caracteres");
        }
        try {
            this.clave = maestra.isEmpty() ? null : new SecretKeySpec(
                    MessageDigest.getInstance("SHA-256").digest(maestra.getBytes(StandardCharsets.UTF_8)), "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code codigo} queda atado al texto cifrado: no sirve copiado a la fila de otra empresa. */
    public byte[] cifrar(String codigo, String llave) {
        byte[] iv = new byte[IV];
        azar.nextBytes(iv);
        byte[] cifrado = aplicar(Cipher.ENCRYPT_MODE, codigo, iv, llave.getBytes(StandardCharsets.UTF_8));
        byte[] todo = Arrays.copyOf(iv, IV + cifrado.length);
        System.arraycopy(cifrado, 0, todo, IV, cifrado.length);
        return todo;
    }

    public String descifrar(String codigo, byte[] guardado) {
        return new String(aplicar(Cipher.DECRYPT_MODE, codigo, Arrays.copyOf(guardado, IV),
                Arrays.copyOfRange(guardado, IV, guardado.length)), StandardCharsets.UTF_8);
    }

    private byte[] aplicar(int modo, String codigo, byte[] iv, byte[] datos) {
        if (clave == null) {
            throw ErrorDeSolicitud.invalida("Falta configurar BOVEDA_CLAVE_MAESTRA en la API");
        }
        try {
            Cipher cifrador = Cipher.getInstance("AES/GCM/NoPadding");
            cifrador.init(modo, clave, new GCMParameterSpec(128, iv));
            cifrador.updateAAD(codigo.getBytes(StandardCharsets.UTF_8));
            return cifrador.doFinal(datos);
        } catch (GeneralSecurityException e) {
            throw ErrorDeSolicitud.invalida("No se pudo descifrar la llave de " + codigo
                    + ": la clave maestra cambió. Vuelva a escribir la llave");
        }
    }
}

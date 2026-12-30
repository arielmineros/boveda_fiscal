package bovedafiscal.api.almacen;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class Hashes {

    private Hashes() {
    }

    public static MessageDigest digest(String algoritmo) {
        try {
            return MessageDigest.getInstance(algoritmo);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hex(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest());
    }

    public static String sha256(Path archivo) throws IOException {
        try (InputStream entrada = Files.newInputStream(archivo)) {
            return sha256(entrada);
        }
    }

    public static String sha256(InputStream entrada) throws IOException {
        MessageDigest digest = digest("SHA-256");
        byte[] bufer = new byte[64 * 1024];
        for (int leidos; (leidos = entrada.read(bufer)) > 0; ) {
            digest.update(bufer, 0, leidos);
        }
        return hex(digest);
    }
}

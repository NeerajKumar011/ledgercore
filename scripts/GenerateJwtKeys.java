import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * Generates an RSA 2048-bit keypair in PKCS#8 / X.509 PEM format at
 * keys/jwt-private.pem and keys/jwt-public.pem.
 *
 * <p>Run directly with Java 11+: {@code java scripts/GenerateJwtKeys.java}
 * Refuses to overwrite existing key files.
 */
public class GenerateJwtKeys {

    private static final int KEY_SIZE_BITS = 2048;

    public static void main(String[] args) throws IOException, NoSuchAlgorithmException {
        Path keysDir = Path.of("keys");
        Path privateKeyPath = keysDir.resolve("jwt-private.pem");
        Path publicKeyPath = keysDir.resolve("jwt-public.pem");

        if (Files.exists(privateKeyPath) || Files.exists(publicKeyPath)) {
            System.err.println("Refusing to overwrite existing key file(s): "
                    + (Files.exists(privateKeyPath) ? privateKeyPath + " " : "")
                    + (Files.exists(publicKeyPath) ? publicKeyPath : ""));
            System.exit(1);
        }

        Files.createDirectories(keysDir);

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(KEY_SIZE_BITS);
        KeyPair keyPair = generator.generateKeyPair();

        String privatePem = toPem("PRIVATE KEY", keyPair.getPrivate().getEncoded());
        String publicPem = toPem("PUBLIC KEY", keyPair.getPublic().getEncoded());

        Files.writeString(privateKeyPath, privatePem, StandardCharsets.US_ASCII);
        Files.writeString(publicKeyPath, publicPem, StandardCharsets.US_ASCII);

        System.out.println("Generated RSA " + KEY_SIZE_BITS + "-bit JWT keypair:");
        System.out.println("  Private key: " + privateKeyPath.toAbsolutePath());
        System.out.println("  Public key:  " + publicKeyPath.toAbsolutePath());
    }

    private static String toPem(String type, byte[] encoded) {
        String base64 = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(encoded);
        return "-----BEGIN " + type + "-----\n" + base64 + "\n-----END " + type + "-----\n";
    }
}

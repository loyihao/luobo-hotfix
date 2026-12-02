import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

/**
 * Zero-dependency ECDSA P-256 & SHA-256 helper used by build_hotfix.py on both local JDK and CI.
 *
 * Modes:
 *   java EcdsaSigner.java sign <payloadFile>   (reads PKCS8 Base64 private key from env HOTFIX_SIGN_PRIVATE_KEY)
 *   java EcdsaSigner.java sha256 <targetFile>
 */
public class EcdsaSigner {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: EcdsaSigner.java <sign|sha256> <file>");
            System.exit(2);
        }
        String mode = args[0];
        byte[] data = Files.readAllBytes(Paths.get(args[1]));
        if ("sha256".equals(mode)) {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b & 0xFF));
            }
            System.out.println(sb.toString());
            return;
        }
        if ("sign".equals(mode)) {
            String privBase64 = System.getenv("HOTFIX_SIGN_PRIVATE_KEY");
            if (privBase64 == null || privBase64.trim().isEmpty()) {
                System.err.println("Missing HOTFIX_SIGN_PRIVATE_KEY environment variable.");
                System.exit(3);
            }
            byte[] keyBytes = Base64.getDecoder().decode(privBase64.trim());
            PrivateKey privKey = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(keyBytes));
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initSign(privKey);
            sig.update(data);
            System.out.println(Base64.getEncoder().encodeToString(sig.sign()));
            return;
        }
        System.err.println("Unknown mode: " + mode);
        System.exit(2);
    }
}

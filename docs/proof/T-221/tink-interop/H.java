import com.google.crypto.tink.apps.fixed_webpush.WebPushHybridDecrypt;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.*;
import java.security.spec.*;

public class H {
  public static void main(String[] a) throws Exception {
    Path d = Paths.get(a[1]);
    if (a[0].equals("gen")) {
      KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
      g.initialize(new ECGenParameterSpec("secp256r1"));
      KeyPair kp = g.generateKeyPair();
      ECPublicKey pub = (ECPublicKey) kp.getPublic();
      byte[] x = fix(pub.getW().getAffineX().toByteArray()), y = fix(pub.getW().getAffineY().toByteArray());
      byte[] pt = new byte[65]; pt[0] = 4; System.arraycopy(x, 0, pt, 1, 32); System.arraycopy(y, 0, pt, 33, 32);
      byte[] auth = new byte[16]; new SecureRandom().nextBytes(auth);
      Files.write(d.resolve("pub"), pt); Files.write(d.resolve("auth"), auth);
      Files.write(d.resolve("priv"), kp.getPrivate().getEncoded());
    } else {
      byte[] pt = Files.readAllBytes(d.resolve("pub")), auth = Files.readAllBytes(d.resolve("auth"));
      PrivateKey priv = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(d.resolve("priv"))));
      WebPushHybridDecrypt dec = new WebPushHybridDecrypt.Builder().withAuthSecret(auth).withRecipientPublicKey(pt).withRecipientPrivateKey((ECPrivateKey) priv).build();
      try (DirectoryStream<Path> s = Files.newDirectoryStream(d, "msg-*.bin")) {
        java.util.List<Path> l = new java.util.ArrayList<>(); s.forEach(l::add); java.util.Collections.sort(l);
        for (Path p : l) {
          byte[] c = Files.readAllBytes(p);
          try {
            byte[] m = dec.decrypt(c, null);
            System.out.println(p.getFileName() + " cipher=" + c.length + " plain=" + m.length + " sha=" + hex(MessageDigest.getInstance("SHA-256").digest(m)));
          } catch (Exception e) { System.out.println(p.getFileName() + " cipher=" + c.length + " FAILED " + e); }
        }
      }
    }
  }
  static byte[] fix(byte[] b) { byte[] o = new byte[32]; if (b.length > 32) System.arraycopy(b, b.length - 32, o, 0, 32); else System.arraycopy(b, 0, o, 32 - b.length, b.length); return o; }
  static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format("%02x", x)); return s.toString(); }
}

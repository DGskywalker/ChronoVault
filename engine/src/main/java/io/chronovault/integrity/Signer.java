package io.chronovault.integrity;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Ed25519 signing of commit-log entry hashes (JDK EdDSA). */
public final class Signer {
  private final PrivateKey priv;
  private final PublicKey pub;

  private Signer(PrivateKey priv, PublicKey pub) {
    this.priv = priv;
    this.pub = pub;
  }

  /** Key from CHRONOVAULT_SIGNING_KEY (PKCS#8 base64), else a locally generated key file. */
  public static Signer load(Path dbDir) {
    try {
      String env = System.getenv("CHRONOVAULT_SIGNING_KEY");
      Path kf = dbDir.resolve("signing.key");
      Path pf = dbDir.resolve("signing.pub");
      KeyFactory f = KeyFactory.getInstance("Ed25519");
      if (env != null && !env.isBlank()) {
        PrivateKey pk = f.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(env.trim())));
        return new Signer(pk, derivePublic(pk, pf, f));
      }
      if (Files.exists(kf) && Files.exists(pf)) {
        PrivateKey pk = f.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(kf)));
        PublicKey pu = f.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(pf)));
        return new Signer(pk, pu);
      }
      KeyPairGenerator g = KeyPairGenerator.getInstance("Ed25519");
      KeyPair kp = g.generateKeyPair();
      Files.createDirectories(dbDir);
      Files.write(kf, kp.getPrivate().getEncoded());
      Files.write(pf, kp.getPublic().getEncoded());
      return new Signer(kp.getPrivate(), kp.getPublic());
    } catch (Exception e) {
      throw new IllegalStateException("cannot load signing key", e);
    }
  }

  private static PublicKey derivePublic(PrivateKey pk, Path pf, KeyFactory f) throws Exception {
    if (Files.exists(pf)) {
      return f.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(pf)));
    }
    throw new IllegalStateException("CHRONOVAULT_SIGNING_KEY set but signing.pub missing in " + pf.getParent());
  }

  public String sign(String hashHex) {
    try {
      Signature s = Signature.getInstance("Ed25519");
      s.initSign(priv);
      s.update(hashHex.getBytes(StandardCharsets.UTF_8));
      return Base64.getEncoder().encodeToString(s.sign());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  public String publicKeyB64() {
    return Base64.getEncoder().encodeToString(pub.getEncoded());
  }

  public static boolean verify(String pubB64, String hashHex, String sigB64) {
    try {
      KeyFactory f = KeyFactory.getInstance("Ed25519");
      PublicKey pu = f.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(pubB64)));
      Signature s = Signature.getInstance("Ed25519");
      s.initVerify(pu);
      s.update(hashHex.getBytes(StandardCharsets.UTF_8));
      return s.verify(Base64.getDecoder().decode(sigB64));
    } catch (Exception e) {
      return false;
    }
  }
}

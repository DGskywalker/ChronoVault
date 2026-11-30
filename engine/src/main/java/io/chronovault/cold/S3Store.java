package io.chronovault.cold;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** S3-compatible object store (path-style addressing) with AWS Signature Version 4. */
public final class S3Store implements ObjectStore {
  private static final DateTimeFormatter AMZ = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
  private final URI endpoint;
  private final String bucket;
  private final String region;
  private final String accessKey;
  private final String secretKey;
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  public S3Store(String endpoint, String bucket, String region, String accessKey, String secretKey) {
    this.endpoint = URI.create(endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint);
    this.bucket = bucket;
    this.region = region;
    this.accessKey = accessKey;
    this.secretKey = secretKey;
  }

  static String sha256Hex(byte[] b) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static byte[] hmac(byte[] key, String msg) {
    try {
      Mac m = Mac.getInstance("HmacSHA256");
      m.init(new SecretKeySpec(key, "HmacSHA256"));
      return m.doFinal(msg.getBytes(StandardCharsets.UTF_8));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static String uriEncode(String s, boolean keepSlash) {
    String e = URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    return keepSlash ? e.replace("%2F", "/") : e;
  }

  /**
   * Computes the SigV4 Authorization header. {@code headers} must contain every header to sign
   * (lower-case names), including host, x-amz-date and x-amz-content-sha256.
   */
  static String authorization(String method, String path, String query, Map<String, String> headers,
      String payloadHash, String amzDate, String region, String accessKey, String secretKey) {
    TreeMap<String, String> h = new TreeMap<>(headers);
    StringBuilder ch = new StringBuilder();
    for (Map.Entry<String, String> e : h.entrySet()) {
      ch.append(e.getKey()).append(':').append(e.getValue().trim()).append('\n');
    }
    String signed = String.join(";", h.keySet());
    String canonical = method + "\n" + path + "\n" + query + "\n" + ch + "\n" + signed + "\n" + payloadHash;
    String date = amzDate.substring(0, 8);
    String scope = date + "/" + region + "/s3/aws4_request";
    String toSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n" + sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
    byte[] k = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), date);
    k = hmac(k, region);
    k = hmac(k, "s3");
    k = hmac(k, "aws4_request");
    String sig = HexFormat.of().formatHex(hmac(k, toSign));
    return "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + scope + ", SignedHeaders=" + signed + ", Signature=" + sig;
  }

  private HttpResponse<byte[]> send(String method, String key, byte[] body) {
    String path = "/" + bucket + (key == null ? "" : "/" + uriEncode(key, true));
    String hostHeader = endpoint.getHost() + (endpoint.getPort() > 0 ? ":" + endpoint.getPort() : "");
    byte[] payload = body == null ? new byte[0] : body;
    String ph = sha256Hex(payload);
    String amzDate = ZonedDateTime.now(ZoneOffset.UTC).format(AMZ);
    Map<String, String> hs = new TreeMap<>();
    hs.put("host", hostHeader);
    hs.put("x-amz-content-sha256", ph);
    hs.put("x-amz-date", amzDate);
    String auth = authorization(method, path, "", hs, ph, amzDate, region, accessKey, secretKey);
    HttpRequest.Builder rb = HttpRequest.newBuilder(endpoint.resolve(path))
        .timeout(Duration.ofSeconds(60))
        .header("x-amz-content-sha256", ph)
        .header("x-amz-date", amzDate)
        .header("Authorization", auth);
    rb.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
    try {
      return http.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static void check(HttpResponse<byte[]> r, String what) {
    if (r.statusCode() / 100 != 2) {
      throw new IllegalStateException(what + " failed: HTTP " + r.statusCode() + " " + new String(r.body(), StandardCharsets.UTF_8));
    }
  }

  /** Creates the bucket if it does not exist. */
  public void ensureBucket() {
    HttpResponse<byte[]> r = send("PUT", null, null);
    if (r.statusCode() == 409) {
      return; // already exists / owned by you
    }
    check(r, "create bucket " + bucket);
  }

  @Override
  public void put(String key, byte[] data) {
    check(send("PUT", key, data), "PUT " + key);
  }

  @Override
  public byte[] get(String key) {
    HttpResponse<byte[]> r = send("GET", key, null);
    check(r, "GET " + key);
    return r.body();
  }

  @Override
  public boolean exists(String key) {
    HttpResponse<byte[]> r = send("HEAD", key, null);
    return r.statusCode() / 100 == 2;
  }

  @Override
  public void delete(String key) {
    HttpResponse<byte[]> r = send("DELETE", key, null);
    if (r.statusCode() != 404) {
      check(r, "DELETE " + key);
    }
  }

  @Override
  public String describe() {
    return "s3://" + bucket + " @ " + endpoint;
  }
}

package com.google.adk.utils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClientBuilder;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse;

/**
 * RedCrypt-compatible AES-256-GCM encryption and decryption utility for Postgres, Cassandra, and
 * Kafka persistence layers.
 *
 * <p>Key loading order:
 *
 * <ol>
 *   <li><b>AWS Secrets Manager</b> when {@code REDCRYPT_SECRET_NAME} (or system property {@code
 *       redcrypt.secret.name}) is configured.
 *   <li><b>Local environment fallback</b> via {@code REDCRYPT_LOCAL_KEY_JSON} / {@code
 *       REDCRYPT_LOCAL_KEY} (or default local key when AWS is not yet configured).
 * </ol>
 *
 * <p>Envelope formats:
 *
 * <ul>
 *   <li>{@code rc1.<versionId>.<b64url(nonce)>.<b64url(sealed)>} — 100% RedCrypt v1 wire-compatible
 *       for payloads up to 64 KB.
 *   <li>{@code rc1z.<versionId>.<b64url(nonce)>.<b64url(gzip_sealed)>} — GZIP-first AES-256-GCM
 *       envelope for large payloads (supports 30 MB+ sessions without size limits or DB bloat).
 *   <li>{@code {"_rc":"<envelope>"}} — pure encrypted JSONB wrapper for PostgreSQL JSONB columns
 *       with zero {@code ALTER TABLE} schema changes.
 * </ul>
 */
public final class DbCrypto {

  private static final Logger logger = LoggerFactory.getLogger(DbCrypto.class);

  public static final String PREFIX_V1 = "rc1";
  public static final String PREFIX_GZIP_V1 = "rc1z";
  public static final String LOCAL_VERSION_ID = "local";
  public static final String JSONB_WRAPPER_KEY = "_rc";
  public static final String ALGORITHM = "aes_256_gcm";
  public static final String DEFAULT_AWS_REGION = "ap-south-1";
  public static final String DEFAULT_SECRET_NAME = "rae-crypto-keys";

  private static final int KEY_LEN_BYTES = 32;
  private static final int NONCE_LEN_BYTES = 12;
  private static final int GCM_TAG_LEN_BYTES = 16;
  private static final int GCM_TAG_LEN_BITS = 128;
  private static final int GZIP_THRESHOLD_BYTES = 65_536;
  private static final long CURRENT_KEY_TTL_MS = 300_000L;

  private static final Pattern VERSION_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,128}$");
  private static final Pattern EMBEDDED_ENVELOPE_PATTERN =
      Pattern.compile("\\b(rc1z?\\.[A-Za-z0-9_-]{1,128}\\.[A-Za-z0-9_-]{16}\\.[A-Za-z0-9_-]{22,})");

  private static volatile DbCrypto instance;

  private final boolean enabled;
  private final String configuredSecretName;
  private final boolean awsStrict;
  private final SecretProvider secretProvider;
  private final byte[] explicitLocalKey;
  private final byte[] fallbackLocalKey;
  private final SecureRandom secureRandom = new SecureRandom();
  private final ConcurrentHashMap<String, byte[]> versionKeyCache = new ConcurrentHashMap<>();

  private volatile VersionedKey cachedCurrentKey;
  private volatile long cachedCurrentKeyExpiresAtMs;
  private final Object currentKeyLock = new Object();

  /** Abstraction over AWS Secrets Manager for testability and fallback control. */
  public interface SecretProvider {
    FetchedVersion fetchCurrent(String secretId);

    FetchedVersion fetchVersion(String secretId, String versionId);
  }

  /** Versioned secret value returned by {@link SecretProvider}. */
  public static final class FetchedVersion {
    private final String versionId;
    private final String secretString;

    public FetchedVersion(String versionId, String secretString) {
      this.versionId = versionId;
      this.secretString = secretString;
    }

    public String versionId() {
      return versionId;
    }

    public String secretString() {
      return secretString;
    }
  }

  private static final class VersionedKey {
    final String versionId;
    final byte[] keyBytes;

    VersionedKey(String versionId, byte[] keyBytes) {
      this.versionId = versionId;
      this.keyBytes = keyBytes;
    }
  }

  private DbCrypto(
      boolean enabled,
      String configuredSecretName,
      boolean awsStrict,
      SecretProvider secretProvider,
      byte[] explicitLocalKey,
      byte[] fallbackLocalKey) {
    this.enabled = enabled;
    this.configuredSecretName =
        (configuredSecretName == null || configuredSecretName.trim().isEmpty())
            ? null
            : configuredSecretName.trim();
    this.awsStrict = awsStrict;
    this.secretProvider = secretProvider;
    this.explicitLocalKey =
        explicitLocalKey != null ? Arrays.copyOf(explicitLocalKey, explicitLocalKey.length) : null;
    this.fallbackLocalKey =
        fallbackLocalKey != null ? Arrays.copyOf(fallbackLocalKey, fallbackLocalKey.length) : null;
  }

  /** Returns the shared singleton configured from system properties / environment variables. */
  public static DbCrypto getInstance() {
    if (instance == null) {
      synchronized (DbCrypto.class) {
        if (instance == null) {
          instance = fromEnvironment();
        }
      }
    }
    return instance;
  }

  /** Reloads singleton configuration (primarily for tests). */
  public static synchronized void resetInstanceForTests() {
    instance = null;
  }

  /** Creates an instance from environment variables / system properties. */
  public static DbCrypto fromEnvironment() {
    boolean enabled =
        Boolean.parseBoolean(resolveConfig("redcrypt.enabled", "REDCRYPT_ENABLED", "true"));
    String secretName =
        resolveConfig("redcrypt.secret.name", "REDCRYPT_SECRET_NAME", DEFAULT_SECRET_NAME);
    String awsRegion = resolveConfig("redcrypt.aws.region", "REDCRYPT_AWS_REGION", null);
    if (awsRegion == null || awsRegion.isBlank()) {
      awsRegion = resolveConfig("aws.region", "AWS_REGION", DEFAULT_AWS_REGION);
    }
    boolean awsStrict =
        Boolean.parseBoolean(resolveConfig("redcrypt.aws.strict", "REDCRYPT_AWS_STRICT", "false"));

    String localJson = resolveConfig("redcrypt.local.key.json", "REDCRYPT_LOCAL_KEY_JSON", null);
    String localHex = resolveConfig("redcrypt.local.key", "REDCRYPT_LOCAL_KEY", null);

    byte[] explicitLocal = null;
    if (localJson != null && !localJson.isBlank()) {
      explicitLocal = parseSecretKeyBytes(localJson.trim());
    } else if (localHex != null && !localHex.isBlank()) {
      explicitLocal = decodeHexKey(localHex.trim());
    }

    byte[] fallbackLocal = explicitLocal;

    SecretProvider provider = null;
    if (secretName != null && !secretName.isBlank()) {
      final String resolvedRegion = awsRegion.trim();
      provider = new AwsSecretsManagerProvider(resolvedRegion);
      logger.info(
          "DbCrypto configured with AWS Secrets Manager secret='{}' region='{}' (fallback={})",
          secretName.trim(),
          resolvedRegion,
          !awsStrict);
    } else {
      logger.info(
          "DbCrypto configured in local key mode (keySource={})",
          explicitLocal != null ? "env/sysprop" : "default-local");
    }

    return new DbCrypto(enabled, secretName, awsStrict, provider, explicitLocal, fallbackLocal);
  }

  /** Creates a custom instance (for unit tests with mock AWS provider or custom keys). */
  public static DbCrypto createCustom(
      boolean enabled,
      String secretName,
      boolean awsStrict,
      SecretProvider provider,
      String localSecretJson) {
    byte[] localBytes =
        (localSecretJson != null && !localSecretJson.isBlank())
            ? parseSecretKeyBytes(localSecretJson)
            : null;
    return new DbCrypto(enabled, secretName, awsStrict, provider, localBytes, localBytes);
  }

  public boolean isEnabled() {
    return enabled;
  }

  /** Clears the cached current key so the next operation re-fetches from the provider. */
  public void invalidateCache() {
    synchronized (currentKeyLock) {
      cachedCurrentKey = null;
      cachedCurrentKeyExpiresAtMs = 0L;
    }
    versionKeyCache.clear();
  }

  // =====================================================================
  // Public Encrypt / Decrypt API
  // =====================================================================

  /**
   * Encrypts a plain UTF-8 string into {@code rc1.*} (<= 64 KB) or {@code rc1z.*} (> 64 KB, 30 MB+
   * safe). Null and empty strings are preserved; already-encrypted envelopes are returned as-is.
   */
  public String encryptText(String plaintext) {
    if (!enabled || plaintext == null || plaintext.isEmpty()) {
      return plaintext;
    }
    if (isEncryptedEnvelope(plaintext)) {
      return plaintext;
    }
    byte[] utf8 = plaintext.getBytes(StandardCharsets.UTF_8);
    VersionedKey current = resolveCurrentKey();
    byte[] nonce = new byte[NONCE_LEN_BYTES];
    secureRandom.nextBytes(nonce);

    if (utf8.length > GZIP_THRESHOLD_BYTES) {
      byte[] compressed = gzip(utf8);
      byte[] aad = (PREFIX_GZIP_V1 + "." + current.versionId).getBytes(StandardCharsets.UTF_8);
      byte[] sealed = aesGcmSeal(current.keyBytes, nonce, compressed, aad);
      return buildEnvelope(PREFIX_GZIP_V1, current.versionId, nonce, sealed);
    } else {
      byte[] aad = (PREFIX_V1 + "." + current.versionId).getBytes(StandardCharsets.UTF_8);
      byte[] sealed = aesGcmSeal(current.keyBytes, nonce, utf8, aad);
      return buildEnvelope(PREFIX_V1, current.versionId, nonce, sealed);
    }
  }

  /**
   * Decrypts a {@code rc1.*} or {@code rc1z.*} envelope (or JSONB-wrapped {@code {"_rc":"..."}}).
   * Dual-read safe: if the input is legacy unencrypted plaintext, returns it unchanged.
   */
  public String decryptText(String value) {
    if (value == null || value.isEmpty()) {
      return value;
    }
    if (isEncryptedEnvelope(value)) {
      return openEnvelope(value);
    }
    String unwrapped = tryExtractJsonbEnvelope(value);
    if (unwrapped != null) {
      return openEnvelope(unwrapped);
    }
    return value;
  }

  /**
   * Encrypts a JSON string for storage inside a PostgreSQL {@code JSONB} column as pure {@code
   * {"_rc":"<envelope>"}} with zero schema changes and zero plaintext fields. Idempotent if already
   * wrapped.
   */
  public String encryptJsonb(String json) {
    if (!enabled || json == null || json.isBlank()) {
      return json;
    }
    if (tryExtractJsonbEnvelope(json) != null) {
      return json;
    }
    String envelope = isEncryptedEnvelope(json) ? json : encryptText(json);
    return "{\"" + JSONB_WRAPPER_KEY + "\":\"" + envelope + "\"}";
  }

  /**
   * Decrypts a PostgreSQL {@code JSONB} string wrapped as {@code {"_rc":"<envelope>"}} (or direct
   * envelope). Dual-read safe: legacy unencrypted JSON objects/arrays are returned unchanged.
   */
  public String decryptJsonb(String dbJson) {
    if (dbJson == null || dbJson.isBlank()) {
      return dbJson;
    }
    String envelope = tryExtractJsonbEnvelope(dbJson);
    if (envelope != null) {
      return openEnvelope(envelope);
    }
    if (isEncryptedEnvelope(dbJson.trim())) {
      return openEnvelope(dbJson.trim());
    }
    return dbJson;
  }

  /** Encrypts all non-null values in a {@code Map<String, String>}, preserving map keys. */
  public Map<String, String> encryptMapValues(Map<String, String> map) {
    if (!enabled || map == null || map.isEmpty()) {
      return map;
    }
    Map<String, String> encrypted = new LinkedHashMap<>(map.size());
    for (Map.Entry<String, String> entry : map.entrySet()) {
      encrypted.put(
          entry.getKey(), entry.getValue() != null ? encryptText(entry.getValue()) : null);
    }
    return encrypted;
  }

  /** Decrypts all values in a {@code Map<String, String>} (dual-read safe for unencrypted rows). */
  public Map<String, String> decryptMapValues(Map<String, String> map) {
    if (map == null || map.isEmpty()) {
      return map;
    }
    Map<String, String> decrypted = new LinkedHashMap<>(map.size());
    for (Map.Entry<String, String> entry : map.entrySet()) {
      decrypted.put(
          entry.getKey(), entry.getValue() != null ? decryptText(entry.getValue()) : null);
    }
    return Collections.unmodifiableMap(decrypted);
  }

  /**
   * Decrypts any {@code rc1.*} / {@code rc1z.*} envelopes embedded inside a composite text string
   * (for example Athena's concatenated {@code "User: rc1... | Agent: rc1..."} context lines).
   */
  public String decryptEmbeddedEnvelopes(String composite) {
    if (composite == null || composite.isEmpty() || !composite.contains("rc1")) {
      return composite;
    }
    Matcher matcher = EMBEDDED_ENVELOPE_PATTERN.matcher(composite);
    StringBuilder sb = null;
    int lastEnd = 0;
    while (matcher.find()) {
      String candidate = matcher.group(1);
      String replacement = candidate;
      if (isEncryptedEnvelope(candidate)) {
        try {
          String plain = openEnvelope(candidate);
          replacement = extractDisplayTextIfContractJson(plain);
        } catch (RuntimeException ignored) {
          replacement = candidate;
        }
      }
      if (sb == null) {
        sb = new StringBuilder(composite.length());
      }
      sb.append(composite, lastEnd, matcher.start()).append(replacement);
      lastEnd = matcher.end();
    }
    if (sb == null) {
      return composite;
    }
    sb.append(composite, lastEnd, composite.length());
    return sb.toString();
  }

  /**
   * Checks whether {@code value} is a structurally valid {@code rc1.*} or {@code rc1z.*} string.
   */
  public static boolean isEncryptedEnvelope(String value) {
    if (value == null || value.length() < 44) {
      return false;
    }
    if (!value.startsWith("rc1.") && !value.startsWith("rc1z.")) {
      return false;
    }
    int firstDot = value.indexOf('.');
    int secondDot = value.indexOf('.', firstDot + 1);
    int thirdDot = secondDot > 0 ? value.indexOf('.', secondDot + 1) : -1;
    if (secondDot <= firstDot + 1 || thirdDot <= secondDot + 1) {
      return false;
    }
    if (value.indexOf('.', thirdDot + 1) != -1) {
      return false;
    }
    String version = value.substring(firstDot + 1, secondDot);
    String nonceB64 = value.substring(secondDot + 1, thirdDot);
    String sealedB64 = value.substring(thirdDot + 1);
    return VERSION_PATTERN.matcher(version).matches()
        && nonceB64.length() == 16
        && sealedB64.length() >= 22;
  }

  // =====================================================================
  // Key Resolution (AWS Secrets Manager + Local Fallback + Bridge)
  // =====================================================================

  private VersionedKey resolveCurrentKey() {
    long now = System.currentTimeMillis();
    VersionedKey snapshot = cachedCurrentKey;
    if (snapshot != null && now < cachedCurrentKeyExpiresAtMs) {
      return snapshot;
    }
    synchronized (currentKeyLock) {
      now = System.currentTimeMillis();
      if (cachedCurrentKey != null && now < cachedCurrentKeyExpiresAtMs) {
        return cachedCurrentKey;
      }
      VersionedKey loaded = loadCurrentFromProviderOrFallback();
      cachedCurrentKey = loaded;
      cachedCurrentKeyExpiresAtMs = now + CURRENT_KEY_TTL_MS;
      versionKeyCache.put(loaded.versionId, Arrays.copyOf(loaded.keyBytes, loaded.keyBytes.length));
      return loaded;
    }
  }

  private VersionedKey loadCurrentFromProviderOrFallback() {
    if (configuredSecretName != null && secretProvider != null) {
      try {
        FetchedVersion fetched = secretProvider.fetchCurrent(configuredSecretName);
        if (fetched == null
            || fetched.versionId() == null
            || fetched.secretString() == null
            || !VERSION_PATTERN.matcher(fetched.versionId()).matches()) {
          throw new IllegalStateException("Invalid response from Secrets Manager");
        }
        byte[] keyBytes = parseSecretKeyBytes(fetched.secretString());
        return new VersionedKey(fetched.versionId(), keyBytes);
      } catch (RuntimeException ex) {
        if (awsStrict || fallbackLocalKey == null) {
          throw new IllegalStateException(
              "Failed to load encryption key from AWS Secrets Manager", ex);
        }
        logger.warn(
            "AWS Secrets Manager unavailable for '{}'; falling back to local encryption key",
            configuredSecretName);
      }
    }
    if (fallbackLocalKey == null) {
      throw new IllegalStateException("No encryption key configured");
    }
    return new VersionedKey(
        LOCAL_VERSION_ID, Arrays.copyOf(fallbackLocalKey, fallbackLocalKey.length));
  }

  private byte[] resolveKeyForVersion(String versionId) {
    byte[] cached = versionKeyCache.get(versionId);
    if (cached != null) {
      return cached;
    }

    if (LOCAL_VERSION_ID.equals(versionId)) {
      if (explicitLocalKey != null) {
        versionKeyCache.put(
            LOCAL_VERSION_ID, Arrays.copyOf(explicitLocalKey, explicitLocalKey.length));
        return explicitLocalKey;
      }
      VersionedKey current = resolveCurrentKey();
      versionKeyCache.put(
          LOCAL_VERSION_ID, Arrays.copyOf(current.keyBytes, current.keyBytes.length));
      return current.keyBytes;
    }

    if (configuredSecretName != null && secretProvider != null) {
      FetchedVersion fetched = secretProvider.fetchVersion(configuredSecretName, versionId);
      if (fetched == null || fetched.secretString() == null) {
        throw new IllegalStateException("Key version not found: " + versionId);
      }
      byte[] keyBytes = parseSecretKeyBytes(fetched.secretString());
      versionKeyCache.put(versionId, Arrays.copyOf(keyBytes, keyBytes.length));
      return keyBytes;
    }

    throw new IllegalStateException(
        "Cannot resolve non-local key version '"
            + versionId
            + "' without REDCRYPT_SECRET_NAME configured");
  }

  // =====================================================================
  // Envelope & Cryptographic Primitives
  // =====================================================================

  private String openEnvelope(String envelope) {
    int firstDot = envelope.indexOf('.');
    int secondDot = envelope.indexOf('.', firstDot + 1);
    int thirdDot = envelope.indexOf('.', secondDot + 1);
    if (firstDot <= 0 || secondDot <= firstDot + 1 || thirdDot <= secondDot + 1) {
      throw new IllegalArgumentException("Invalid rc1 envelope format");
    }
    String prefix = envelope.substring(0, firstDot);
    String versionId = envelope.substring(firstDot + 1, secondDot);
    String nonceB64 = envelope.substring(secondDot + 1, thirdDot);
    String sealedB64 = envelope.substring(thirdDot + 1);

    if (!PREFIX_V1.equals(prefix) && !PREFIX_GZIP_V1.equals(prefix)) {
      throw new IllegalArgumentException("Unsupported envelope prefix: " + prefix);
    }
    if (!VERSION_PATTERN.matcher(versionId).matches()) {
      throw new IllegalArgumentException("Invalid key version in envelope");
    }

    byte[] nonce = base64UrlDecodeStrict(nonceB64);
    byte[] sealed = base64UrlDecodeStrict(sealedB64);
    if (nonce.length != NONCE_LEN_BYTES || sealed.length < GCM_TAG_LEN_BYTES) {
      throw new IllegalArgumentException("Invalid nonce or ciphertext length in envelope");
    }

    byte[] keyBytes = resolveKeyForVersion(versionId);
    byte[] aad = (prefix + "." + versionId).getBytes(StandardCharsets.UTF_8);
    byte[] opened = aesGcmOpen(keyBytes, nonce, sealed, aad);
    byte[] utf8Bytes = PREFIX_GZIP_V1.equals(prefix) ? gunzip(opened) : opened;
    return decodeUtf8Strict(utf8Bytes);
  }

  private static String buildEnvelope(
      String prefix, String versionId, byte[] nonce, byte[] sealed) {
    Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
    return prefix
        + "."
        + versionId
        + "."
        + enc.encodeToString(nonce)
        + "."
        + enc.encodeToString(sealed);
  }

  private static byte[] aesGcmSeal(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad) {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.ENCRYPT_MODE,
          new SecretKeySpec(key, "AES"),
          new GCMParameterSpec(GCM_TAG_LEN_BITS, nonce));
      cipher.updateAAD(aad);
      return cipher.doFinal(plaintext);
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("AES-256-GCM encryption failed", ex);
    }
  }

  private static byte[] aesGcmOpen(byte[] key, byte[] nonce, byte[] sealed, byte[] aad) {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
          Cipher.DECRYPT_MODE,
          new SecretKeySpec(key, "AES"),
          new GCMParameterSpec(GCM_TAG_LEN_BITS, nonce));
      cipher.updateAAD(aad);
      return cipher.doFinal(sealed);
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("AES-256-GCM authentication/decryption failed", ex);
    }
  }

  private static byte[] gzip(byte[] input) {
    ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(256, input.length / 4));
    try (GZIPOutputStream gzos = new GZIPOutputStream(baos)) {
      gzos.write(input);
    } catch (IOException ex) {
      throw new IllegalStateException("GZIP compression failed", ex);
    }
    return baos.toByteArray();
  }

  private static byte[] gunzip(byte[] compressed) {
    ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(512, compressed.length * 4));
    byte[] buffer = new byte[16_384];
    try (GZIPInputStream gzis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
      int read;
      while ((read = gzis.read(buffer)) != -1) {
        baos.write(buffer, 0, read);
      }
    } catch (IOException ex) {
      throw new IllegalStateException("GZIP decompression failed", ex);
    }
    return baos.toByteArray();
  }

  private static String tryExtractJsonbEnvelope(String json) {
    if (json == null) {
      return null;
    }
    String trimmed = json.trim();
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}") || !trimmed.contains("\"_rc\"")) {
      return null;
    }
    try {
      JSONObject obj = new JSONObject(trimmed);
      if (obj.length() == 1 && obj.has(JSONB_WRAPPER_KEY)) {
        String candidate = obj.optString(JSONB_WRAPPER_KEY, null);
        if (isEncryptedEnvelope(candidate)) {
          return candidate;
        }
      }
    } catch (RuntimeException ignored) {
      return null;
    }
    return null;
  }

  private static String extractDisplayTextIfContractJson(String plain) {
    if (plain == null) {
      return null;
    }
    String trimmed = plain.trim();
    if (!trimmed.startsWith("{") || !trimmed.contains("displayText")) {
      return plain;
    }
    try {
      JSONObject root = new JSONObject(trimmed);
      JSONObject payload = root.optJSONObject("payload");
      if (payload != null) {
        String dt = payload.optString("displayText", null);
        if (dt != null && !dt.isBlank()) {
          return dt.trim();
        }
      }
    } catch (RuntimeException ignored) {
      // Return raw decrypted text when not a contract JSON object
    }
    return plain;
  }

  private static byte[] parseSecretKeyBytes(String secretPayload) {
    if (secretPayload == null || secretPayload.isBlank()) {
      throw new IllegalArgumentException("Secret payload cannot be empty");
    }
    String trimmed = secretPayload.trim();
    if (!trimmed.startsWith("{")) {
      return decodeHexKey(trimmed);
    }
    JSONObject obj = new JSONObject(trimmed);
    String alg = obj.optString("encryptAlg", null);
    if (!ALGORITHM.equals(alg)) {
      throw new IllegalArgumentException("Unsupported encryptAlg in secret JSON");
    }
    String hexKey = obj.optString("encryptKey", null);
    if (hexKey == null || obj.length() != 2) {
      throw new IllegalArgumentException(
          "Canonical RedCrypt secret JSON must contain only encryptAlg and encryptKey");
    }
    return decodeHexKey(hexKey);
  }

  private static byte[] decodeHexKey(String hex) {
    if (hex == null || hex.length() != KEY_LEN_BYTES * 2) {
      throw new IllegalArgumentException("Encryption key hex must be exactly 64 hex characters");
    }
    byte[] out = new byte[KEY_LEN_BYTES];
    for (int i = 0; i < KEY_LEN_BYTES; i++) {
      int hi = Character.digit(hex.charAt(i * 2), 16);
      int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
      if (hi < 0 || lo < 0) {
        throw new IllegalArgumentException("Encryption key contains non-hexadecimal characters");
      }
      out[i] = (byte) ((hi << 4) | lo);
    }
    return out;
  }

  private static byte[] base64UrlDecodeStrict(String b64) {
    if (b64 == null || b64.isEmpty() || (b64.length() % 4) == 1) {
      throw new IllegalArgumentException("Invalid unpadded Base64URL input");
    }
    byte[] decoded = Base64.getUrlDecoder().decode(b64);
    String reencoded = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded);
    if (!reencoded.equals(b64)) {
      throw new IllegalArgumentException("Non-canonical Base64URL input");
    }
    return decoded;
  }

  private static String decodeUtf8Strict(byte[] bytes) {
    CharsetDecoder decoder =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
    try {
      return decoder.decode(ByteBuffer.wrap(bytes)).toString();
    } catch (CharacterCodingException ex) {
      throw new IllegalStateException("Decrypted payload is not valid UTF-8", ex);
    }
  }

  private static String resolveConfig(String sysProp, String envVar, String defaultVal) {
    String prop = System.getProperty(sysProp);
    if (prop != null && !prop.isBlank()) {
      return prop.trim();
    }
    String env = System.getenv(envVar);
    if (env != null && !env.isBlank()) {
      return env.trim();
    }
    try {
      String fromFile = PropertiesHelper.getInstance().getValue(sysProp.replace('.', '_'));
      if (fromFile != null && !fromFile.isBlank()) {
        return fromFile.trim();
      }
    } catch (RuntimeException ignored) {
      // PropertiesHelper is optional outside ADK runtime
    }
    return defaultVal;
  }

  // =====================================================================
  // AWS Secrets Manager Provider
  // =====================================================================

  private static final class AwsSecretsManagerProvider implements SecretProvider {
    private final String region;
    private volatile SecretsManagerClient client;

    AwsSecretsManagerProvider(String region) {
      this.region = region;
    }

    private SecretsManagerClient client() {
      if (client == null) {
        synchronized (this) {
          if (client == null) {
            SecretsManagerClientBuilder builder =
                SecretsManagerClient.builder()
                    .overrideConfiguration(
                        cfg ->
                            cfg.apiCallTimeout(Duration.ofSeconds(5))
                                .apiCallAttemptTimeout(Duration.ofSeconds(5)));
            if (region != null && !region.isEmpty()) {
              builder.region(Region.of(region));
            }
            client = builder.build();
          }
        }
      }
      return client;
    }

    @Override
    public FetchedVersion fetchCurrent(String secretId) {
      GetSecretValueResponse resp =
          client()
              .getSecretValue(
                  GetSecretValueRequest.builder()
                      .secretId(secretId)
                      .versionStage("AWSCURRENT")
                      .build());
      return new FetchedVersion(resp.versionId(), resp.secretString());
    }

    @Override
    public FetchedVersion fetchVersion(String secretId, String versionId) {
      GetSecretValueResponse resp =
          client()
              .getSecretValue(
                  GetSecretValueRequest.builder().secretId(secretId).versionId(versionId).build());
      return new FetchedVersion(resp.versionId(), resp.secretString());
    }
  }
}

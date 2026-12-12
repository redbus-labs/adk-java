package com.google.adk.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

class DbCryptoTest {

  private static final String KEY_1_JSON =
      "{\"encryptAlg\":\"aes_256_gcm\","
          + "\"encryptKey\":\"00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff\"}";
  private static final String KEY_2_JSON =
      "{\"encryptAlg\":\"aes_256_gcm\","
          + "\"encryptKey\":\"ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100\"}";

  @Test
  void textRoundTripProducesRandomizedRc1EnvelopesAndIsIdempotent() {
    DbCrypto crypto = DbCrypto.createCustom(true, null, false, null, KEY_1_JSON);
    String plain = "My name is Rahul, my ph no is 9876543210, unicode: नमस्ते 🚀";

    String env1 = crypto.encryptText(plain);
    String env2 = crypto.encryptText(plain);

    assertTrue(env1.startsWith("rc1.local."));
    assertTrue(env2.startsWith("rc1.local."));
    assertNotEquals(env1, env2, "Fresh CSPRNG nonce must make repeated encryptions distinct");
    assertEquals(env1, crypto.encryptText(env1), "encryptText must be idempotent on envelopes");

    assertEquals(plain, crypto.decryptText(env1));
    assertEquals(plain, crypto.decryptText(env2));
    assertNull(crypto.decryptText(null));
    assertEquals("", crypto.decryptText(""));
  }

  @Test
  void legacyPlaintextDualReadNeverBreaksExistingDatabaseRows() {
    DbCrypto crypto = DbCrypto.createCustom(true, null, false, null, KEY_1_JSON);

    assertEquals("legacy unencrypted text", crypto.decryptText("legacy unencrypted text"));
    String legacyJson = "{\"fromCityName\":\"Bangalore\",\"toCityName\":\"Chennai\"}";
    assertEquals(legacyJson, crypto.decryptJsonb(legacyJson));
  }

  @Test
  void jsonbWrapperProducesPureEncryptedJsonWithZeroPlaintextKeys() {
    DbCrypto crypto = DbCrypto.createCustom(true, null, false, null, KEY_1_JSON);
    String originalState =
        "{\"selectedLanguage\":\"hi\",\"userQuery\":\"call me on 9070881234\",\"count\":3}";

    String wrapped = crypto.encryptJsonb(originalState);
    JSONObject parsed = new JSONObject(wrapped);
    assertEquals(1, parsed.length(), "JSONB wrapper must only contain _rc and zero plaintext keys");
    assertTrue(parsed.getString("_rc").startsWith("rc1.local."));

    // Simulate PostgreSQL JSONB::text formatting with spaces around ':'
    String postgresFormatted = "{ \"_rc\" : \"" + parsed.getString("_rc") + "\" }";
    assertEquals(originalState, crypto.decryptJsonb(postgresFormatted));
    assertEquals(wrapped, crypto.encryptJsonb(wrapped), "encryptJsonb must be idempotent");
  }

  @Test
  void thirtyTwoMegabytePayloadCompressesAndRoundTripsWithoutSizeLimits() {
    DbCrypto crypto = DbCrypto.createCustom(true, null, false, null, KEY_1_JSON);

    String unit =
        "{\"routeId\":\"123456\",\"operator\":\"SRS Travels\",\"passenger\":\"Rahul Kumar\","
            + "\"phone\":\"9876543210\",\"seats\":[\"L1\",\"L2\",\"U3\",\"U4\"],\"price\":1250},";
    int targetBytes = 32 * 1024 * 1024;
    int count = (targetBytes / unit.length()) + 10;
    StringBuilder sb = new StringBuilder(targetBytes + 1024);
    sb.append("{\"trips\":[");
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(unit, 0, unit.length() - 1);
    }
    sb.append("]}");
    String hugeJson = sb.toString();
    assertTrue(hugeJson.length() > 32 * 1024 * 1024);

    String encryptedJsonb = crypto.encryptJsonb(hugeJson);
    assertTrue(encryptedJsonb.contains("rc1z.local."));
    assertTrue(
        encryptedJsonb.length() < hugeJson.length() / 5,
        "GZIP-before-encrypt must dramatically shrink 32MB JSON instead of bloating DB/Kafka");

    String decrypted = crypto.decryptJsonb(encryptedJsonb);
    assertEquals(hugeJson, decrypted);
  }

  @Test
  void universalKeyBridgeDecryptsLocalRowsAfterMigratingSameKeyToAwsSecretsManager() {
    DbCrypto localCrypto = DbCrypto.createCustom(true, null, false, null, KEY_1_JSON);
    String localCipherText = localCrypto.encryptText("chat message stored during local phase");
    String localJsonb = localCrypto.encryptJsonb("{\"mriSessionId\":\"sess-99\"}");
    assertTrue(localCipherText.startsWith("rc1.local."));

    AtomicInteger currentCalls = new AtomicInteger();
    DbCrypto.SecretProvider mockAws =
        new DbCrypto.SecretProvider() {
          @Override
          public DbCrypto.FetchedVersion fetchCurrent(String secretId) {
            currentCalls.incrementAndGet();
            return new DbCrypto.FetchedVersion("aws-ver-uuid-001", KEY_1_JSON);
          }

          @Override
          public DbCrypto.FetchedVersion fetchVersion(String secretId, String versionId) {
            if ("aws-ver-uuid-001".equals(versionId)) {
              return new DbCrypto.FetchedVersion("aws-ver-uuid-001", KEY_1_JSON);
            }
            throw new IllegalStateException("ResourceNotFoundException: " + versionId);
          }
        };

    DbCrypto awsCrypto = DbCrypto.createCustom(true, "rae-prod-crypto-key", true, mockAws, null);

    String newAwsCipher = awsCrypto.encryptText("new message in aws phase");
    assertTrue(newAwsCipher.startsWith("rc1.aws-ver-uuid-001."));
    assertEquals("new message in aws phase", awsCrypto.decryptText(newAwsCipher));

    assertEquals("chat message stored during local phase", awsCrypto.decryptText(localCipherText));
    assertEquals("{\"mriSessionId\":\"sess-99\"}", awsCrypto.decryptJsonb(localJsonb));
    assertEquals(1, currentCalls.get(), "Current key must be cached in memory");
  }

  @Test
  void awsRotationKeepsHistoricalVersionsDecryptableAndFallbackWorksWhenAwsDown() {
    DbCrypto.SecretProvider rotatedAws =
        new DbCrypto.SecretProvider() {
          @Override
          public DbCrypto.FetchedVersion fetchCurrent(String secretId) {
            return new DbCrypto.FetchedVersion("v2-rotated", KEY_2_JSON);
          }

          @Override
          public DbCrypto.FetchedVersion fetchVersion(String secretId, String versionId) {
            if ("v1-old".equals(versionId)) {
              return new DbCrypto.FetchedVersion("v1-old", KEY_1_JSON);
            }
            if ("v2-rotated".equals(versionId)) {
              return new DbCrypto.FetchedVersion("v2-rotated", KEY_2_JSON);
            }
            throw new IllegalStateException("Unknown version");
          }
        };

    DbCrypto v1Writer =
        DbCrypto.createCustom(
            true,
            "rae-key",
            true,
            new DbCrypto.SecretProvider() {
              @Override
              public DbCrypto.FetchedVersion fetchCurrent(String secretId) {
                return new DbCrypto.FetchedVersion("v1-old", KEY_1_JSON);
              }

              @Override
              public DbCrypto.FetchedVersion fetchVersion(String secretId, String versionId) {
                return new DbCrypto.FetchedVersion("v1-old", KEY_1_JSON);
              }
            },
            null);
    String oldEnv = v1Writer.encryptText("encrypted before key rotation");

    DbCrypto rotatedReader = DbCrypto.createCustom(true, "rae-key", true, rotatedAws, KEY_1_JSON);
    String newEnv = rotatedReader.encryptText("encrypted after rotation");
    assertTrue(newEnv.startsWith("rc1.v2-rotated."));
    assertEquals("encrypted before key rotation", rotatedReader.decryptText(oldEnv));
    assertEquals("encrypted after rotation", rotatedReader.decryptText(newEnv));

    DbCrypto fallbackCrypto =
        DbCrypto.createCustom(
            true,
            "unreachable-secret",
            false,
            new DbCrypto.SecretProvider() {
              @Override
              public DbCrypto.FetchedVersion fetchCurrent(String secretId) {
                throw new RuntimeException("AWS unreachable");
              }

              @Override
              public DbCrypto.FetchedVersion fetchVersion(String secretId, String versionId) {
                throw new RuntimeException("AWS unreachable");
              }
            },
            KEY_1_JSON);
    String fbEnv = fallbackCrypto.encryptText("local fallback works");
    assertTrue(fbEnv.startsWith("rc1.local."));
    assertEquals("local fallback works", fallbackCrypto.decryptText(fbEnv));
  }

  @Test
  void tamperedEnvelopeFailsAuthentication() {
    DbCrypto crypto = DbCrypto.createCustom(true, null, false, null, KEY_1_JSON);
    String env = crypto.encryptText("sensitive payload");
    char last = env.charAt(env.length() - 1);
    String tampered = env.substring(0, env.length() - 1) + (last == 'A' ? 'B' : 'A');
    assertThrows(IllegalStateException.class, () -> crypto.decryptText(tampered));
  }

  @Test
  void mapAndEmbeddedEnvelopesDecryptCleanly() {
    DbCrypto crypto = DbCrypto.createCustom(true, null, false, null, KEY_1_JSON);

    Map<String, String> meta = new LinkedHashMap<>();
    meta.put("eventType", "USER_QUERY");
    meta.put("hash", "123456789");

    Map<String, String> encMeta = crypto.encryptMapValues(meta);
    assertTrue(DbCrypto.isEncryptedEnvelope(encMeta.get("eventType")));
    assertFalse(DbCrypto.isEncryptedEnvelope("eventType"));
    assertEquals(meta, crypto.decryptMapValues(encMeta));

    String u1 = crypto.encryptText("Show AC sleeper buses");
    String a1 = crypto.encryptText("{\"payload\":{\"displayText\":\"Found 12 AC sleeper buses\"}}");
    String composite = "User: " + u1 + " | Agent: " + a1;
    assertEquals(
        "User: Show AC sleeper buses | Agent: Found 12 AC sleeper buses",
        crypto.decryptEmbeddedEnvelopes(composite));
  }
}

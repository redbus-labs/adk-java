package com.google.adk.models.failover.redis;

import com.google.adk.models.failover.CircuitBreaker;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.Protocol.Command;
import redis.clients.jedis.params.ZAddParams;

/**
 * Model health in Redis, shared by model name across applications using the same database. Session
 * assignment and recovery sampling belong to SessionRoutingStore.
 */
public class DragonflyCircuitBreaker implements CircuitBreaker {
  private static final Logger logger = LoggerFactory.getLogger(DragonflyCircuitBreaker.class);
  private static final long TRANSITION_RETENTION_SECONDS = TimeUnit.DAYS.toSeconds(7);
  private static final DateTimeFormatter TRANSITION_TIMESTAMP_FORMAT =
      DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSSSSS 'IST' (XXX)", Locale.ROOT)
          .withZone(ZoneId.of("Asia/Kolkata"));
  private final Supplier<Jedis> connector;
  private final long windowSeconds;
  private final long failureThreshold;
  private final long recoverySuccessThreshold;

  /**
   * Borrows connections from an application-owned pool. Closing a borrowed Jedis resource returns
   * it to that pool; this breaker never creates or closes the pool itself.
   */
  public DragonflyCircuitBreaker(
      Supplier<Jedis> connector, long windowSeconds, long failureThreshold) {
    this(connector, windowSeconds, failureThreshold, 2);
  }

  public DragonflyCircuitBreaker(
      Supplier<Jedis> connector,
      long windowSeconds,
      long failureThreshold,
      long recoverySuccessThreshold) {
    if (windowSeconds <= 0
        || windowSeconds > Long.MAX_VALUE / 2
        || failureThreshold < 0
        || recoverySuccessThreshold <= 0) {
      throw new IllegalArgumentException("Invalid failure window, threshold or recovery threshold");
    }
    this.connector = Objects.requireNonNull(connector);
    this.windowSeconds = windowSeconds;
    this.failureThreshold = failureThreshold;
    this.recoverySuccessThreshold = recoverySuccessThreshold;
  }

  /** Missing state is healthy. A Redis outage must not prevent a model call. */
  @Override
  public boolean isHealthy(String modelName) {
    try (Jedis jedis = connector.get()) {
      return !"1".equals(jedis.hget(keys(modelName).get(2), "open"));
    } catch (RuntimeException error) {
      logger.warn("Could not check circuit; allowing model={}", modelName, error);
      return true;
    }
  }

  @Override
  public void onSuccess(String modelName, String attemptId) {
    record(modelName, attemptId, true);
  }

  @Override
  public void onFailure(String modelName, String attemptId) {
    record(modelName, attemptId, false);
  }

  /** Direct Redis commands are best-effort; concurrent outcomes may interleave. */
  private void record(String modelName, String attemptId, boolean success) {
    try (Jedis jedis = connector.get()) {
      List<String> keys = keys(modelName);
      // Dragonfly may return TIME as integers; Redis normally returns bulk strings.
      double now = serverTime(jedis);
      pruneTransitions(jedis, modelName, now);
      double cutoff = now - windowSeconds;
      jedis.zremrangeByScore(keys.get(0), Double.NEGATIVE_INFINITY, cutoff);
      jedis.zremrangeByScore(keys.get(1), Double.NEGATIVE_INFINITY, cutoff);
      String history = keys.get(success ? 1 : 0);
      long added = jedis.zadd(history, now, attemptId, ZAddParams.zAddParams().nx());
      jedis.expire(keys.get(0), windowSeconds * 2);
      jedis.expire(keys.get(1), windowSeconds * 2);
      if (added == 0) return; // Do not count duplicate notifications twice in the same history.
      boolean open = "1".equals(jedis.hget(keys.get(2), "open"));
      long count = jedis.zcount(history, cutoff, now);
      if ((!success && !open && count > failureThreshold)
          || (success && open && count >= recoverySuccessThreshold)) {
        jedis.hset(keys.get(2), "open", success ? "0" : "1");
        jedis.del(keys.get(0), keys.get(1));
        String transitionKey = transitionKeys(modelName).get(success ? 1 : 0);
        String timestampIst = transitionTimestampIst(now);
        jedis.zadd(
            transitionKey, now, timestampIst + " | " + attemptId, ZAddParams.zAddParams().nx());
        jedis.expire(transitionKey, TRANSITION_RETENTION_SECONDS);
        logger.info(
            "Circuit transition: model={}, state={}, outcome={}, windowSeconds={}, timestampIst={}",
            modelName,
            success ? "CLOSED" : "OPEN",
            success ? "SUCCESS" : "FAILURE",
            windowSeconds,
            timestampIst);
      }
    } catch (RuntimeException error) {
      logger.warn(
          "Could not record circuit outcome: model={}, success={}", modelName, success, error);
    }
  }

  /**
   * Opening timestamps in ascending order, in Redis TIME seconds (including fractional seconds).
   */
  public List<Double> openTimestamps(String modelName) {
    return transitionTimestamps(modelName, 0);
  }

  /**
   * Closing timestamps in ascending order, in Redis TIME seconds (including fractional seconds).
   */
  public List<Double> closeTimestamps(String modelName) {
    return transitionTimestamps(modelName, 1);
  }

  private List<Double> transitionTimestamps(String modelName, int index) {
    try (Jedis jedis = connector.get()) {
      pruneTransitions(jedis, modelName, serverTime(jedis));
      return jedis.zrangeWithScores(transitionKeys(modelName).get(index), 0, -1).stream()
          .map(tuple -> tuple.getScore())
          .toList();
    } catch (RuntimeException error) {
      logger.warn("Could not read circuit transition history: model={}", modelName, error);
      return List.of();
    }
  }

  private static String transitionTimestampIst(double epochSeconds) {
    long seconds = (long) epochSeconds;
    long micros = Math.round((epochSeconds - seconds) * 1_000_000);
    return TRANSITION_TIMESTAMP_FORMAT.format(Instant.ofEpochSecond(seconds, micros * 1_000));
  }

  private static double serverTime(Jedis jedis) {
    List<?> time = (List<?>) jedis.sendCommand(Command.TIME);
    return number(time.get(0)) + number(time.get(1)) / 1_000_000.0;
  }

  private static void pruneTransitions(Jedis jedis, String modelName, double now) {
    for (String key : transitionKeys(modelName)) {
      jedis.zremrangeByScore(key, Double.NEGATIVE_INFINITY, now - TRANSITION_RETENTION_SECONDS);
    }
  }

  /**
   * Separate open and close histories. Scores remain Redis server epoch seconds for ordering and
   * retention; members contain a readable IST timestamp followed by the attempt ID, preserving
   * distinct transitions at the same timestamp. Existing attempt-ID-only members remain readable
   * through the numeric timestamp APIs. Entries are pruned after seven days on outcome updates and
   * history reads; inactive keys expire seven days after their last entry.
   */
  public static List<String> transitionKeys(String modelName) {
    String stateKey = keys(modelName).get(2);
    String base = stateKey.substring(0, stateKey.length() - "_STATE".length());
    return List.of(base + "_OPEN_TIMESTAMPS", base + "_CLOSE_TIMESTAMPS");
  }

  private static double number(Object value) {
    return Double.parseDouble(
        value instanceof byte[] bytes
            ? new String(bytes, StandardCharsets.UTF_8)
            : value.toString());
  }

  /** Returns failure, success and state keys for model-health diagnostics. */
  public static List<String> keys(String modelName) {
    Objects.requireNonNull(modelName, "modelName");
    if (modelName.isBlank() || modelName.indexOf('{') >= 0 || modelName.indexOf('}') >= 0) {
      throw new IllegalArgumentException(
          "Model name must be nonblank and cannot contain Redis hash-tag braces");
    }
    String base = "adk:llm:{" + modelName + "}";
    return List.of(base + "_FAILED", base + "_SUCCESS", base + "_STATE");
  }
}

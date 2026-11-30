/*
 * Copyright 2025 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.models.failover;

import com.google.adk.agents.InvocationContext;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.models.errors.LlmError;
import com.google.adk.models.errors.LlmErrorClassifier;
import com.google.adk.models.errors.LlmFailureCategory;
import com.google.adk.models.errors.LlmHttpException;
import com.google.adk.models.failover.SessionRoutingStore.Assignment;
import com.google.adk.models.failover.SessionRoutingStore.SessionRoutingKey;
import com.google.common.base.Suppliers;
import com.google.genai.types.Content;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Flowable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A {@link BaseLlm} decorator that wraps a primary model plus an ordered list of fallback models
 * and transparently fails over between them, in the same spirit as a Java fallback-API chain.
 *
 * <p>Key properties:
 *
 * <ul>
 *   <li><b>Session routing.</b> Two shared caches retain ADK session/agent offsets for ten minutes.
 *       New sessions use configurable health-based probabilities (by default, 100% primary while
 *       healthy and 5% primary while unhealthy). A successful failover pins the session to that
 *       fallback.
 *   <li><b>Lazy failover.</b> After the session's starting model, further fallbacks are attempted
 *       lazily on a classified, retryable failure or timeout.
 *   <li><b>Transparent to all agents.</b> Because it implements {@link BaseLlm}, any {@code
 *       LlmAgent} (including those inside {@code SequentialAgent}, {@code ParallelAgent}, {@code
 *       LoopAgent} or custom orchestrators) gets failover simply by resolving to a {@code
 *       FailoverLlm} instance.
 *   <li><b>Uniform failure handling.</b> Three failure shapes are normalized into one path:
 *       exceptions on the {@code Flowable}, in-band {@link LlmResponse#errorCode()} emissions, and
 *       silent empty completion (Azure/Bedrock).
 * </ul>
 *
 * <p>Streaming stops on failure once content has been forwarded, to avoid mixing different models'
 * answers or tool calls. Applications may explicitly opt into partial-stream failover through
 * {@link FailoverConfig.Builder#failoverOnPartialStream(boolean)}. Metadata-only emissions do not
 * prevent fallback.
 */
public class FailoverLlm extends BaseLlm {

  private static final Logger logger = LoggerFactory.getLogger(FailoverLlm.class);

  /** The application chooses a chain; failover never switches between chains. */
  public enum Chain {
    CONTROL,
    EXPERIMENT
  }

  private final List<FailoverModel> control;
  private final List<FailoverModel> experiment;
  private final FailoverConfig config;
  private final String routingAgentName;
  private final Supplier<String> routingChainId;
  private final Supplier<String> experimentRoutingChainId;

  private record SessionRoute(SessionRoutingKey key, Assignment assignment) {}

  /** Builds a failover chain from already-instantiated models. */
  public FailoverLlm(BaseLlm primary, BaseLlm... fallbacks) {
    this(primary, Arrays.asList(fallbacks), FailoverConfig.defaults());
  }

  /** Builds a failover chain from already-instantiated models with explicit config. */
  public FailoverLlm(BaseLlm primary, List<BaseLlm> fallbacks, FailoverConfig config) {
    this(toSuppliers(primary, fallbacks), config);
  }

  /**
   * Builds a failover chain from lazy suppliers. The first supplier is the primary; each supplier
   * is memoized so the underlying model (and its HTTP client) is built at most once.
   *
   * @param chain ordered suppliers, index 0 = primary; must be non-empty.
   * @param config failover tuning.
   */
  public FailoverLlm(List<Supplier<BaseLlm>> chain, FailoverConfig config) {
    this(chain, config, null);
  }

  /** Builds a wrapper with an explicit chain identity without resolving lazy fallbacks. */
  public FailoverLlm(List<Supplier<BaseLlm>> chain, FailoverConfig config, String routingChainId) {
    this(chain, config, null, routingChainId);
  }

  /**
   * Builds a wrapper with a configured agent name and optional ordered chain identity. The
   * configured name takes precedence over the invocation's agent name. If null, the name is
   * obtained from the invocation context. Session identity still comes from ADK's context.
   */
  public FailoverLlm(
      List<Supplier<BaseLlm>> chain,
      FailoverConfig config,
      String routingAgentName,
      String routingChainId) {
    this(toEntries(chain), List.of(), config, routingAgentName, routingChainId, null);
  }

  /** Creates two independent chains. The application supplies the selection on each call. */
  public FailoverLlm(
      List<FailoverModel> control,
      List<FailoverModel> experiment,
      FailoverConfig config,
      String routingAgentName,
      String controlChainId,
      String experimentChainId) {
    super(primaryEntryName(control));
    if (routingAgentName != null && routingAgentName.isBlank()) {
      throw new IllegalArgumentException("Routing agent name must not be blank");
    }
    this.routingAgentName = routingAgentName;
    this.control = List.copyOf(control);
    this.experiment = List.copyOf(experiment);
    this.config = config == null ? FailoverConfig.defaults() : config;
    this.routingChainId = chainIdentity(this.control, controlChainId);
    this.experimentRoutingChainId = chainIdentity(this.experiment, experimentChainId);
  }

  private static Supplier<String> chainIdentity(List<FailoverModel> entries, String identity) {
    return identity != null
        ? () -> identity
        : Suppliers.memoize(
                () ->
                    SessionRoutingStore.chainId(
                        entries.stream()
                            .map(
                                entry -> {
                                  BaseLlm candidate = entry.model();
                                  return candidate.getClass().getName() + ":" + candidate.model();
                                })
                            .toList()))
            ::get;
  }

  /** Creates one chain without losing lazy model construction. */
  public static FailoverLlm fromEntries(
      List<FailoverModel> entries, FailoverConfig config, String agentName, String chainId) {
    return new FailoverLlm(entries, List.of(), config, agentName, chainId, null);
  }

  public static FailoverLlm fromChains(
      List<FailoverModel> control,
      List<FailoverModel> experiment,
      FailoverConfig config,
      String agentName,
      String controlChainId,
      String experimentChainId) {
    if (experiment.isEmpty())
      throw new IllegalArgumentException("Experiment chain must not be empty");
    return new FailoverLlm(
        control, experiment, config, agentName, controlChainId, experimentChainId);
  }

  public static Builder builder() {
    return new Builder();
  }

  @Override
  public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
    return generateContent(llmRequest, stream, null);
  }

  @Override
  public Flowable<LlmResponse> generateContent(
      LlmRequest llmRequest, boolean stream, InvocationContext context) {
    return generateContent(llmRequest, stream, context, Chain.CONTROL);
  }

  /** Executes exactly the chain selected by the application for this call. */
  public Flowable<LlmResponse> generateContent(
      LlmRequest llmRequest, boolean stream, InvocationContext context, Chain selection) {
    Objects.requireNonNull(selection, "selection");
    List<FailoverModel> selectedChain = selection == Chain.CONTROL ? control : experiment;
    return Flowable.defer(
        () -> {
          if (selectedChain.isEmpty()) {
            return Flowable.error(
                new IllegalStateException("No models configured for " + selection));
          }
          if (selectedChain.size() == 1)
            return attempt(selectedChain, 0, llmRequest, stream, context, null);
          SessionRoutingKey key = routingKey(context, selection);
          if (key == null) return attempt(selectedChain, 0, llmRequest, stream, context, null);
          Assignment assignment =
              config
                  .sessionRoutingStore()
                  .getOrAssign(
                      key,
                      () ->
                          config
                              .circuitBreaker()
                              .map(b -> b.isHealthy(safeModelName(selectedChain, 0)))
                              .orElse(true));
          SessionRoute route = new SessionRoute(key, assignment);
          return attemptModel(
              selectedChain, assignment.offset(), llmRequest, stream, context, true, route);
        });
  }

  private SessionRoutingKey routingKey(InvocationContext context, Chain selection) {
    String sessionId = routingSessionId(context);
    if (sessionId == null) return null;
    String agentName =
        routingAgentName != null
            ? routingAgentName
            : context.agent() == null ? null : context.agent().name();
    if (agentName == null || agentName.isBlank()) return null;
    String chainId =
        selection == Chain.CONTROL ? routingChainId.get() : experimentRoutingChainId.get();
    // Keep legacy single-chain keys; namespace dual-chain assignments even for identical IDs.
    if (!experiment.isEmpty())
      chainId = SessionRoutingStore.chainId(List.of(selection.name(), chainId));
    return new SessionRoutingKey(
        Objects.toString(context.session().appName(), ""), sessionId, agentName, chainId);
  }

  private static String routingSessionId(InvocationContext context) {
    if (context == null || context.session() == null) {
      return null;
    }
    String id = context.session().id();
    return id == null || id.isBlank() ? null : id;
  }

  private Flowable<LlmResponse> attempt(
      List<FailoverModel> selectedChain,
      int index,
      LlmRequest llmRequest,
      boolean stream,
      InvocationContext context,
      SessionRoute route) {
    return Flowable.defer(
        () -> attemptModel(selectedChain, index, llmRequest, stream, context, false, route));
  }

  private Flowable<LlmResponse> attemptModel(
      List<FailoverModel> selectedChain,
      int index,
      LlmRequest llmRequest,
      boolean stream,
      InvocationContext context,
      boolean sessionAssigned,
      SessionRoute route) {
    final int attemptIndex = index;
    final String attemptModel = safeModelName(selectedChain, attemptIndex);

    final CircuitBreaker breaker = config.circuitBreaker().orElse(null);
    if (breaker != null) {
      if (!sessionAssigned && !breaker.isHealthy(attemptModel)) {
        boolean hasNext = attemptIndex + 1 < selectedChain.size();
        if (hasNext) {
          return attempt(selectedChain, attemptIndex + 1, llmRequest, stream, context, route);
        } else {
          LlmError cbError =
              LlmError.builder(attemptModel)
                  .category(LlmFailureCategory.UNAVAILABLE)
                  .message("Model skipped because its circuit is open: " + attemptModel)
                  .build();
          LlmCallMetrics.recordExhausted(
              cbError, safeModelName(selectedChain, 0), selectedChain.size());
          IllegalStateException unavailable =
              new IllegalStateException(
                  "All models in failover chain are exhausted or inactive (circuit breaker open): "
                      + attemptModel);
          LlmCallMetrics.recordUnavailable(context, unavailable);
          return Flowable.error(unavailable);
        }
      }
    }

    final String attemptId = UUID.randomUUID().toString();
    final AtomicBoolean failed = new AtomicBoolean(false);
    final AtomicBoolean receivedResponse = new AtomicBoolean(false);
    final AtomicBoolean emittedContent = new AtomicBoolean(false);
    final BaseLlm attemptLlm = resolve(selectedChain, attemptIndex);
    LlmCallMetrics.recordAttemptStart(context, attemptLlm.model());

    // IMPORTANT: Ensure the per-attempt request's model name matches the model being invoked.
    //
    // Many call sites set LlmRequest.model() (e.g. to the current model's name). Without rewriting
    // this field, a cross-provider failover chain can accidentally call the fallback provider with
    // the primary provider's model identifier (e.g. Azure deployment name leaking into Gemini),
    // leading to confusing "model not found" errors on the fallback attempt.
    Flowable<LlmResponse> flow =
        selectedChain
            .get(attemptIndex)
            .prepare(llmRequest, context)
            .flatMapPublisher(
                attemptRequest ->
                    Flowable.defer(
                        () -> attemptLlm.generateContent(attemptRequest, stream, context)));

    // 1) Convert in-band error responses (errorCode set) into exceptions so they share the failover
    // path with thrown errors. Also stamp modelVersion when the provider omits it (Azure/Bedrock)
    // so downstream token logging (rae_tokens) records the model that actually ran.
    flow =
        flow.concatMapSingle(
            response -> {
              Completable notification = Completable.complete();
              Optional<LlmError> inBandError =
                  LlmErrorClassifier.classifyInBand(attemptModel, response);
              if (inBandError.isPresent()) {
                LlmError error = inBandError.get();
                if (config.shouldFailover(error)) {
                  throw new InBandFailureException(error);
                }
                if (failed.compareAndSet(false, true)) {
                  recordOutcome(breaker, attemptModel, attemptId, false);
                  LlmCallMetrics.recordFailure(
                      error, attemptIndex, safeModelName(selectedChain, 0));
                  LlmCallMetrics.recordAttemptFailure(context, error);
                  notification = notifyAttemptFailure(context, attemptIndex);
                }
              }
              LlmResponse result =
                  response.modelVersion().map(String::isBlank).orElse(true)
                      ? response.toBuilder().modelVersion(attemptModel).build()
                      : response;
              return notification.andThen(io.reactivex.rxjava3.core.Single.just(result));
            });

    // 2) Treat silent empty completion (e.g. Azure/Bedrock non-2xx) as a failure.
    if (config.treatEmptyResponseAsFailure()) {
      flow =
          flow.switchIfEmpty(
              Flowable.error(
                  () ->
                      new LlmHttpException(
                          -1, "Model returned an empty response: " + attemptModel, null)));
    }

    // 3) Latency budget -> TimeoutException -> classified as TIMEOUT.
    if (config.isTimeoutEnabled()) {
      flow = flow.timeout(config.attemptTimeout().toMillis(), TimeUnit.MILLISECONDS);
    }

    if (attemptIndex > 0) {
      AtomicBoolean recorded = new AtomicBoolean(false);
      flow =
          flow.doOnNext(
              response -> {
                if (recorded.compareAndSet(false, true)) {
                  LlmCallMetrics.recordFallbackSuccess(
                      attemptModel, safeModelName(selectedChain, 0), attemptIndex);
                }
              });
    }

    // Recovery requires a whole successful attempt, not a partial chunk or cancelled stream.
    flow =
        flow.doOnNext(
                response -> {
                  receivedResponse.set(true);
                  if (response
                      .content()
                      .flatMap(Content::parts)
                      .map(parts -> !parts.isEmpty())
                      .orElse(false)) {
                    emittedContent.set(true);
                  }
                })
            .doOnComplete(
                () -> {
                  if (receivedResponse.get() && !failed.get()) {
                    if (attemptIndex > 0 && route != null) {
                      config
                          .sessionRoutingStore()
                          .rememberSuccessfulFallback(
                              route.key(), route.assignment(), attemptIndex);
                    }
                    recordOutcome(breaker, attemptModel, attemptId, true);
                  }
                });

    // 5) Failover.
    return flow.onErrorResumeNext(
        throwable -> {
          LlmError error =
              throwable instanceof InBandFailureException
                  ? ((InBandFailureException) throwable).error()
                  : LlmErrorClassifier.classify(attemptModel, throwable);

          Completable notification = Completable.complete();
          if (failed.compareAndSet(false, true)) {
            notification = notifyAttemptFailure(context, attemptIndex);
            recordOutcome(breaker, attemptModel, attemptId, false);
            LlmCallMetrics.recordFailure(error, attemptIndex, safeModelName(selectedChain, 0));
            LlmCallMetrics.recordAttemptFailure(context, error);
          }

          if (stream && emittedContent.get() && !config.failoverOnPartialStream()) {
            logger.warn(
                "Not switching models after streaming content was emitted: model={}", attemptModel);
            return notification.andThen(Flowable.error(unwrapForPropagation(throwable)));
          }
          boolean hasNext = attemptIndex + 1 < selectedChain.size();
          if (hasNext && config.shouldFailover(error)) {
            return notification.andThen(
                attempt(selectedChain, attemptIndex + 1, llmRequest, stream, context, route));
          }

          if (!hasNext) {
            LlmCallMetrics.recordExhausted(
                error, safeModelName(selectedChain, 0), selectedChain.size());
          }
          // Non-retryable, or chain exhausted: propagate the original cause.
          return notification.andThen(Flowable.error(unwrapForPropagation(throwable)));
        });
  }

  private static void recordOutcome(
      CircuitBreaker breaker, String modelName, String attemptId, boolean success) {
    if (breaker == null) return;
    try {
      if (success) breaker.onSuccess(modelName, attemptId);
      else breaker.onFailure(modelName, attemptId);
    } catch (RuntimeException error) {
      // A health-store outage must not turn successful content into a provider failure.
      logger.warn(
          "Could not record circuit outcome: model={}, success={}", modelName, success, error);
    }
  }

  /**
   * Application extension point when an attempted model fails. The index is zero-based within the
   * selected chain. Includes terminal and in-band failures; skipped and cancelled attempts do not
   * invoke this hook. Applications own telemetry schemas and persistence.
   */
  protected Completable onAttemptFailure(InvocationContext context, int attemptIndex) {
    return Completable.complete();
  }

  private Completable notifyAttemptFailure(InvocationContext context, int attemptIndex) {
    return Completable.defer(() -> onAttemptFailure(context, attemptIndex))
        .doOnError(error -> logger.warn("Failed-attempt hook failed", error))
        .onErrorComplete();
  }

  @Override
  public BaseLlmConnection connect(LlmRequest llmRequest) {
    // Live/bidi failover is out of scope; delegate to the primary model.
    return resolve(control, 0).connect(control.get(0).prepare(llmRequest, null).blockingGet());
  }

  /** Returns the failover config. */
  public FailoverConfig config() {
    return config;
  }

  /** Returns the configured circuit breaker, if present. */
  public Optional<CircuitBreaker> circuitBreaker() {
    return config.circuitBreaker();
  }

  /**
   * Returns the resolved primary model instance (attempt index 0).
   *
   * <p>This is primarily intended for application-level wiring code that needs to unwrap a
   * previously-wrapped {@link FailoverLlm} without losing provider-specific identity (e.g. Azure
   * deployment names that are not valid {@link com.google.adk.models.LlmRegistry} keys by
   * themselves).
   */
  public BaseLlm primary() {
    return resolve(control, 0);
  }

  /** The ordered model names in the failover chain (primary first). For diagnostics. */
  public List<String> chainModelNames() {
    return chainModelNames(Chain.CONTROL);
  }

  public List<String> chainModelNames(Chain selection) {
    List<FailoverModel> entries = selection == Chain.CONTROL ? control : experiment;
    List<String> names = new ArrayList<>(entries.size());
    for (int i = 0; i < entries.size(); i++) names.add(safeModelName(entries, i));
    return names;
  }

  private static BaseLlm resolve(List<FailoverModel> entries, int index) {
    return Objects.requireNonNull(entries.get(index).model(), "Failover model at index " + index);
  }

  private static String safeModelName(List<FailoverModel> entries, int index) {
    try {
      return resolve(entries, index).model();
    } catch (RuntimeException e) {
      return "<unresolved-" + index + ">";
    }
  }

  private static Throwable unwrapForPropagation(Throwable throwable) {
    if (throwable instanceof InBandFailureException) {
      LlmError error = ((InBandFailureException) throwable).error();
      return error
          .cause()
          .orElseGet(() -> new IllegalStateException("LLM in-band error: " + error.message()));
    }
    return throwable;
  }

  private static List<Supplier<BaseLlm>> toSuppliers(BaseLlm primary, List<BaseLlm> fallbacks) {
    List<Supplier<BaseLlm>> suppliers = new ArrayList<>();
    suppliers.add(() -> primary);
    if (fallbacks != null) {
      for (BaseLlm fallback : fallbacks) {
        suppliers.add(() -> fallback);
      }
    }
    return suppliers;
  }

  private static List<FailoverModel> toEntries(List<Supplier<BaseLlm>> suppliers) {
    if (suppliers == null || suppliers.isEmpty()) {
      throw new IllegalArgumentException("FailoverLlm requires at least a primary model.");
    }
    return suppliers.stream()
        .map(supplier -> FailoverModel.builder().modelSupplier(supplier).build())
        .toList();
  }

  private static String primaryEntryName(List<FailoverModel> entries) {
    if (entries == null || entries.isEmpty()) {
      throw new IllegalArgumentException("FailoverLlm requires at least a primary model.");
    }
    try {
      return entries.get(0).model().model();
    } catch (RuntimeException e) {
      return "failover";
    }
  }

  /** Carries a normalized in-band {@link LlmError} through the RxJava error channel. */
  private static final class InBandFailureException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final transient LlmError error;

    InBandFailureException(LlmError error) {
      super(error.message());
      this.error = error;
    }

    LlmError error() {
      return error;
    }
  }

  /** Fluent builder for {@link FailoverLlm}. */
  public static final class Builder {
    private final List<FailoverModel> chain = new ArrayList<>();
    private FailoverConfig config = FailoverConfig.defaults();
    private String routingAgentName;
    private String routingChainId;

    private Builder() {}

    public Builder primary(BaseLlm primary) {
      Objects.requireNonNull(primary, "primary");
      add(() -> primary);
      return this;
    }

    public Builder primary(Supplier<BaseLlm> primary) {
      add(primary);
      return this;
    }

    public Builder fallback(BaseLlm fallback) {
      Objects.requireNonNull(fallback, "fallback");
      add(() -> fallback);
      return this;
    }

    public Builder fallback(Supplier<BaseLlm> fallback) {
      add(fallback);
      return this;
    }

    public Builder primary(FailoverModel primary) {
      chain.add(Objects.requireNonNull(primary, "primary"));
      return this;
    }

    public Builder fallback(FailoverModel fallback) {
      chain.add(Objects.requireNonNull(fallback, "fallback"));
      return this;
    }

    public Builder config(FailoverConfig config) {
      this.config = config == null ? FailoverConfig.defaults() : config;
      return this;
    }

    /** Configured agent and chain identity for wrappers dedicated to a logical agent. */
    public Builder routingIdentity(String agentName, String chainId) {
      Objects.requireNonNull(agentName, "agentName");
      if (agentName.isBlank()) {
        throw new IllegalArgumentException("Routing agent name must not be blank");
      }
      this.routingAgentName = agentName;
      this.routingChainId = Objects.requireNonNull(chainId, "chainId");
      return this;
    }

    /** Stable ordered chain identity, allowing fallback suppliers to remain lazy. */
    public Builder routingChainId(String chainId) {
      this.routingChainId = Objects.requireNonNull(chainId, "chainId");
      return this;
    }

    private void add(Supplier<BaseLlm> supplier) {
      chain.add(FailoverModel.builder().modelSupplier(supplier).build());
    }

    public FailoverLlm build() {
      if (chain.isEmpty()) {
        throw new IllegalStateException("FailoverLlm.Builder requires at least a primary model.");
      }
      return fromEntries(chain, config, routingAgentName, routingChainId);
    }
  }
}

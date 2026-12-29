package edu.yu.mdm;

import java.util.List;
import org.neo4j.driver.Driver;

/**
 * Abstract base class for DevPulse's stateless activity and social-graph
 * service backed by Redis and Neo4j.
 *
 * <p><strong>Student implementation requirement:</strong> You must implement a
 * concrete {@code public} subclass named {@code edu.yu.mdm.ActivityService}
 * extending {@code ActivityServiceBase} and exposing a {@code public}
 * constructor with the exact signature:
 * <pre>{@code
 * public ActivityService(String redisUri, Driver neo4jDriver, int botOutDegreeThreshold)
 * }</pre>
 * which delegates to
 * {@link #ActivityServiceBase(String, Driver, int) super(redisUri, neo4jDriver, botOutDegreeThreshold)}.
 *
 * <p><strong>Exclusive use of injected connections:</strong> Implementations
 * must communicate with Redis and Neo4j <em>exclusively</em> through
 * {@link #redisUri} and {@link #neo4jDriver}. Never hardcode
 * {@code localhost:6379} or {@code bolt://localhost:7687}, and never construct
 * your own Neo4j {@link Driver} internally.
 *
 * <p><strong>No state outside Redis and Neo4j (non-negotiable):</strong> In
 * production, {@code ActivityService} runs in an autoscaled fleet of ephemeral
 * containers whose local filesystem is wiped on restart and never shared across
 * instances. Once {@link #drain()} returns, <em>all</em> state required for
 * subsequent reads and future ingests must reside in the backing stores—never
 * in JVM {@code static} structures or local disk files. Closing or terminating
 * an instance and constructing a fresh {@code ActivityService} (including in a
 * separate JVM process and clean filesystem environment) against the same
 * running Redis and Neo4j containers must behave identically.
 *
 * <p><strong>Concurrency, threshold, and ordering:</strong> Callers invoke
 * {@code ActivityService} from a single thread, with at most one live instance
 * active against a given backing-store dataset at a time (each instance is
 * closed or terminated before a replacement instance is constructed). The
 * {@code botOutDegreeThreshold} parameter is fixed across restarts for the
 * lifetime of a dataset. All lexicographical tie-breakers and sorted lists use
 * standard Java {@link String#compareTo(String)} ordering.
 *
 * <p><strong>Container limits:</strong> How you organize state across Redis and
 * Neo4j is your design choice. Implementations must complete all correctness,
 * restart, and large-scale workloads within the container resource limits in
 * {@code compose.yaml} and TestNG per-test time limits.
 */
public abstract class ActivityServiceBase implements AutoCloseable {

  /** Redis connection URI supplied by the caller (e.g., {@code redis://localhost:6379}). */
  protected final String redisUri;

  /** Caller-owned Neo4j Bolt {@link Driver}. Must not be closed by {@link #close()}. */
  protected final Driver neo4jDriver;

  /**
   * Maximum active out-degree for an account to be considered non-bot.
   * Any account with {@code outdeg(x) > botOutDegreeThreshold} is treated as a
   * follow-bot and excluded as both an intermediate connector and a recommended
   * target in {@link #recommend(String, int)}.
   */
  protected final int botOutDegreeThreshold;

  /**
   * Validates and stores the backing-store connection handles and follow-bot
   * threshold.
   *
   * @param redisUri              non-null, non-blank Redis connection URI
   * @param neo4jDriver           non-null, caller-owned Neo4j {@link Driver}
   * @param botOutDegreeThreshold non-negative out-degree cutoff ({@code >= 0});
   *                              accounts with strictly greater out-degree are
   *                              treated as follow-bots
   * @throws IllegalArgumentException if {@code redisUri} is {@code null} or
   *     blank, {@code neo4jDriver} is {@code null}, or
   *     {@code botOutDegreeThreshold < 0}
   */
  protected ActivityServiceBase(
      final String redisUri,
      final Driver neo4jDriver,
      final int botOutDegreeThreshold) {
    if (redisUri == null || redisUri.isBlank()) {
      throw new IllegalArgumentException("redisUri must not be null or blank");
    }
    if (neo4jDriver == null) {
      throw new IllegalArgumentException("neo4jDriver must not be null");
    }
    if (botOutDegreeThreshold < 0) {
      throw new IllegalArgumentException(
          "botOutDegreeThreshold must be >= 0, got: " + botOutDegreeThreshold);
    }
    this.redisUri = redisUri;
    this.neo4jDriver = neo4jDriver;
    this.botOutDegreeThreshold = botOutDegreeThreshold;
  }

  /**
   * Accepts a single event from the upstream stream for processing.
   *
   * <p><strong>Visibility before {@code drain()}:</strong> Effects of ingested
   * events are not required to be visible to read methods (or persisted across
   * restarts) until {@link #drain()} returns. Return values of read methods
   * invoked after {@code ingest(Event)} and before {@link #drain()} are
   * unspecified.
   *
   * <p><strong>Validation, self-follows &amp; deduplication:</strong> Events
   * rejected with {@link IllegalArgumentException} must neither mutate state
   * nor advance stream time ({@code t_max}). Valid {@link FollowEvent} or
   * {@link UnfollowEvent} instances where {@code followerId.equals(followeeId)}
   * are silently ignored completely (no exception thrown, no graph change, and
   * {@code ts} does <em>not</em> advance {@code t_max}). Identical-copy
   * duplicate deliveries sharing an already-seen {@link Event#eventId()} must
   * be applied at most once.
   *
   * <p><strong>Stream time &amp; late events:</strong> Every valid, non-ignored
   * event updates stream time {@code t_max = max(t_max, event.ts())}. If an
   * event arrives with {@code event.ts() < t_max - 3600}:
   * <ul>
   *   <li>It does <em>not</em> contribute to trailing-hour engagement
   *       ({@link #trending(int)} or author activity in
   *       {@link #recommend(String, int)}).</li>
   *   <li>A {@link PostEvent} still registers its {@code postId -> authorId}
   *       mapping.</li>
   *   <li>A {@link ViewEvent} still counts toward all-time
   *       {@link #uniqueViewers(String)}.</li>
   *   <li>A {@link FollowEvent} or {@link UnfollowEvent} still participates in
   *       latest-timestamp graph resolution for that ordered pair (with
   *       {@link UnfollowEvent} winning exact-timestamp ties).</li>
   * </ul>
   *
   * @param event incoming stream event
   * @throws IllegalArgumentException if {@code event} is {@code null},
   *     {@code event.ts() < 0}, or any identifier field ({@code eventId},
   *     {@code userId}, {@code postId}, {@code authorId}, {@code followerId},
   *     {@code followeeId}) is {@code null} or blank
   */
  public abstract void ingest(Event event);

  /**
   * Flushes all previously ingested events so their effects are durably
   * reflected in the backing stores.
   *
   * <p>Once {@code drain()} returns, all subsequent reads and future
   * {@link #ingest(Event)} calls must behave identically even if this
   * {@code ActivityService} instance is closed or terminated and replaced by a
   * fresh instance (including in a new JVM process) against the same running
   * Redis and Neo4j containers.
   *
   * <p>Calling {@code drain()} when no new events have been ingested since the
   * previous {@code drain()} (or on an empty service) must be a safe no-op.
   */
  public abstract void drain();

  /**
   * Returns the exact top-{@code k} trending posts within the trailing
   * one-hour stream-time window {@code [t_max - 3600, t_max]}.
   *
   * <p>For each post {@code p}, define {@code eng(p)} as the exact count of
   * deduplicated {@link ViewEvent}s and {@link LikeEvent}s referencing
   * {@code p} whose timestamps satisfy
   * {@code t_max - 3600 <= ts <= t_max}. ({@link PostEvent} does not count.)
   *
   * <p>Only posts with {@code eng(p) >= 1} are eligible. Eligible posts are
   * ordered by {@code (eng(p) DESC, postId ASC)} and truncated to at most
   * {@code k} entries.
   *
   * @param k maximum number of post IDs to return ({@code k > 0})
   * @return non-null, ordered list of at most {@code k} trending post IDs
   *     (empty list if no events have been ingested or no posts have
   *     trailing-hour engagement)
   * @throws IllegalArgumentException if {@code k <= 0}
   */
  public abstract List<String> trending(int k);

  /**
   * Returns the all-time distinct viewer count for {@code postId}.
   *
   * <p>Counts distinct {@code userId}s across all {@link ViewEvent}s ever
   * ingested for {@code postId} (not bounded to the trailing one-hour window).
   * {@link LikeEvent} and {@link PostEvent} do not count as views.
   *
   * <p><strong>Accuracy contract:</strong>
   * <ul>
   *   <li>If {@code postId} is unknown or has {@code 0} views, this method
   *       must return <strong>exactly {@code 0}</strong>.</li>
   *   <li>If {@code postId} has {@code N >= 1} true distinct viewers, the
   *       returned estimate {@code est} must satisfy
   *       {@code |est - N| <= max(2, 0.05 * N)}.</li>
   * </ul>
   *
   * @param postId post identifier (non-null, non-blank)
   * @return exact {@code 0} if unknown/unviewed, otherwise an estimate within
   *     the accuracy bound above
   * @throws IllegalArgumentException if {@code postId} is {@code null} or blank
   */
  public abstract long uniqueViewers(String postId);

  /**
   * Returns the exact sorted list of accounts that {@code userId} currently
   * follows.
   *
   * <p>Reflects all active directed edges {@code (userId, v)} after
   * latest-timestamp resolution of {@link FollowEvent} and
   * {@link UnfollowEvent} (with {@link UnfollowEvent} winning exact-timestamp
   * ties) across all drained events.
   *
   * @param userId user identifier (non-null, non-blank)
   * @return non-null list of followed {@code userId}s sorted lexicographically
   *     ascending (empty list if {@code userId} is unknown or follows no one)
   * @throws IllegalArgumentException if {@code userId} is {@code null} or blank
   */
  public abstract List<String> following(String userId);

  /**
   * Returns up to {@code k} "Who to Follow" account recommendations for
   * {@code userId} using 2-hop graph traversal with follow-bot pruning and
   * live trailing-hour author-activity tie-breaking.
   *
   * <p>Let {@code G = (V, E)} be the active directed follow graph after the
   * most recent {@link #drain()}, {@code outdeg(x) = |{w in V : (x, w) in E}|},
   * and {@code T = botOutDegreeThreshold}:
   * <ol>
   *   <li><strong>Qualifying connectors:</strong>
   *       {@code M(u) = { m in V | (u, m) in E and outdeg(m) <= T }}.
   *       (The requester {@code u}'s own out-degree does not prevent {@code u}
   *       from querying recommendations, and an excluded bot connector does not
   *       taint candidates independently followed by other qualifying
   *       connectors.)</li>
   *   <li><strong>Eligible targets &amp; connector score:</strong> A user
   *       {@code r in V} is eligible iff {@code r != u}, {@code (u, r) not in E},
   *       {@code outdeg(r) <= T}, and
   *       {@code conn(u, r) = |{ m in M(u) | (m, r) in E }| >= 1}.</li>
   *   <li><strong>Live trailing-hour author activity:</strong> {@code act(r)}
   *       is the exact count of deduplicated {@link ViewEvent}s and
   *       {@link LikeEvent}s with {@code t_max - 3600 <= ts <= t_max}
   *       referencing any post authored by {@code r} (regardless of when that
   *       post was originally published; {@link PostEvent} does not count). If
   *       {@code r} has no recent engagement, {@code act(r) = 0}.</li>
   *   <li><strong>Total ordering &amp; truncation:</strong> Sort eligible
   *       targets by {@code (conn(u, r) DESC, act(r) DESC, r ASC)} and return
   *       the first {@code min(k, eligible.size())} user IDs.</li>
   * </ol>
   *
   * @param userId requester user identifier (non-null, non-blank)
   * @param k      maximum number of recommended user IDs to return ({@code k > 0})
   * @return non-null, ordered list of at most {@code k} recommended user IDs
   *     (empty list if {@code userId} is unknown or has no eligible targets)
   * @throws IllegalArgumentException if {@code userId} is {@code null} or blank,
   *     or if {@code k <= 0}
   */
  public abstract List<String> recommend(String userId, int k);

  /**
   * Releases any Redis connections, pools, or other resources created by this
   * service instance.
   *
   * <p>This method does <em>not</em> implicitly call {@link #drain()} (any
   * undrained events may be lost).
   *
   * <p><strong>Ownership rule:</strong> Implementations must <em>not</em> close
   * {@link #neo4jDriver}; the caller owns the driver's lifecycle and will
   * reuse it across simulated service restarts.
   */
  @Override
  public abstract void close();
}

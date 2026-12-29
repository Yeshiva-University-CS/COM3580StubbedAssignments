package edu.yu.mdm;

/**
 * Common supertype for all events arriving on the DevPulse activity and
 * social-graph stream.
 *
 * <p>Upstream clients, content services, and API gateways deliver events with
 * <em>at-least-once</em> semantics and no global ordering guarantee:
 * <ul>
 *   <li>Network retries may deliver identical-copy duplicates sharing the same
 *       {@link #eventId()}. Each unique {@code eventId} must be applied at most
 *       once.</li>
 *   <li>All time-windowed semantics are anchored strictly to integer stream
 *       timestamps ({@link #ts()}), never to JVM or container wall-clock
 *       time.</li>
 * </ul>
 *
 * <p>Event records are plain data carriers and do not perform validation on
 * construction; {@link ActivityServiceBase#ingest(Event)} is responsible for
 * validating event fields and throwing {@link IllegalArgumentException} on
 * malformed inputs (valid self-follows and self-unfollows are silently
 * ignored as specified in {@link FollowEvent} and {@link UnfollowEvent}).
 */
public sealed interface Event
    permits PostEvent, ViewEvent, LikeEvent, FollowEvent, UnfollowEvent {

  /**
   * Returns the unique identifier of this event.
   *
   * <p>Multiple deliveries with the same {@code eventId} represent identical-copy
   * retries of the same underlying action and must be deduplicated. Distinct
   * {@code eventId}s represent distinct user actions.
   *
   * @return event identifier (must be non-null and non-blank when passed to
   *     {@link ActivityServiceBase#ingest(Event)})
   */
  String eventId();

  /**
   * Returns the integer event timestamp in stream seconds.
   *
   * <p>Across all valid, non-ignored events passed to
   * {@link ActivityServiceBase#ingest(Event)} (excluding malformed events and
   * silently ignored self-follows/self-unfollows), the maximum observed
   * {@code ts} defines current stream time {@code t_max} and the active
   * trailing one-hour window {@code [t_max - 3600, t_max]}.
   *
   * @return stream timestamp in seconds (must be {@code >= 0} when passed to
   *     {@link ActivityServiceBase#ingest(Event)})
   */
  long ts();
}

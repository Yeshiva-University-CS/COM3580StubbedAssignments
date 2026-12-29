package edu.yu.mdm;

/**
 * Telemetry event emitted whenever a user opens a post page.
 *
 * <p>Although initiated by a user reading an article, {@code ViewEvent} is a
 * <em>write</em> event for the activity layer:
 * <ul>
 *   <li>If {@code ts} falls within the active trailing one-hour window
 *       {@code [t_max - 3600, t_max]}, each deduplicated {@code ViewEvent}
 *       contributes {@code +1} to both the post's engagement score in
 *       {@link ActivityServiceBase#trending(int)} and the post author's live
 *       activity score in {@link ActivityServiceBase#recommend(String, int)}.</li>
 *   <li>Regardless of whether {@code ts} falls inside or before the trailing
 *       one-hour window, {@code userId} contributes to the post's all-time
 *       distinct viewer cardinality returned by
 *       {@link ActivityServiceBase#uniqueViewers(String)}.</li>
 * </ul>
 *
 * <p>Distinct {@code eventId}s from the same {@code userId} on the same
 * {@code postId} represent separate page opens: each contributes {@code +1} to
 * trailing-hour engagement, while {@code uniqueViewers} counts distinct
 * {@code userId}s.
 *
 * @param eventId unique event identifier (non-null, non-blank)
 * @param ts      event timestamp in stream seconds ({@code >= 0})
 * @param userId  identifier of the viewing user (non-null, non-blank)
 * @param postId  identifier of the viewed post (non-null, non-blank)
 */
public record ViewEvent(String eventId, long ts, String userId, String postId)
    implements Event {}

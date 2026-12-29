package edu.yu.mdm;

/**
 * Signals that a user liked a post.
 *
 * <p>If {@code ts} falls within the active trailing one-hour window
 * {@code [t_max - 3600, t_max]}, each deduplicated {@code LikeEvent}
 * contributes {@code +1} to both the post's engagement score in
 * {@link ActivityServiceBase#trending(int)} and the post author's live activity
 * score in {@link ActivityServiceBase#recommend(String, int)}.
 *
 * <p>{@code LikeEvent} does <em>not</em> contribute to
 * {@link ActivityServiceBase#uniqueViewers(String)}. Late-arriving
 * {@code LikeEvent}s with {@code ts < t_max - 3600} do not contribute to
 * trailing-hour engagement.
 *
 * @param eventId unique event identifier (non-null, non-blank)
 * @param ts      event timestamp in stream seconds ({@code >= 0})
 * @param userId  identifier of the user who liked the post (non-null, non-blank)
 * @param postId  identifier of the liked post (non-null, non-blank)
 */
public record LikeEvent(String eventId, long ts, String userId, String postId)
    implements Event {}

package edu.yu.mdm;

/**
 * Signals that an author published a new technical post.
 *
 * <p><strong>Causal ordering guarantee:</strong> Each newly published post has
 * a unique {@code postId}. DevPulse's Content Service emits the
 * {@code PostEvent} before making the post visible to readers, so the
 * <em>first delivery</em> of a {@code PostEvent} for {@code postId} always
 * precedes any {@link ViewEvent} or {@link LikeEvent} referencing that
 * {@code postId}. Duplicate retries of the {@code PostEvent} may still arrive
 * later and must be ignored.
 *
 * <p><strong>Engagement rules:</strong> Publishing a post registers its
 * {@code postId -> authorId} mapping (even if {@code ts < t_max - 3600}) and
 * advances {@code t_max} if {@code ts > t_max}, but does <em>not</em> count
 * toward {@link ActivityServiceBase#trending(int)},
 * {@link ActivityServiceBase#uniqueViewers(String)}, or author activity
 * tie-breaking in {@link ActivityServiceBase#recommend(String, int)}.
 *
 * @param eventId  unique event identifier (non-null, non-blank)
 * @param ts       event timestamp in stream seconds ({@code >= 0})
 * @param postId   unique identifier of the published post (non-null, non-blank)
 * @param authorId identifier of the post's author (non-null, non-blank)
 */
public record PostEvent(String eventId, long ts, String postId, String authorId)
    implements Event {}

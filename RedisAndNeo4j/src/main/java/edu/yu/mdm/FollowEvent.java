package edu.yu.mdm;

/**
 * Signals that {@code followerId} followed {@code followeeId} at stream
 * timestamp {@code ts}.
 *
 * <p><strong>Self-follows:</strong> If {@code followerId.equals(followeeId)}
 * (on an otherwise valid event), the event must be <em>silently ignored</em>
 * completely: do not throw an exception, do not mutate the follow graph, and do
 * <em>not</em> advance {@code t_max}.
 *
 * <p><strong>Out-of-order resolution:</strong> {@code FollowEvent} and
 * {@link UnfollowEvent} for the same ordered pair {@code (followerId,
 * followeeId)} may arrive out of timestamp order and may carry timestamps older
 * than {@code t_max - 3600}. Active edge state for that pair is determined
 * strictly by the event with the largest {@code ts}; if a {@code FollowEvent}
 * and an {@link UnfollowEvent} share the exact same {@code ts},
 * {@link UnfollowEvent} wins (no active edge).
 *
 * @param eventId    unique event identifier (non-null, non-blank)
 * @param ts         event timestamp in stream seconds ({@code >= 0})
 * @param followerId identifier of the account initiating the follow (non-null, non-blank)
 * @param followeeId identifier of the account being followed (non-null, non-blank)
 */
public record FollowEvent(String eventId, long ts, String followerId, String followeeId)
    implements Event {}

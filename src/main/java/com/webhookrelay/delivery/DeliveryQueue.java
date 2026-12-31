package com.webhookrelay.delivery;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The delivery table used as a queue. Each method is one SQL statement, so it either happens completely or not at all,
 * and no row stays locked while a request is being sent. All times come from the database clock.
 */
@Component
class DeliveryQueue {

	static final int MAX_ATTEMPTS = 8;

	/** Must stay well above the time limit for sending, or a slow delivery would be mistaken for a crashed one. */
	static final Duration LEASE = Duration.ofSeconds(60);

	/** @param dead true if that was the last attempt */
	record Recovered(UUID id, String externalId, boolean dead) {
	}

	private final JdbcClient jdbc;

	DeliveryQueue(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Takes the delivery that has been due longest, leaving those of disabled destinations waiting. It looks at the
	 * oldest delivery of each destination, so a long backlog of one that must be skipped costs nothing. SKIP LOCKED
	 * makes workers pass over rows another is claiming.
	 * @param skip destinations that must not get another request now
	 */
	Optional<ClaimedDelivery> claim(Set<UUID> skip) {
		return jdbc.sql("""
				WITH due AS (
				    SELECT d.id
				    FROM (SELECT dest.id, (SELECT min(next_attempt_at) FROM delivery
				                           WHERE destination_id = dest.id AND status = 'PENDING') AS due_at
				          FROM destination dest
				          WHERE dest.enabled AND dest.id <> ALL (:skip::uuid[])
				          ORDER BY due_at) waiting
				    CROSS JOIN LATERAL (
				        SELECT id FROM delivery
				        WHERE destination_id = waiting.id AND status = 'PENDING' AND next_attempt_at <= now()
				        ORDER BY next_attempt_at
				        LIMIT 1
				        FOR UPDATE SKIP LOCKED) d
				    WHERE waiting.due_at <= now()
				    LIMIT 1
				), claimed AS (
				    UPDATE delivery d
				    SET status = 'IN_PROGRESS', attempt_count = attempt_count + 1,
				        lease_token = gen_random_uuid(), lease_until = now() + :leaseSeconds * interval '1 second'
				    FROM due WHERE d.id = due.id
				    RETURNING d.*
				), attempt AS (
				    INSERT INTO delivery_attempt (delivery_id, run, attempt_no)
				    SELECT id, run, attempt_count FROM claimed
				    ON CONFLICT (delivery_id, run, attempt_no) DO UPDATE -- only after release()
				    SET outcome = 'IN_PROGRESS', error = NULL, started_at = now(), finished_at = NULL
				)
				SELECT c.id, c.lease_token, c.run, c.attempt_count, c.destination_id, dest.url,
				       e.external_id, e.content_type, e.content_encoding, e.body
				FROM claimed c
				JOIN event e ON e.id = c.event_id
				JOIN destination dest ON dest.id = c.destination_id
				""")
			.param("leaseSeconds", LEASE.toSeconds())
			.param("skip", skip.stream().map(UUID::toString).toArray(String[]::new))
			.query(ClaimedDelivery.class)
			.optional();
	}

	/** @return false if the lease was lost, in which case nothing is changed */
	boolean succeed(ClaimedDelivery delivery, int httpStatus) {
		return finish(delivery, "SUCCEEDED", delivery.attemptCount(), Duration.ZERO, "SUCCEEDED", httpStatus, null);
	}

	/** @return false if the lease was lost, in which case nothing is changed */
	boolean fail(ClaimedDelivery delivery, Integer httpStatus, String error, Duration retryIn) {
		String status = (delivery.attemptCount() >= MAX_ATTEMPTS) ? "DEAD" : "PENDING";
		return finish(delivery, status, delivery.attemptCount(), retryIn, "FAILED", httpStatus, error);
	}

	/**
	 * Puts back a delivery that we could not send because of a fault on our side. The attempt does not count, so the
	 * next claim uses the same attempt number again.
	 * @return false if the lease was lost, in which case nothing is changed
	 */
	boolean release(ClaimedDelivery delivery, String error, Duration retryIn) {
		return finish(delivery, "PENDING", delivery.attemptCount() - 1, retryIn, "ABANDONED", null, error);
	}

	private boolean finish(ClaimedDelivery delivery, String status, int attemptCount, Duration retryIn, String outcome,
			Integer httpStatus, String error) {
		return jdbc.sql("""
				WITH finished AS (
				    UPDATE delivery
				    SET status = :status, attempt_count = :attemptCount, lease_token = NULL, lease_until = NULL,
				        next_attempt_at = now() + :retryMillis * interval '1 millisecond'
				    WHERE id = :id AND lease_token = :leaseToken
				    RETURNING id, run
				)
				UPDATE delivery_attempt a
				SET outcome = :outcome, http_status = :httpStatus, error = :error, finished_at = now()
				FROM finished f
				WHERE a.delivery_id = f.id AND a.run = f.run AND a.attempt_no = :attemptNo
				""")
			.param("status", status)
			.param("attemptCount", attemptCount)
			.param("attemptNo", delivery.attemptCount())
			.param("retryMillis", retryIn.toMillis())
			.param("id", delivery.id())
			.param("leaseToken", delivery.leaseToken())
			.param("outcome", outcome)
			.param("httpStatus", httpStatus, java.sql.Types.INTEGER)
			.param("error", error, java.sql.Types.VARCHAR)
			.update() == 1;
	}

	/** Starts a new run of a finished delivery. @return false if it does not exist or is not finished */
	boolean replay(UUID deliveryId) {
		return jdbc.sql("""
				UPDATE delivery SET status = 'PENDING', run = run + 1, attempt_count = 0, next_attempt_at = now()
				WHERE id = ? AND status IN ('SUCCEEDED', 'DEAD')
				""").param(deliveryId).update() == 1;
	}

	/**
	 * Releases deliveries whose worker disappeared. We cannot know whether the destination received them, so they are
	 * sent again: delivery is at least once.
	 */
	List<Recovered> recoverExpired() {
		return jdbc.sql("""
				WITH expired AS (
				    SELECT id FROM delivery
				    WHERE status = 'IN_PROGRESS' AND lease_until < now()
				    FOR UPDATE SKIP LOCKED
				), released AS (
				    UPDATE delivery d
				    SET status = CASE WHEN attempt_count >= :max THEN 'DEAD' ELSE 'PENDING' END,
				        lease_token = NULL, lease_until = NULL, next_attempt_at = now()
				    FROM expired WHERE d.id = expired.id
				    RETURNING d.id, d.run, d.attempt_count, d.event_id, d.status
				), attempt AS (
				    UPDATE delivery_attempt a
				    SET outcome = 'ABANDONED', finished_at = now(), error = 'The worker stopped before saving a result'
				    FROM released r
				    WHERE a.delivery_id = r.id AND a.run = r.run AND a.attempt_no = r.attempt_count
				)
				SELECT r.id, e.external_id, r.status = 'DEAD' AS dead FROM released r JOIN event e ON e.id = r.event_id
				""").param("max", MAX_ATTEMPTS).query(Recovered.class).list();
	}

}

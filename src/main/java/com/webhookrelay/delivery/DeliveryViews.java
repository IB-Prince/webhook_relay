package com.webhookrelay.delivery;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Read-only queries for the API and the dashboard. */
@Component
class DeliveryViews {

	enum Status {

		PENDING, IN_PROGRESS, SUCCEEDED, DEAD

	}

	record Page<T>(List<T> items, int page, boolean hasNext) {

		/** Expects one row more than the page size, which shows whether another page exists without counting. */
		static <T> Page<T> of(List<T> rows, int page, int size) {
			return new Page<>(rows.subList(0, Math.min(size, rows.size())), page, rows.size() > size);
		}

	}

	/** @param oldestOverdueSeconds 0 if nothing is overdue. Disabled destinations do not count: they wait on purpose. */
	record Stats(long dead, long waiting, long oldestOverdueSeconds) {
	}

	record EventSummary(UUID id, String externalId, String source, Instant receivedAt, int pending, int inProgress,
			int succeeded, int dead) {
	}

	record DeliverySummary(UUID id, UUID eventId, String externalId, String source, String url, Status status, int run,
			int attemptCount, String lastError) {
	}

	record EventDetail(UUID id, String externalId, String source, String contentType, int bodyBytes, Instant receivedAt,
			List<DeliveryDetail> deliveries) {
	}

	/** @param nextAttemptAt null unless another attempt is planned */
	record DeliveryDetail(UUID id, String url, Status status, int run, int attemptCount, Instant nextAttemptAt,
			List<Attempt> attempts) {
	}

	record Attempt(int run, int attemptNo, String outcome, Integer httpStatus, String error, Instant startedAt,
			Instant finishedAt) {
	}

	private record EventRow(UUID id, String externalId, String source, String contentType, int bodyBytes,
			Instant receivedAt) {
	}

	private record DeliveryRow(UUID id, String url, Status status, int run, int attemptCount, Instant nextAttemptAt) {
	}

	private record AttemptRow(UUID deliveryId, int run, int attemptNo, String outcome, Integer httpStatus, String error,
			Instant startedAt, Instant finishedAt) {
	}

	private final JdbcClient jdbc;

	DeliveryViews(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	Stats stats() {
		return jdbc.sql("""
				SELECT (SELECT count(*) FROM delivery WHERE status = 'DEAD') AS dead,
				       (SELECT count(*) FROM delivery WHERE status = 'PENDING') AS waiting,
				       (SELECT coalesce(floor(greatest(0, extract(epoch FROM now() - min(oldest.due_at)))), 0)::bigint
				        FROM destination dest
				        CROSS JOIN LATERAL (SELECT min(next_attempt_at) AS due_at FROM delivery
				                            WHERE destination_id = dest.id AND status = 'PENDING') oldest
				        WHERE dest.enabled) AS oldest_overdue_seconds
				""").query(Stats.class).single();
	}

	Page<EventSummary> events(int page, int size) {
		return Page.of(jdbc.sql("""
				SELECT e.id, e.external_id, s.name AS source, e.received_at, c.*
				FROM (SELECT id, external_id, source_id, received_at FROM event
				      ORDER BY received_at DESC, id LIMIT :limit OFFSET :offset) e
				JOIN source s ON s.id = e.source_id
				CROSS JOIN LATERAL (
				    SELECT count(*) FILTER (WHERE status = 'PENDING') AS pending,
				           count(*) FILTER (WHERE status = 'IN_PROGRESS') AS in_progress,
				           count(*) FILTER (WHERE status = 'SUCCEEDED') AS succeeded,
				           count(*) FILTER (WHERE status = 'DEAD') AS dead
				    FROM delivery WHERE event_id = e.id) c
				ORDER BY e.received_at DESC, e.id
				""")
			.param("limit", size + 1)
			.param("offset", (long) page * size)
			.query(EventSummary.class)
			.list(), page, size);
	}

	/** @param status null for every status */
	Page<DeliverySummary> deliveries(Status status, int page, int size) {
		var query = jdbc.sql("""
				SELECT d.id, d.event_id, e.external_id, s.name AS source, dest.url, d.status, d.run, d.attempt_count,
				       (SELECT error FROM delivery_attempt a WHERE a.delivery_id = d.id
				        ORDER BY run DESC, attempt_no DESC LIMIT 1) AS last_error
				FROM delivery d
				JOIN event e ON e.id = d.event_id
				JOIN source s ON s.id = e.source_id
				JOIN destination dest ON dest.id = d.destination_id
				%s
				ORDER BY d.created_at DESC, d.id LIMIT :limit OFFSET :offset
				""".formatted((status != null) ? "WHERE d.status = '" + status.name() + "'" : ""));
		return Page.of(query.param("limit", size + 1)
			.param("offset", (long) page * size)
			.query(DeliverySummary.class)
			.list(), page, size);
	}

	@Transactional(readOnly = true)
	public Optional<EventDetail> event(UUID id) {
		return jdbc.sql("""
				SELECT e.id, e.external_id, s.name AS source, e.content_type, octet_length(e.body) AS body_bytes,
				       e.received_at
				FROM event e JOIN source s ON s.id = e.source_id WHERE e.id = ?
				""")
			.param(id)
			.query(EventRow.class)
			.optional()
			.map((event) -> new EventDetail(event.id(), event.externalId(), event.source(), event.contentType(),
					event.bodyBytes(), event.receivedAt(), deliveriesOf(id)));
	}

	private List<DeliveryDetail> deliveriesOf(UUID eventId) {
		Map<UUID, List<Attempt>> attempts = jdbc.sql("""
				SELECT a.delivery_id, a.run, a.attempt_no, a.outcome, a.http_status, a.error, a.started_at, a.finished_at
				FROM delivery_attempt a JOIN delivery d ON d.id = a.delivery_id
				WHERE d.event_id = ? ORDER BY a.run, a.attempt_no
				""")
			.param(eventId)
			.query(AttemptRow.class)
			.stream()
			.collect(Collectors.groupingBy(AttemptRow::deliveryId,
					Collectors.mapping((row) -> new Attempt(row.run(), row.attemptNo(), row.outcome(), row.httpStatus(),
							row.error(), row.startedAt(), row.finishedAt()), Collectors.toList())));
		return jdbc.sql("""
				SELECT d.id, dest.url, d.status, d.run, d.attempt_count,
				       CASE WHEN d.status = 'PENDING' THEN d.next_attempt_at END AS next_attempt_at
				FROM delivery d JOIN destination dest ON dest.id = d.destination_id
				WHERE d.event_id = ? ORDER BY dest.created_at, d.id
				""")
			.param(eventId)
			.query(DeliveryRow.class)
			.stream()
			.map((row) -> new DeliveryDetail(row.id(), row.url(), row.status(), row.run(), row.attemptCount(),
					row.nextAttemptAt(), attempts.getOrDefault(row.id(), List.of())))
			.toList();
	}

	boolean deliveryExists(UUID id) {
		return jdbc.sql("SELECT EXISTS (SELECT 1 FROM delivery WHERE id = ?)").param(id).query(Boolean.class).single();
	}

}

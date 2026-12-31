package com.webhookrelay.event;

import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.webhookrelay.settings.InvalidSettingException;

/** Deletes old events, but only if RELAY_RETENTION_DAYS is set, and never one that still has to be delivered. */
@Component
class EventCleanup {

	/** A deleted event is no longer recognised as a duplicate, so this must outlast the retries of any sender. */
	private static final int SHORTEST_DAYS = 7;

	private static final int BATCH = 500;

	private static final Logger log = LoggerFactory.getLogger(EventCleanup.class);

	private final JdbcClient jdbc;

	private final int days; // 0 keeps everything

	EventCleanup(JdbcClient jdbc, @Value("${relay.retention-days:}") String retentionDays) {
		if (!retentionDays.isEmpty()
				&& (!retentionDays.matches("[0-9]{1,5}") || Integer.parseInt(retentionDays) < SHORTEST_DAYS)) {
			throw new InvalidSettingException("RELAY_RETENTION_DAYS must be empty, which keeps every event, or a whole "
					+ "number of days from " + SHORTEST_DAYS + " to 99999.");
		}
		this.jdbc = jdbc;
		this.days = retentionDays.isEmpty() ? 0 : Integer.parseInt(retentionDays);
	}

	/** Small batches, so no lock is held for long. */
	@Scheduled(fixedDelay = 1, timeUnit = TimeUnit.HOURS)
	void deleteOld() {
		if (days == 0) {
			return;
		}
		int total = 0;
		int deleted;
		do {
			deleted = deleteBatch();
			total += deleted;
		}
		while (deleted == BATCH);
		if (total > 0) {
			log.info("Deleted {} delivered events older than {} days", total, days);
		}
	}

	/**
	 * One statement, so an event goes together with its deliveries and attempts or not at all. If a delivery is replayed
	 * at the same moment, the foreign key makes the statement fail, and the next run tries again.
	 */
	private int deleteBatch() {
		return jdbc.sql("""
				WITH old AS (
				    SELECT id FROM event e
				    WHERE received_at < now() - :days * interval '1 day'
				      AND NOT EXISTS (SELECT 1 FROM delivery WHERE event_id = e.id AND status <> 'SUCCEEDED')
				    ORDER BY received_at
				    LIMIT :batch
				    FOR UPDATE SKIP LOCKED
				), old_delivery AS (
				    DELETE FROM delivery d USING old WHERE d.event_id = old.id AND d.status = 'SUCCEEDED'
				    RETURNING d.id
				), old_attempt AS (
				    DELETE FROM delivery_attempt a USING old_delivery d WHERE a.delivery_id = d.id
				)
				DELETE FROM event e USING old WHERE e.id = old.id
				""").param("days", days).param("batch", BATCH).update();
	}

}

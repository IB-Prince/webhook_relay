package com.webhookrelay.event;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class EventStore {

	record Stored(UUID eventId, boolean duplicate) {
	}

	private final JdbcClient jdbc;

	EventStore(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Saves the event and its deliveries together. The unique constraint, not Java, decides what is a duplicate. */
	@Transactional
	public Stored save(UUID sourceId, String externalId, String contentType, byte[] body) {
		Optional<UUID> inserted = jdbc.sql("""
				INSERT INTO event (source_id, external_id, content_type, body) VALUES (?, ?, ?, ?)
				ON CONFLICT (source_id, external_id) DO NOTHING
				RETURNING id
				""").params(sourceId, externalId, contentType, body).query(UUID.class).optional();
		if (inserted.isEmpty()) {
			UUID existing = jdbc.sql("SELECT id FROM event WHERE source_id = ? AND external_id = ?")
				.params(sourceId, externalId)
				.query(UUID.class)
				.single();
			return new Stored(existing, true);
		}
		jdbc.sql("""
				INSERT INTO delivery (event_id, destination_id)
				SELECT ?, id FROM destination WHERE source_id = ? AND enabled
				""").params(inserted.get(), sourceId).update();
		return new Stored(inserted.get(), false);
	}

}

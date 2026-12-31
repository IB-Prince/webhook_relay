package com.webhookrelay.event;

import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Component
public class EventStore {

	public record Stored(UUID eventId, boolean duplicate) {
	}

	private record Existing(UUID id, boolean sameBody) {
	}

	private final JdbcClient jdbc;

	EventStore(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Saves the event and its deliveries together. The unique constraint, not Java, decides what is a duplicate. */
	@Transactional
	public Stored save(UUID sourceId, String externalId, String contentType, String contentEncoding, byte[] body) {
		Optional<UUID> inserted = jdbc.sql("""
				INSERT INTO event (source_id, external_id, content_type, content_encoding, body)
				VALUES (?, ?, ?, ?, ?)
				ON CONFLICT (source_id, external_id) DO NOTHING
				RETURNING id
				""").params(sourceId, externalId, contentType, contentEncoding, body).query(UUID.class).optional();
		if (inserted.isEmpty()) {
			Existing existing = jdbc
				.sql("SELECT id, body = ? AS same_body FROM event WHERE source_id = ? AND external_id = ?")
				.params(body, sourceId, externalId)
				.query(Existing.class)
				.single();
			if (!existing.sameBody()) {
				// Answering "duplicate" would tell the sender that this event is safe, although we never stored it.
				throw new ResponseStatusException(HttpStatus.CONFLICT,
						"This webhook-id was already used for an event with a different body");
			}
			return new Stored(existing.id(), true);
		}
		jdbc.sql("""
				INSERT INTO delivery (event_id, destination_id, source_id)
				SELECT ?, id, source_id FROM destination WHERE source_id = ? AND enabled
				""").params(inserted.get(), sourceId).update();
		return new Stored(inserted.get(), false);
	}

}

package com.webhookrelay.event;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.webhookrelay.source.SourceSecrets;

@RestController
class IngestController {

	private static final int MAX_BODY_BYTES = 1024 * 1024;

	record Accepted(UUID eventId, boolean duplicate) {
	}

	private final SourceSecrets secrets;

	private final EventStore events;

	IngestController(SourceSecrets secrets, EventStore events) {
		this.secrets = secrets;
		this.events = events;
	}

	@PostMapping("/ingest/{sourceId}")
	@ResponseStatus(HttpStatus.ACCEPTED)
	@Operation(summary = "Receive a signed event",
			description = "The body can have any content type, up to 1 MiB. Repeating an event ID is safe: it returns 202 "
					+ "with duplicate = true and nothing new is stored.")
	Accepted receive(@PathVariable UUID sourceId, @RequestHeader(name = "webhook-id", defaultValue = "") String id,
			@RequestHeader(name = "webhook-timestamp", defaultValue = "") String timestamp,
			@RequestHeader(name = "webhook-signature", defaultValue = "") String signature,
			@RequestHeader(name = HttpHeaders.CONTENT_TYPE, required = false) String contentType, InputStream input)
			throws IOException {
		if (id.isEmpty() || timestamp.isEmpty() || signature.isEmpty()) {
			throw unauthorized();
		}
		// A dot would make "id.timestamp.body" ambiguous, so the signature would not protect the ID.
		if (!id.matches("[A-Za-z0-9_-]{1,255}")) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"webhook-id must be 1 to 255 letters, digits, hyphens or underscores");
		}
		byte[] body = input.readNBytes(MAX_BODY_BYTES + 1);
		if (body.length > MAX_BODY_BYTES) {
			throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "The body must not be larger than 1 MiB");
		}
		byte[] key = secrets.find(sourceId).orElseThrow(IngestController::unauthorized);
		if (!WebhookSignature.isValid(key, id, timestamp, signature, body, Instant.now())) {
			throw unauthorized();
		}
		var stored = events.save(sourceId, id, contentType, body);
		return new Accepted(stored.eventId(), stored.duplicate());
	}

	/** One message for every cause, so a caller cannot find out which sources exist. */
	private static ResponseStatusException unauthorized() {
		return new ResponseStatusException(HttpStatus.UNAUTHORIZED,
				"Unknown source, invalid signature, or timestamp more than 5 minutes from now");
	}

}

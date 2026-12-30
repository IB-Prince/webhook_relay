package com.webhookrelay.event;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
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
	@Operation(summary = "Receive a signed event",
			description = "The body can have any content type, up to 1 MiB. Repeating an event is safe: the same ID "
					+ "and body return 202 with duplicate = true, and nothing new is stored.")
	@RequestBody(required = true, content = @Content(mediaType = "*/*", schema = @Schema(type = "string")))
	@ApiResponse(responseCode = "202", description = "Stored, or already stored earlier")
	@ApiResponse(responseCode = "400", description = "Unusable webhook-id", content = @Content)
	@ApiResponse(responseCode = "401", content = @Content,
			description = "Unknown source, invalid signature, or timestamp more than 5 minutes from now")
	@ApiResponse(responseCode = "409", description = "The webhook-id was already used with a different body",
			content = @Content)
	@ApiResponse(responseCode = "413", description = "Body larger than 1 MiB", content = @Content)
	ResponseEntity<Accepted> receive(@PathVariable UUID sourceId,
			@Parameter(required = true, description = "Unique per event: letters, digits, hyphens and underscores") //
			@RequestHeader(name = "webhook-id", defaultValue = "") String id,
			@Parameter(required = true, description = "Unix time in seconds") //
			@RequestHeader(name = "webhook-timestamp", defaultValue = "") String timestamp,
			@Parameter(required = true,
					description = "v1, then a comma, then the base64 HMAC-SHA256 of id.timestamp.body") //
			@RequestHeader(name = "webhook-signature", defaultValue = "") String signature,
			@Parameter(hidden = true) //
			@RequestHeader(name = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
			@Parameter(hidden = true) //
			@RequestHeader(name = HttpHeaders.CONTENT_ENCODING, required = false) String contentEncoding,
			@Parameter(hidden = true) InputStream input) throws IOException {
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
		var stored = events.save(sourceId, id, contentType, contentEncoding, body);
		// A fixed type, because an Accept header we cannot satisfy would turn a stored event into a 406.
		return ResponseEntity.accepted()
			.contentType(MediaType.APPLICATION_JSON)
			.body(new Accepted(stored.eventId(), stored.duplicate()));
	}

	/** One message for every cause, so a caller cannot find out which sources exist. */
	private static ResponseStatusException unauthorized() {
		return new ResponseStatusException(HttpStatus.UNAUTHORIZED,
				"Unknown source, invalid signature, or timestamp more than 5 minutes from now");
	}

}

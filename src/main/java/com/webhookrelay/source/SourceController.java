package com.webhookrelay.source;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/sources")
@SecurityRequirement(name = "admin")
class SourceController {

	record CreateSource(@NotBlank @Size(max = 100) @Pattern(regexp = "\\P{Cntrl}*",
			message = "must not contain control characters") String name) {
	}

	record CreatedSource(UUID id, String name, String signingSecret, Instant createdAt) {

		static CreatedSource of(Source source, byte[] secret) {
			return new CreatedSource(source.getId(), source.getName(),
					show(secret), source.getCreatedAt());
		}

	}

	record SourceView(UUID id, String name, Instant createdAt) {
	}

	record CreateDestination(@NotBlank @Size(max = 2048) String url) {
	}

	record UpdateDestination(@NotNull Boolean enabled) {
	}

	record CreatedDestination(UUID id, String url, boolean enabled, String signingSecret, Instant createdAt) {

		static CreatedDestination of(Destination destination, byte[] secret) {
			return new CreatedDestination(destination.getId(), destination.getUrl(), destination.isEnabled(),
					show(secret), destination.getCreatedAt());
		}

	}

	record DestinationView(UUID id, String url, boolean enabled, Instant createdAt) {

		static DestinationView of(Destination destination) {
			return new DestinationView(destination.getId(), destination.getUrl(), destination.isEnabled(),
					destination.getCreatedAt());
		}

	}

	private final SecureRandom random = new SecureRandom();

	private final SourceRepository sources;

	private final DestinationRepository destinations;

	private final SecretCipher cipher;

	private final DestinationUrlPolicy urlPolicy;

	SourceController(SourceRepository sources, DestinationRepository destinations, SecretCipher cipher,
			DestinationUrlPolicy urlPolicy) {
		this.sources = sources;
		this.destinations = destinations;
		this.cipher = cipher;
		this.urlPolicy = urlPolicy;
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	@Operation(summary = "Create a source", description = "The signing secret is shown only in this response.")
	CreatedSource create(@Valid @RequestBody CreateSource request) {
		byte[] secret = newSecret();
		try {
			return CreatedSource.of(sources.saveAndFlush(new Source(request.name(), cipher.encrypt(secret))), secret);
		}
		catch (DataIntegrityViolationException ex) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "A source with this name already exists", ex);
		}
	}

	@GetMapping
	@Operation(summary = "List sources")
	List<SourceView> list() {
		return sources.findAllByOrderByName()
			.stream()
			.map((source) -> new SourceView(source.getId(), source.getName(), source.getCreatedAt()))
			.toList();
	}

	@PostMapping("/{sourceId}/secret")
	@Operation(summary = "Replace the signing secret",
			description = "The new secret is shown only in this response. Events signed with the old one are rejected at "
					+ "once. Destinations are not affected.")
	CreatedSource replaceSecret(@PathVariable UUID sourceId) {
		Source source = sources.findById(sourceId).orElseThrow(SourceController::sourceNotFound);
		byte[] secret = newSecret();
		source.setSigningSecret(cipher.encrypt(secret));
		return CreatedSource.of(sources.save(source), secret);
	}

	@PostMapping("/{sourceId}/destinations")
	@ResponseStatus(HttpStatus.CREATED)
	@Operation(summary = "Add a destination URL", description = "Private and local network addresses are rejected. "
			+ "The secret that signs requests to this destination is shown only in this response.")
	CreatedDestination addDestination(@PathVariable UUID sourceId, @Valid @RequestBody CreateDestination request) {
		requireSource(sourceId);
		urlPolicy.check(request.url());
		byte[] secret = newSecret();
		try {
			return CreatedDestination.of(
					destinations.saveAndFlush(new Destination(sourceId, request.url(), cipher.encrypt(secret))), secret);
		}
		catch (DataIntegrityViolationException ex) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "This source already has this destination", ex);
		}
	}

	@PatchMapping("/{sourceId}/destinations/{destinationId}")
	@Operation(summary = "Disable or enable a destination",
			description = "Disabling pauses the deliveries already waiting, and enabling resumes them. Events that arrive "
					+ "while a destination is disabled are not sent to it, even later.")
	DestinationView updateDestination(@PathVariable UUID sourceId, @PathVariable UUID destinationId,
			@Valid @RequestBody UpdateDestination request) {
		Destination destination = findDestination(sourceId, destinationId);
		destination.setEnabled(request.enabled());
		return DestinationView.of(destinations.save(destination));
	}

	@PostMapping("/{sourceId}/destinations/{destinationId}/secret")
	@Operation(summary = "Replace the signing secret of a destination",
			description = "The new secret is shown only in this response. It signs every request from now on, including "
					+ "deliveries already waiting.")
	CreatedDestination replaceDestinationSecret(@PathVariable UUID sourceId, @PathVariable UUID destinationId) {
		Destination destination = findDestination(sourceId, destinationId);
		byte[] secret = newSecret();
		destination.setSigningSecret(cipher.encrypt(secret));
		return CreatedDestination.of(destinations.save(destination), secret);
	}

	@GetMapping("/{sourceId}/destinations")
	@Operation(summary = "List the destinations of a source")
	List<DestinationView> listDestinations(@PathVariable UUID sourceId) {
		requireSource(sourceId);
		return destinations.findBySourceIdOrderByCreatedAt(sourceId).stream().map(DestinationView::of).toList();
	}

	private Destination findDestination(UUID sourceId, UUID destinationId) {
		return destinations.findByIdAndSourceId(destinationId, sourceId)
			.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Destination not found"));
	}

	private void requireSource(UUID sourceId) {
		if (!sources.existsById(sourceId)) {
			throw sourceNotFound();
		}
	}

	private static ResponseStatusException sourceNotFound() {
		return new ResponseStatusException(HttpStatus.NOT_FOUND, "Source not found");
	}

	private static String show(byte[] secret) {
		return "whsec_" + Base64.getEncoder().encodeToString(secret);
	}

	private byte[] newSecret() {
		byte[] secret = new byte[32];
		random.nextBytes(secret);
		return secret;
	}

}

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
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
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
	}

	record SourceView(UUID id, String name, Instant createdAt) {
	}

	record CreateDestination(@NotBlank @Size(max = 2048) String url) {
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
		byte[] secret = new byte[32];
		random.nextBytes(secret);
		try {
			Source source = sources.saveAndFlush(new Source(request.name(), cipher.encrypt(secret)));
			return new CreatedSource(source.getId(), source.getName(),
					"whsec_" + Base64.getEncoder().encodeToString(secret), source.getCreatedAt());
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

	@PostMapping("/{sourceId}/destinations")
	@ResponseStatus(HttpStatus.CREATED)
	@Operation(summary = "Add a destination URL", description = "Private and local network addresses are rejected.")
	DestinationView addDestination(@PathVariable UUID sourceId, @Valid @RequestBody CreateDestination request) {
		requireSource(sourceId);
		urlPolicy.check(request.url());
		try {
			return DestinationView.of(destinations.saveAndFlush(new Destination(sourceId, request.url())));
		}
		catch (DataIntegrityViolationException ex) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "This source already has this destination", ex);
		}
	}

	@GetMapping("/{sourceId}/destinations")
	@Operation(summary = "List the destinations of a source")
	List<DestinationView> listDestinations(@PathVariable UUID sourceId) {
		requireSource(sourceId);
		return destinations.findBySourceIdOrderByCreatedAt(sourceId).stream().map(DestinationView::of).toList();
	}

	private void requireSource(UUID sourceId) {
		if (!sources.existsById(sourceId)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Source not found");
		}
	}

}

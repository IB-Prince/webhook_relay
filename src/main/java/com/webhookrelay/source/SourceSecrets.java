package com.webhookrelay.source;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

/** The only way for other features to read a signing secret. */
@Component
public class SourceSecrets {

	private final SourceRepository sources;

	private final DestinationRepository destinations;

	private final SecretCipher cipher;

	SourceSecrets(SourceRepository sources, DestinationRepository destinations, SecretCipher cipher) {
		this.sources = sources;
		this.destinations = destinations;
		this.cipher = cipher;
	}

	/** Checks events sent to the relay. */
	public Optional<byte[]> find(UUID sourceId) {
		return sources.findById(sourceId).map((source) -> cipher.decrypt(source.getSigningSecret()));
	}

	/** Signs what the relay sends. It differs from the source's secret, so a receiver cannot forge events. */
	public Optional<byte[]> findForDestination(UUID destinationId) {
		return destinations.findById(destinationId)
			.map((destination) -> cipher.decrypt(destination.getSigningSecret()));
	}

}

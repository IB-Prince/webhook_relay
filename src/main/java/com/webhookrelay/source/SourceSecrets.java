package com.webhookrelay.source;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;

/** The only way for other features to read a signing secret. */
@Component
public class SourceSecrets {

	private final SourceRepository sources;

	private final SecretCipher cipher;

	SourceSecrets(SourceRepository sources, SecretCipher cipher) {
		this.sources = sources;
		this.cipher = cipher;
	}

	public Optional<byte[]> find(UUID sourceId) {
		return sources.findById(sourceId).map((source) -> cipher.decrypt(source.getSigningSecret()));
	}

}

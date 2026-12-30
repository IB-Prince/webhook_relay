package com.webhookrelay.source;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;

@Entity
class Source {

	@Id
	@GeneratedValue
	private UUID id;

	private String name;

	private byte[] signingSecret; // encrypted by SecretCipher

	private Instant createdAt = Instant.now();

	protected Source() {
	}

	Source(String name, byte[] encryptedSecret) {
		this.name = name;
		this.signingSecret = encryptedSecret;
	}

	UUID getId() {
		return id;
	}

	String getName() {
		return name;
	}

	byte[] getSigningSecret() {
		return signingSecret;
	}

	void setSigningSecret(byte[] encryptedSecret) {
		this.signingSecret = encryptedSecret;
	}

	Instant getCreatedAt() {
		return createdAt;
	}

}

package com.webhookrelay.source;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;

@Entity
class Destination {

	@Id
	@GeneratedValue
	private UUID id;

	private UUID sourceId;

	private String url;

	private boolean enabled = true;

	private Instant createdAt = Instant.now();

	protected Destination() {
	}

	Destination(UUID sourceId, String url) {
		this.sourceId = sourceId;
		this.url = url;
	}

	UUID getId() {
		return id;
	}

	String getUrl() {
		return url;
	}

	boolean isEnabled() {
		return enabled;
	}

	void setEnabled(boolean enabled) {
		this.enabled = enabled;
	}

	Instant getCreatedAt() {
		return createdAt;
	}

}

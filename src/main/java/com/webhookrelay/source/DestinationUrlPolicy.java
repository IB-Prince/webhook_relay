package com.webhookrelay.source;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;

import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Gives an early, clear error for unusable URLs. This is not the real protection: DNS can change after this check, so
 * the sender applies the same filter each time it connects.
 */
@Component
class DestinationUrlPolicy {

	private final InetAddressFilter allowed;

	DestinationUrlPolicy(InetAddressFilter allowed) {
		this.allowed = allowed;
	}

	void check(String url) {
		// The sender would garble these characters and post to a different path.
		if (url.chars().anyMatch((c) -> c > 127)) {
			throw rejected("The URL must use only ASCII characters; others must be percent-encoded");
		}
		URI uri;
		try {
			uri = new URI(url);
		}
		catch (URISyntaxException ex) {
			throw rejected("The URL is not valid");
		}
		if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) {
			throw rejected("The URL must start with http:// or https://");
		}
		if (uri.getHost() == null || uri.getUserInfo() != null) {
			throw rejected("The URL must have a valid host and no user name or password");
		}
		try {
			for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
				if (!allowed.matches(address)) {
					throw rejected("The URL must not point to a private or local network address");
				}
			}
		}
		catch (UnknownHostException ex) {
			throw rejected("The host name could not be found");
		}
	}

	private static ResponseStatusException rejected(String reason) {
		return new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, reason);
	}

}

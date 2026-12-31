package com.webhookrelay.event;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The Standard Webhooks scheme: HMAC-SHA256 over "id.timestamp.body". */
public final class WebhookSignature {

	private static final long TOLERANCE_SECONDS = 300;

	private WebhookSignature() {
	}

	public static String sign(byte[] key, String id, long timestamp, byte[] body) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(key, "HmacSHA256"));
			mac.update((id + "." + timestamp + ".").getBytes(UTF_8));
			return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(body));
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException(ex);
		}
	}

	/** @param signatures one or more signatures separated by spaces, so a sender can change its secret gradually */
	public static boolean isValid(byte[] key, String id, String timestamp, String signatures, byte[] body,
			Instant now) {
		if (!timestamp.matches("[0-9]{1,12}")) {
			return false;
		}
		long sentAt = Long.parseLong(timestamp);
		if (Math.abs(now.getEpochSecond() - sentAt) > TOLERANCE_SECONDS) {
			return false;
		}
		byte[] expected = sign(key, id, sentAt, body).getBytes(UTF_8);
		for (String signature : signatures.split(" ")) {
			// Constant time, so response times do not reveal how much of a guess was right.
			if (MessageDigest.isEqual(expected, signature.getBytes(UTF_8))) {
				return true;
			}
		}
		return false;
	}

}

package com.webhookrelay.event;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class WebhookSignatureTest {

	// Expected value computed separately with openssl.
	private static final byte[] KEY = Base64.getDecoder().decode("MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw");

	private static final String ID = "msg_p5jXN8AQM9LWM0D4loKWxJek";

	private static final long SENT = 1614265330;

	private static final byte[] BODY = "{\"test\": 2432232314}".getBytes(UTF_8);

	private static final String SIGNATURE = "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=";

	@Test
	void signsLikeOpenssl() {
		assertThat(WebhookSignature.sign(KEY, ID, SENT, BODY)).isEqualTo(SIGNATURE);
	}

	@Test
	void acceptsAValidSignatureAmongSeveral() {
		assertThat(verify(ID, "" + SENT, SIGNATURE, BODY, 0)).isTrue();
		assertThat(verify(ID, "" + SENT, "v1,AAAA v2,xyz " + SIGNATURE, BODY, 0)).isTrue();
	}

	@Test
	void rejectsAnyChangedPart() {
		assertThat(verify("msg_other", "" + SENT, SIGNATURE, BODY, 0)).isFalse();
		assertThat(verify(ID, "" + (SENT + 1), SIGNATURE, BODY, 0)).isFalse();
		assertThat(verify(ID, "" + SENT, SIGNATURE, "{}".getBytes(UTF_8), 0)).isFalse();
		assertThat(WebhookSignature.isValid(new byte[32], ID, "" + SENT, SIGNATURE, BODY, Instant.ofEpochSecond(SENT)))
			.isFalse();
	}

	@ParameterizedTest
	@CsvSource({ "300,true", "301,false", "-300,true", "-301,false" })
	void allowsFiveMinutesEitherWay(long secondsLater, boolean valid) {
		assertThat(verify(ID, "" + SENT, SIGNATURE, BODY, secondsLater)).isEqualTo(valid);
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "abc", "1614265330.5", "+1614265330", "99999999999999999999", "9223372036854775807" })
	void rejectsAMalformedTimestamp(String timestamp) {
		assertThat(verify(ID, timestamp, SIGNATURE, BODY, 0)).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { "", " ", "v1", "v1,", "v1,not base64!", "v2,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=" })
	void rejectsAMalformedSignature(String signature) {
		assertThat(verify(ID, "" + SENT, signature, BODY, 0)).isFalse();
	}

	private static boolean verify(String id, String timestamp, String signature, byte[] body, long secondsLater) {
		return WebhookSignature.isValid(KEY, id, timestamp, signature, body, Instant.ofEpochSecond(SENT + secondsLater));
	}

}

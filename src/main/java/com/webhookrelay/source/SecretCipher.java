package com.webhookrelay.source;

import java.util.HexFormat;

import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.encrypt.AesBytesEncryptor;
import org.springframework.security.crypto.encrypt.AesBytesEncryptor.CipherAlgorithm;
import org.springframework.security.crypto.encrypt.BytesEncryptor;
import org.springframework.security.crypto.keygen.KeyGenerators;
import org.springframework.stereotype.Component;

import com.webhookrelay.settings.InvalidSettingException;

/** Encrypts signing secrets with AES-256-GCM. They cannot be hashed, because HMAC needs the original bytes. */
@Component
public class SecretCipher {

	private final BytesEncryptor encryptor;

	SecretCipher(@Value("${relay.encryption-key:}") String hexKey) {
		if (!hexKey.matches("[0-9a-fA-F]{64}")) {
			throw new InvalidSettingException(
					"RELAY_ENCRYPTION_KEY must be 64 hexadecimal characters. Create one with: openssl rand -hex 32");
		}
		this.encryptor = new AesBytesEncryptor(new SecretKeySpec(HexFormat.of().parseHex(hexKey), "AES"),
				KeyGenerators.secureRandom(16), CipherAlgorithm.GCM);
	}

	public byte[] encrypt(byte[] secret) {
		return encryptor.encrypt(secret);
	}

	byte[] decrypt(byte[] encrypted) {
		return encryptor.decrypt(encrypted);
	}

}

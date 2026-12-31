package com.webhookrelay.source;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.InetAddressFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.webhookrelay.settings.InvalidSettingException;

@Configuration(proxyBeanMethods = false)
class OutboundAddressConfig {

	/**
	 * Public addresses, plus any exceptions listed in RELAY_ALLOWED_PRIVATE_ADDRESSES (empty by default). Demo mode adds
	 * this machine, where the demo receiver runs; visitors cannot add destinations.
	 */
	@Bean
	InetAddressFilter allowedAddresses(@Value("${relay.allowed-private-addresses:}") String[] exceptions,
			@Value("${relay.demo:false}") boolean demo) {
		try {
			InetAddressFilter allowed = InetAddressFilter.externalAddresses().or(exceptions);
			return demo ? allowed.or("127.0.0.1") : allowed;
		}
		catch (IllegalArgumentException ex) {
			throw new InvalidSettingException(
					"RELAY_ALLOWED_PRIVATE_ADDRESSES must be empty or a list such as 172.30.0.0/16,127.0.0.1");
		}
	}

}

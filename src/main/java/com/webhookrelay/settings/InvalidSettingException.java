package com.webhookrelay.settings;

/** An environment variable is missing or wrong. The message names the variable and never contains its value. */
public class InvalidSettingException extends IllegalArgumentException {

	public InvalidSettingException(String message) {
		super(message);
	}

}

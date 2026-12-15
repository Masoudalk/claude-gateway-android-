package com.claudegateway.core;

/** Encryption boundary. Android implements this with the Android Keystore. */
public interface Vault {
    String encrypt(String plain) throws Exception;

    String decrypt(String stored) throws Exception;
}

package com.commerceos.payments.internal.security;

import javax.crypto.SecretKey;

/**
 * Abstraction for resolving versioned Key Encryption Keys (KEK) from externalized KMS or
 * environment configuration without hardcoding keys or storing them in PostgreSQL.
 */
public interface MasterKeyProvider {

    ResolvedKek activeKey();

    SecretKey resolveKeyById(String keyId);

    record ResolvedKek(String keyId, SecretKey key) {
        @Override
        public String toString() {
            return "ResolvedKek[keyId=" + keyId + ", key=REDACTED]";
        }
    }
}

package com.dtsx.astra.cli.testlib.doubles;

import com.dtsx.astra.cli.core.credentials.CredentialStorageManager;

import java.util.HashMap;
import java.util.Map;

/** In-memory stand-in for the OS keychain, keyed by service and account. */
public class InMemoryCredentialStorage implements CredentialStorageManager {
    private final Map<String, String> secrets = new HashMap<>();

    @Override
    public boolean store(String service, String account, String secret) {
        secrets.put(service + "/" + account, secret);
        return true;
    }

    @Override
    public String retrieve(String service, String account) {
        return secrets.get(service + "/" + account);
    }

    @Override
    public boolean delete(String service, String account) {
        return secrets.remove(service + "/" + account) != null;
    }

    @Override
    public String name() {
        return "In-memory keychain";
    }
}

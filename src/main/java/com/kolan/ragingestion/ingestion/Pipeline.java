package com.kolan.ragingestion.ingestion;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Arrays;
import java.util.Locale;

/**
 * The ingestion pipelines we compare. Each one writes to its own Pinecone namespace,
 * so their vectors never mix and one can be reloaded without touching the other.
 */
public enum Pipeline {

    BASELINE("baseline"),
    STRUCTURED("structured");

    private final String namespace;

    Pipeline(String namespace) {
        this.namespace = namespace;
    }

    public String namespace() {
        return namespace;
    }

    /**
     * Parses a request parameter such as "baseline" or "STRUCTURED".
     * Anything else is rejected with 400 Bad Request, so an unknown value can never
     * reach code that deletes or reads Pinecone data.
     */
    public static Pipeline fromParam(String value) {
        if (value != null) {
            String normalized = value.trim().toUpperCase(Locale.ROOT);
            for (Pipeline p : values()) {
                if (p.name().equals(normalized)) {
                    return p;
                }
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "Unknown pipeline '" + value + "'. Allowed: " + Arrays.toString(values()));
    }
}

package com.npdev.dsl.v1.pack;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Stands in for the dsl class of the same name in the converted validator. Validating never downloads a pack (the dsl passes
 * {@link NetworkPolicy} offline there), so the real class -- git processes and an HTTP client -- is left out.
 */
public final class RemotePackFetcher {

    private RemotePackFetcher() {
    }

    public record FetchResult(String digestHex, Path packJson) {
    }

    public static FetchResult fetch(PackCoordinate coordinate, NetworkPolicy policy, PackCache cache) throws IOException {
        throw new IOException("the portable validator never downloads a pack: " + coordinate.raw());
    }
}

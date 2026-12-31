package com.npdev.validator.portable;

import org.teavm.classlib.ResourceSupplier;
import org.teavm.classlib.ResourceSupplierContext;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** The dsl's own data files, copied into the generated JavaScript. The build writes the list from the dsl's folder. */
public final class DslResources implements ResourceSupplier {
    @Override
    public String[] supplyResources(ResourceSupplierContext context) {
        try (InputStream list = context.getClassLoader().getResourceAsStream("portable-validator-resources.txt")) {
            return new String(list.readAllBytes(), StandardCharsets.UTF_8).strip().split("\\R");
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}

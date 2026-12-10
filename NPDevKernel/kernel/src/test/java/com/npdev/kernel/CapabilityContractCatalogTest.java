package com.npdev.kernel;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CapabilityContractCatalogTest {

    @Test
    void builtInCatalogContainsExpectedContracts() {
        CapabilityContractCatalog catalog = CapabilityContractCatalog.withBuiltIns();

        CapabilityContract persistence = catalog.resolve("PersistenceCapability");
        assertEquals("PersistenceCapability", persistence.getName());
        assertTrue(persistence.supportsOperation("save"));
        assertTrue(persistence.supportsOperation("unique"));

        CapabilityContract messaging = catalog.resolve("MessagingCapability");
        assertTrue(messaging.supportsOperation("publish"));

        CapabilityContract externalAi = catalog.resolve("ExternalAiCapability");
        assertTrue(externalAi.supportsOperation("submitPack"));
        assertTrue(externalAi.supportsOperation("ingestVerdict"));
    }

    @Test
    void fiscalPortIsGoneAndSignaturePortStaysReserved() {
        // Owner 2026-12-09: FiscalCapability deleted (no implementation, implied a feature the platform lacks);
        // SignatureCapability kept as a RESERVED contract until REG-383 implements it.
        CapabilityContractCatalog catalog = CapabilityContractCatalog.withBuiltIns();
        assertFalse(catalog.has("FiscalCapability"));
        CapabilityContract signature = catalog.resolve("SignatureCapability");
        assertTrue(signature.supportsOperation("sign"));
        assertTrue(signature.supportsOperation("verify"));
    }

    @Test
    void customContractCanBeRegistered() {
        CapabilityContractCatalog catalog = CapabilityContractCatalog.withBuiltIns();
        catalog.register(new CapabilityContract(
                "CustomCapability",
                List.of(new CapabilityOperationContract("doWork", List.of("input"), List.of("output")))
        ));

        CapabilityContract contract = catalog.resolve("CustomCapability");
        assertTrue(contract.supportsOperation("doWork"));
    }
}


package com.npdev.kernel.ports;

/**
 * RESERVED contract with no implementation: no adapter implements it and nothing calls it yet.
 * It is kept on purpose (owner, 2026-12-09) as the future platform port for signing and verifying a
 * document; the implementation is ledger item REG-383. Until then an app signs through a capability
 * plugin or a pack (for example the e-signature pack), never through this port.
 */
public interface SignatureCapability {
    Object sign(Object document);

    Object verify(Object signedDocument);
}


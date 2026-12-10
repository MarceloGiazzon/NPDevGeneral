package com.npdev.kernel.ports;

/**
 * REG-383: what to sign. {@code document} is the app's own data (text, a {@code documentRender}-shaped
 * bytes map, or any map/list -- see {@link SignatureDocuments}). {@code actor} and {@code tenantId}
 * come from the authenticated execution context, never from the model's arguments; {@code signer} is
 * the label recorded on the signature and defaults to the actor.
 */
public record SignatureRequest(Object document, String signer, String actor, String tenantId) {
}

package com.npdev.kernel.ports;

/**
 * Typed kernel port for the "SignatureCapability" contract (see {@code CapabilityContractCatalog}):
 * sign a document and verify a signature later. Adapters ({@code signature-inproc}) implement this in
 * addition to the generic {@link CapabilityAdapter} dispatch contract; a model reaches it with a
 * capability call ({@code signature.sign}, {@code signature.verify}). REG-383.
 *
 * <p>What a signature proves depends on the adapter: the dev adapter signs with an app-local key, so
 * it proves "this app's key holder signed exactly this content for this signer label" and nothing about legal
 * standing. Other adapters implement the same port ({@code signature-x509} signs with a certificate).</p>
 */
public interface SignatureCapability {

    /** Signs the request's document; refusals (missing document, no signer, unusable key) are {@link SignatureException}. */
    SignedDocument sign(SignatureRequest request);

    /**
     * Verifies {@code signature} against {@code document} as seen from {@code tenantId}. A document or
     * signature that does not match is a verdict with {@code valid=false}, not an exception.
     */
    SignatureVerdict verify(Object document, SignedDocument signature, String tenantId);
}

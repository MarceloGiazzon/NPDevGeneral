package com.npdev.kernel.ports;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SignatureDocumentsTest {

    private static String json(Object document) {
        return new String(SignatureDocuments.canonicalize(document).bytes(), StandardCharsets.UTF_8);
    }

    @Test
    void jsonIsCanonical() {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("z", List.of(1, 2.50, new BigDecimal("3.000")));
        doc.put("a", "q\"uote\n\u0001");
        doc.put("m", null);
        doc.put("flag", true);
        doc.put("zero", 0.0);
        assertEquals("{\"a\":\"q\\\"uote\\n\\u0001\",\"flag\":true,\"m\":null,\"z\":[1,2.5,3],\"zero\":0}", json(doc));
        assertEquals(SignatureDocuments.KIND_JSON, SignatureDocuments.canonicalize(doc).kind());
    }

    @Test
    void textAndBytesKinds() {
        assertEquals(SignatureDocuments.KIND_TEXT, SignatureDocuments.canonicalize("héllo").kind());
        assertArrayEquals("héllo".getBytes(StandardCharsets.UTF_8), SignatureDocuments.canonicalize("héllo").bytes());
        SignatureDocuments.Canonical bytes = SignatureDocuments.canonicalize(Map.of("contentBase64", "AQID"));
        assertEquals(SignatureDocuments.KIND_BYTES, bytes.kind());
        assertArrayEquals(new byte[] {1, 2, 3}, bytes.bytes());
    }

    @Test
    void refusesWhatCannotBeSigned() {
        assertEquals("SIGNATURE_DOCUMENT_REQUIRED", assertThrows(SignatureException.class, () -> SignatureDocuments.canonicalize(null)).code());
        assertEquals("SIGNATURE_DOCUMENT_REQUIRED", assertThrows(SignatureException.class, () -> SignatureDocuments.canonicalize(" ")).code());
        assertEquals("SIGNATURE_DOCUMENT_REQUIRED", assertThrows(SignatureException.class, () -> SignatureDocuments.canonicalize(Map.of("contentBase64", ""))).code());
        assertEquals("SIGNATURE_ARGS_INVALID", assertThrows(SignatureException.class, () -> SignatureDocuments.canonicalize(Map.of("n", Double.NaN))).code());
        Object deep = "x";
        for (int i = 0; i < 70; i++) {
            deep = List.of(deep);
        }
        Object tooDeep = deep;
        assertEquals("SIGNATURE_ARGS_INVALID", assertThrows(SignatureException.class, () -> SignatureDocuments.canonicalize(tooDeep)).code());
    }

    @Test
    void signingMessageLengthPrefixesEveryField() {
        byte[] a = SignatureDocuments.signingMessage("json", "d", "x\ny", "", "t", "s", "k");
        byte[] b = SignatureDocuments.signingMessage("json", "d", "x", "y", "t", "s", "k");
        assertNotEquals(new String(a, StandardCharsets.UTF_8), new String(b, StandardCharsets.UTF_8));
    }

    @Test
    void payloadReadsPositionalAndNamedForms() {
        assertEquals("s", SignaturePayload.parseSign(List.of("doc", "s")).signer());
        assertEquals("doc", SignaturePayload.parseSign(List.of(Map.of("document", "doc", "signer", "s"))).document());
        Map<String, Object> row = Map.of("document", "d", "title", "t");
        assertEquals(row, SignaturePayload.parseSign(List.of(row)).document());
        assertEquals("SIGNATURE_DOCUMENT_REQUIRED", assertThrows(SignatureException.class, () -> SignaturePayload.parseSign(List.of())).code());
        assertEquals("SIGNATURE_ARGS_INVALID", assertThrows(SignatureException.class, () -> SignaturePayload.parseVerify(List.of("doc"))).code());
    }
}

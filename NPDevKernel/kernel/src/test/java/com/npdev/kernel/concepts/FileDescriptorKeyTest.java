package com.npdev.kernel.concepts;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A record holds the file its descriptor's own top-level key names, nothing else. Before, the download asked whether
 * the stored text CONTAINED the key, so a record of the caller's whose name (or a nested property) spelled another
 * file's key served that file, and the attach check read the first "key" anywhere in the text.
 */
class FileDescriptorKeyTest {

    private static final String VICTIM = "t1/11111111-1111-1111-1111-111111111111";
    private static final String MINE = "t1/22222222-2222-2222-2222-222222222222";

    @Test
    void theDescriptorsOwnKeyIsReadFromAMapItsJsonAndItsToString() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("storeId", "local");
        map.put("key", MINE);
        map.put("name", "a.pdf");
        map.put("size", 12);
        assertEquals(MINE, FileDescriptorKey.of(map));
        assertEquals(MINE, FileDescriptorKey.of(
                "{\"storeId\":\"local\",\"key\":\"" + MINE + "\",\"name\":\"a.pdf\",\"size\":12}"));
        assertEquals(MINE, FileDescriptorKey.of(" { \"size\" : 12 , \"storeId\" : \"local\" , \"key\" : \"" + MINE + "\" } "));
        assertEquals(MINE, FileDescriptorKey.of(map.toString()));
    }

    @Test
    void anotherFilesKeyWrittenIntoANameOrANestedObjectIsNotHeld() {
        String inName = "{\"storeId\":\"local\",\"key\":\"" + MINE + "\",\"name\":\"" + VICTIM + "\"}";
        String nested = "{\"storeId\":\"local\",\"meta\":{\"key\":\"" + VICTIM + "\"},\"key\":\"" + MINE + "\"}";
        String nestedOnly = "{\"storeId\":\"local\",\"meta\":{\"key\":\"" + VICTIM + "\"}}";
        String escaped = "{\"storeId\":\"local\",\"name\":\"\\\"key\\\":\\\"" + VICTIM + "\\\"\",\"key\":\"" + MINE + "\"}";

        assertFalse(FileDescriptorKey.holds(inName, VICTIM));
        assertEquals(MINE, FileDescriptorKey.of(nested));
        assertFalse(FileDescriptorKey.holds(nested, VICTIM));
        assertNull(FileDescriptorKey.of(nestedOnly));
        assertEquals(MINE, FileDescriptorKey.of(escaped));
        assertFalse(FileDescriptorKey.holds(escaped, VICTIM));
        assertNull(FileDescriptorKey.of("{storeId=local, meta={key=" + VICTIM + "}, key=" + MINE + "}"));
    }

    @Test
    void aValueThatIsNotADescriptorHoldsOnlyItsOwnExactKey() {
        assertNull(FileDescriptorKey.of("{\"key\":\"" + MINE + "\"}"), "no storeId, no descriptor");
        assertNull(FileDescriptorKey.of("{\"storeId\":\"local\",\"key\":\"a\",\"key\":\"b\"}"), "two keys, no descriptor");
        assertNull(FileDescriptorKey.of("not json"));
        assertNull(FileDescriptorKey.of(null));
        assertTrue(FileDescriptorKey.holds(MINE, MINE));
        assertFalse(FileDescriptorKey.holds("see " + MINE, MINE));
        assertFalse(FileDescriptorKey.holds(MINE, ""));
    }
}
